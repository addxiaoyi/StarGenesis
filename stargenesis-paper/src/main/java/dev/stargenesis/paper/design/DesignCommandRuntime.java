package dev.stargenesis.paper.design;

import dev.stargenesis.paper.runtime.PersistentWorker;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Serial storage operations with bounded, explicit receipts. Polling never submits an operation. */
final class DesignCommandRuntime {
    private static final int MAX_RECEIPTS_PER_CALLER = 8;
    private static final String BUSY = "设计命令繁忙或已停止，请稍后重试。";
    private static final String CANCELLED = "请求已失效，尚未开始存储操作；请重新提交原命令。";
    private static final String UNKNOWN = "结果编号无效、已过期或不属于当前会话。";
    private static final String PENDING = "请求处理中，请稍后再次领取此结果。";
    private final Plugin plugin;
    private final Server server;
    private final PersistentWorker worker;
    private final String permission, command;
    private final int capacity;
    private final long permissionNanos, queueNanos, retentionNanos;
    private final LongSupplier clock;
    private final Object admission = new Object();
    private final Map<UUID, Job> jobs = new HashMap<>();
    private volatile boolean closed;
    private volatile Thread workerThread;

    static DesignCommandRuntime open(Plugin plugin, Path directory, String permission, String command) throws IOException {
        var worker = PersistentWorker.commands("StarGenesis-" + directory.getFileName(), directory, 32);
        try {
            return new DesignCommandRuntime(plugin, worker, permission, command, 32,
                    Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofSeconds(60), System::nanoTime);
        } catch (RuntimeException | Error failure) { worker.close(); throw failure; }
    }

    DesignCommandRuntime(Plugin plugin, PersistentWorker worker, String permission, String command, int capacity,
                         Duration permissionTimeout, Duration queueLifetime, Duration retention, LongSupplier clock) {
        this.plugin = Objects.requireNonNull(plugin);
        server = Objects.requireNonNull(plugin.getServer());
        this.worker = Objects.requireNonNull(worker);
        this.permission = Objects.requireNonNull(permission);
        this.command = Objects.requireNonNull(command);
        this.clock = Objects.requireNonNull(clock);
        if (capacity < 1 || capacity > 128) throw new IllegalArgumentException("Receipt capacity must be1..128");
        this.capacity = capacity;
        permissionNanos = bounded(permissionTimeout, 5);
        queueNanos = bounded(queueLifetime, 30);
        retentionNanos = bounded(retention, 300);
    }

    private static long bounded(Duration value, int seconds) {
        if (value.isZero() || value.isNegative() || value.compareTo(Duration.ofSeconds(seconds)) > 0)
            throw new IllegalArgumentException("Invalid command timeout");
        return value.toNanos();
    }

    private boolean available() { return !closed && plugin.isEnabled() && plugin.getServer() == server; }
    boolean canAddress(CommandSender sender) {
        try {
            if (!available()) return false;
            if (sender instanceof Player player) return server.isOwnedByCurrentRegion(player);
            if (sender == server.getConsoleSender()) return server.isGlobalTickThread();
            return sender instanceof RemoteConsoleCommandSender;
        } catch (RuntimeException | LinkageError unavailable) { return false; }
    }

    boolean authorized(CommandSender sender) { return authorized(sender, permission); }
    boolean authorized(CommandSender sender, String checkedPermission) {
        try {
            if (!canAddress(sender)) return false;
            if (sender instanceof Player player) {
                UUID id = player.getUniqueId();
                return current(player, id) && sender.hasPermission(checkedPermission) && current(player, id);
            }
            return sender.hasPermission(checkedPermission) && canAddress(sender);
        } catch (RuntimeException | LinkageError unavailable) { return false; }
    }

    private boolean current(Player player, UUID id) {
        return available() && server.isOwnedByCurrentRegion(player) && player.isOnline() && server.getPlayer(id) == player;
    }

    void send(CommandSender sender, List<String> lines) {
        for (String line : lines) {
            if (!authorized(sender) || !DesignCommandOutput.deliver(sender, line)) return;
        }
    }

    List<String> submit(CommandSender sender, Supplier<List<String>> operation) {
        return submit(sender, null, operation);
    }

    /** Additional permission gates admission and entry to storage; receipts retain the base permission. */
    List<String> submit(CommandSender sender, String operationPermission, Supplier<List<String>> operation) {
        Objects.requireNonNull(operation);
        if (!authorized(sender) || operationPermission != null && !authorized(sender, operationPermission)) return List.of();
        expire();
        Target target;
        try { target = target(sender); }
        catch (RuntimeException | LinkageError unavailable) { return List.of(BUSY); }
        if (!authorized(sender) || operationPermission != null && !authorized(sender, operationPermission)) return List.of();
        var job = new Job(target, operationPermission, operation);
        synchronized (admission) {
            if (closed || jobs.size() >= capacity) return List.of(BUSY);
            int callerLimit = Math.min(capacity, MAX_RECEIPTS_PER_CALLER);
            // UUID accounting survives reconnect; all RCON senders share one bucket because
            // their per-invocation objects cannot identify distinct authenticated operators.
            if (jobs.values().stream().filter(existing -> existing.bucket.equals(job.bucket)).count() >= callerLimit)
                return List.of("当前调用者的设计请求/结果额度已满（最多 " + callerLimit + " 项），请等待结果过期后再提交。");
            jobs.put(job.id, job);
            try { worker.execute(job); }
            catch (RuntimeException | LinkageError stopped) { jobs.remove(job.id); return List.of(BUSY); }
        }
        return List.of((target == null ? "已排队；请立即并持续领取以确认执行：" : "已排队；可领取结果：")
                + command + " result " + job.id);
    }

    List<String> poll(CommandSender sender, String token) {
        if (!authorized(sender)) return List.of();
        UUID id;
        try {
            if (token == null || !token.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
                return List.of(UNKNOWN);
            id = UUID.fromString(token);
        } catch (IllegalArgumentException invalid) { return List.of(UNKNOWN); }
        expire();
        Job job;
        synchronized (admission) { job = jobs.get(id); }
        // RCON has no stable principal across invocations: the unpredictable receipt is a
        // capability, in addition to current permission. Never key mutations by command text.
        if (job == null || !(job.target == null ? sender instanceof RemoteConsoleCommandSender : job.target.sender == sender))
            return List.of(UNKNOWN);
        if (!authorized(sender)) return List.of();
        if (job.target == null) {
            var check = job.waiting.get();
            if (check != null) check.grant(() -> authorized(sender)
                    && (job.operationPermission == null || authorized(sender, job.operationPermission)));
        }
        var result = job.result;
        return result == null ? List.of(PENDING) : result;
    }

    private Target target(CommandSender sender) {
        if (sender instanceof Player player) {
            UUID id = player.getUniqueId();
            var scheduler = Objects.requireNonNull(player.getScheduler());
            return new Target(sender, new Bucket(Origin.PLAYER, id)) {
                @Override boolean context() { return current(player, id); }
                @Override ScheduledTask schedule(Runnable action, Runnable retired) {
                    return scheduler.run(plugin, ignored -> action.run(), retired);
                }
            };
        }
        if (sender == server.getConsoleSender()) {
            var scheduler = Objects.requireNonNull(server.getGlobalRegionScheduler());
            return new Target(sender, new Bucket(Origin.CONSOLE, null)) {
                @Override boolean context() { return available() && server.isGlobalTickThread() && server.getConsoleSender() == sender; }
                @Override ScheduledTask schedule(Runnable action, Runnable retired) {
                    return scheduler.run(plugin, ignored -> action.run());
                }
            };
        }
        return null;
    }

    private abstract class Target {
        private final CommandSender sender;
        private final Bucket bucket;
        private Target(CommandSender sender, Bucket bucket) { this.sender = sender; this.bucket = bucket; }
        abstract boolean context();
        abstract ScheduledTask schedule(Runnable action, Runnable retired);
        boolean authorized() { return authorized(null); }
        boolean authorized(String operationPermission) {
            return context() && sender.hasPermission(permission)
                    && (operationPermission == null || sender.hasPermission(operationPermission)) && context();
        }
    }

    private enum Origin { PLAYER, CONSOLE, RCON }
    private record Bucket(Origin origin, UUID playerId) { }

    private void expire() {
        List<Job> snapshot;
        synchronized (admission) { snapshot = List.copyOf(jobs.values()); }
        for (var job : snapshot) {
            job.expireQueued();
            boolean removed;
            synchronized (admission) {
                removed = job.finished && clock.getAsLong() - job.completedAt >= retentionNanos
                        && jobs.remove(job.id, job);
            }
            if (removed) job.retireResponse();
        }
    }

    boolean isStopped() { return worker.isStopped(); }
    PersistentWorker.ShutdownResult shutdown(Duration grace, Duration interruptGrace) {
        if (grace.isNegative() || interruptGrace.isNegative()) throw new IllegalArgumentException("Negative shutdown duration");
        grace.toNanos(); interruptGrace.toNanos();
        if (Thread.currentThread() == workerThread) throw new IllegalStateException("Command worker cannot await itself");
        List<Job> snapshot;
        synchronized (admission) { closed = true; snapshot = List.copyOf(jobs.values()); }
        for (var job : snapshot) { job.cancelQueued(); job.retireResponse(); }
        return worker.shutdown(grace, interruptGrace);
    }

    private final class Job implements Runnable {
        private final UUID id = UUID.randomUUID();
        private final long submittedAt = clock.getAsLong();
        private final Target target;
        private final Bucket bucket;
        private final String operationPermission;
        private Supplier<List<String>> operation;
        private final AtomicReference<Check> waiting = new AtomicReference<>();
        private final AtomicReference<ScheduledTask> response = new AtomicReference<>();
        private final AtomicBoolean delivered = new AtomicBoolean(), responseRetired = new AtomicBoolean();
        private volatile boolean started, finished;
        private volatile List<String> result;
        private long completedAt;
        private Job(Target target, String operationPermission, Supplier<List<String>> operation) {
            this.target = target; this.operationPermission = operationPermission; this.operation = operation;
            bucket = target == null ? new Bucket(Origin.RCON, null) : target.bucket;
        }
        private long remaining() { return queueNanos - (clock.getAsLong() - submittedAt); }
        private boolean ready() { return !finished && available() && remaining() > 0 && !Thread.currentThread().isInterrupted(); }

        @Override public void run() {
            workerThread = Thread.currentThread();
            try {
                if (!ready() || !permission()) { cancelQueued(); return; }
                Supplier<List<String>> work;
                synchronized (admission) {
                    if (!ready()) { work = null; }
                    else { started = true; work = operation; }
                }
                if (work == null) { cancelQueued(); return; }
                // Authorization is a fresh snapshot, not an atomic permission/storage lease.
                // Once entered, preserve the actual outcome even if shutdown arrives inside storage.
                var lines = List.copyOf(work.get());
                if (lines.size() > 10) throw new IllegalStateException("Unbounded design command response");
                complete(lines.stream().map(DesignCommandOutput::text).toList());
            } catch (RuntimeException | LinkageError failure) {
                complete(List.of("设计操作未确认完成，请检查存档和信任状态；领取结果不会重复写入。"));
            } catch (Error fatal) {
                complete(List.of("设计操作未确认完成，请检查存档和信任状态。"));
                throw fatal;
            } finally { operation = null; }
        }

        private boolean permission() {
            var check = new Check();
            waiting.set(check);
            try {
                if (!ready()) return false;
                if (target != null) {
                    var task = target.schedule(() -> check.grant(() -> target.authorized(operationPermission)), check::retire);
                    if (task == null) return false;
                    check.task.set(task);
                    if (check.retired.get() || !ready()) { cancel(task); return false; }
                }
                return check.result.get(Math.max(0, Math.min(permissionNanos, remaining())), TimeUnit.NANOSECONDS)
                        && !check.retired.get() && ready();
            } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return false; }
            catch (ExecutionException | TimeoutException unavailable) { return false; }
            finally { check.retire(); waiting.compareAndSet(check, null); }
        }

        private void expireQueued() { if (remaining() <= 0) cancelQueued(); }
        private void cancelQueued() {
            synchronized (admission) {
                if (started || finished) return;
                result = List.of(CANCELLED); completedAt = clock.getAsLong(); finished = true;
            }
            var check = waiting.get();
            if (check != null) check.retire();
        }

        private void complete(List<String> lines) {
            synchronized (admission) {
                if (finished) return;
                result = lines; completedAt = clock.getAsLong(); finished = true;
            }
            if (target == null || !available()) return;
            try {
                var task = target.schedule(() -> deliver(lines), this::retireResponse);
                if (task == null) retireResponse();
                else {
                    response.set(task);
                    if (responseRetired.get() || !available()) cancel(task);
                }
            } catch (RuntimeException | LinkageError unavailable) { retireResponse(); }
        }

        private void deliver(List<String> lines) {
            if (!delivered.compareAndSet(false, true)) return;
            try {
                for (String line : lines) {
                    if (responseRetired.get() || !retained() || !target.authorized() || !retained()
                            || !DesignCommandOutput.deliver(target.sender, line)) return;
                }
            } catch (RuntimeException | LinkageError unavailable) { /* Receipt remains explicitly retrievable. */ }
            finally { retireResponse(); }
        }

        private boolean retained() {
            synchronized (admission) {
                return available() && jobs.get(id) == this && finished && clock.getAsLong() - completedAt < retentionNanos;
            }
        }
        private void retireResponse() {
            responseRetired.set(true);
            var task = response.get();
            if (task != null) cancel(task);
        }

        private final class Check {
            private final AtomicBoolean invoked = new AtomicBoolean(), retired = new AtomicBoolean();
            private final AtomicReference<ScheduledTask> task = new AtomicReference<>();
            private final CompletableFuture<Boolean> result = new CompletableFuture<>();
            private void grant(Supplier<Boolean> authorization) {
                if (!invoked.compareAndSet(false, true) || retired.get()) return;
                try { result.complete(ready() && authorization.get() && ready() && !retired.get()); }
                catch (RuntimeException | LinkageError failure) { result.complete(false); }
                catch (Error fatal) { result.completeExceptionally(fatal); throw fatal; }
            }
            private void retire() {
                retired.set(true); result.complete(false);
                var scheduled = task.get();
                if (scheduled != null) cancel(scheduled);
            }
        }
    }

    private static void cancel(ScheduledTask task) {
        try { task.cancel(); }
        catch (RuntimeException | LinkageError ignored) { /* Active guards reject late callbacks. */ }
    }
}
