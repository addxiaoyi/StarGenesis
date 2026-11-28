package dev.stargenesis.paper.settlement;

import dev.stargenesis.paper.runtime.PersistentWorker;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Read-only worker with bounded outstanding reads, callbacks and pollable console responses. */
final class SettlementDiagnosticsRuntime {
    private static final int MAX_REQUESTS_PER_CALLER = 8;
    private static final String PENDING = "查询处理中，请稍后重试同一命令获取结果。";
    private static final String BUSY = "结算诊断繁忙或已停止，请稍后重试。";
    private final Plugin plugin;
    private final Server server;
    private final PersistentWorker worker;
    private final int capacity;
    private final long lifetimeNanos;
    private final LongSupplier clock;
    private final Object admission = new Object();
    private final Set<Job> jobs = new HashSet<>();
    // All holders of the inspect permission can read every saga. A polling result is keyed by the
    // exact query, not by the lifetime of an RCON sender (whose response buffer is already closed).
    private final Map<SettlementDiagnosticsController.Query, Job> polling = new HashMap<>();
    private volatile boolean closed;
    private volatile Thread workerThread;

    static SettlementDiagnosticsRuntime open(Plugin plugin, Path directory) throws IOException {
        Objects.requireNonNull(plugin, "plugin");
        Objects.requireNonNull(plugin.getServer(), "server");
        var worker = PersistentWorker.commands("StarGenesis-settlement-diagnostics", directory, 32);
        try { return new SettlementDiagnosticsRuntime(plugin, worker, 32, Duration.ofSeconds(10), System::nanoTime); }
        catch (RuntimeException | Error failure) { worker.close(); throw failure; }
    }

    SettlementDiagnosticsRuntime(Plugin plugin, PersistentWorker worker, int capacity, Duration lifetime, LongSupplier clock) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        server = Objects.requireNonNull(plugin.getServer(), "server");
        this.worker = Objects.requireNonNull(worker, "worker");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (capacity < 1 || capacity > 128) throw new IllegalArgumentException("Diagnostic capacity must be 1..128");
        if (lifetime.isNegative() || lifetime.isZero() || lifetime.compareTo(Duration.ofSeconds(30)) > 0)
            throw new IllegalArgumentException("Diagnostic lifetime must be greater than zero and at most thirty seconds");
        this.capacity = capacity;
        lifetimeNanos = lifetime.toNanos();
    }

    boolean canAddress(CommandSender sender) {
        if (!available()) return false;
        if (sender instanceof Player player) return server.isOwnedByCurrentRegion(player);
        if (sender == server.getConsoleSender()) return server.isGlobalTickThread();
        // Other senders only receive synchronous replies on their command invocation thread.
        return true;
    }

    boolean authorizedCaller(CommandSender sender) {
        try {
            if (!canAddress(sender)) return false;
            if (sender instanceof Player player) {
                UUID id = player.getUniqueId();
                return current(player, id) && sender.hasPermission(SettlementDiagnosticsController.PERMISSION) && current(player, id);
            }
            return sender.hasPermission(SettlementDiagnosticsController.PERMISSION) && canAddress(sender);
        } catch (RuntimeException | LinkageError unavailable) { return false; }
    }

    private boolean available() { return !closed && plugin.isEnabled() && plugin.getServer() == server; }
    private boolean current(Player player, UUID id) {
        return available() && server.isOwnedByCurrentRegion(player) && player.isOnline() && server.getPlayer(id) == player;
    }

    List<String> submit(CommandSender sender, SettlementDiagnosticsController.Query query, Supplier<List<String>> read) {
        if (!authorizedCaller(sender)) return List.of();
        expire();
        Target target;
        try { target = target(sender); }
        catch (RuntimeException | LinkageError unavailable) { return List.of(BUSY); }
        Job job;
        synchronized (admission) {
            if (closed) return List.of(BUSY);
            if (target == null) {
                var previous = polling.get(query);
                if (previous != null && !previous.current()) {
                    previous.finish();
                    // Expiration invalidates output, but a queued/running read still owns its slot.
                    if (polling.get(query) == previous) return List.of(BUSY);
                    previous = null;
                }
                if (previous != null) {
                    if (previous.lines == null) return List.of(PENDING);
                    var lines = previous.lines;
                    previous.finish();
                    return lines;
                }
            }
            if (jobs.size() >= capacity) return List.of(BUSY);
            job = new Job(query, read, target);
            int callerLimit = Math.min(capacity, MAX_REQUESTS_PER_CALLER);
            if (jobs.stream().filter(existing -> existing.bucket.equals(job.bucket)).count() >= callerLimit)
                return List.of("当前调用者的结算诊断额度已满（最多 " + callerLimit + " 项），请等待已有查询完成或过期。");
            jobs.add(job);
            if (target == null) polling.put(query, job);
            try { worker.execute(job); }
            catch (RuntimeException | LinkageError stopped) { job.finish(); job.workerDone(); return List.of(BUSY); }
        }
        return target == null ? List.of(PENDING) : List.of();
    }

    private Target target(CommandSender sender) {
        if (sender instanceof Player player) {
            UUID id = player.getUniqueId();
            var scheduler = player.getScheduler();
            return new Target(sender, new Bucket(Origin.PLAYER, id)) {
                @Override boolean context() { return current(player, id); }
                @Override ScheduledTask schedule(Runnable action, Runnable retired) {
                    return scheduler.run(plugin, ignored -> action.run(), retired);
                }
            };
        }
        if (sender == server.getConsoleSender()) {
            var scheduler = server.getGlobalRegionScheduler();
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
        boolean authorized() {
            return context() && sender.hasPermission(SettlementDiagnosticsController.PERMISSION) && context();
        }
    }

    private enum Origin { PLAYER, CONSOLE, POLLING }
    private record Bucket(Origin origin, UUID playerId) { }

    private void expire() {
        List<Job> expired;
        synchronized (admission) { expired = jobs.stream().filter(job -> job.remaining() <= 0).toList(); }
        expired.forEach(Job::finish);
    }

    boolean isStopped() { return worker.isStopped(); }

    PersistentWorker.ShutdownResult shutdown(Duration grace, Duration interruptGrace) {
        if (grace.isNegative() || interruptGrace.isNegative()) throw new IllegalArgumentException("Negative shutdown duration");
        grace.toNanos(); interruptGrace.toNanos();
        if (Thread.currentThread() == workerThread) throw new IllegalStateException("Diagnostic worker cannot await itself");
        List<Job> retiring;
        synchronized (admission) { closed = true; retiring = List.copyOf(jobs); }
        retiring.forEach(Job::finish);
        return worker.shutdown(grace, interruptGrace);
    }

    private final class Job implements Runnable {
        private final SettlementDiagnosticsController.Query query;
        private final Supplier<List<String>> read;
        private final Target target;
        private final Bucket bucket;
        private final long began = clock.getAsLong();
        private final AtomicBoolean active = new AtomicBoolean(true), delivered = new AtomicBoolean();
        private final AtomicReference<Check> waiting = new AtomicReference<>();
        private final AtomicReference<ScheduledTask> response = new AtomicReference<>();
        private volatile List<String> lines;
        // Guarded by admission. Even cancelled queue entries retain their captured work until drained.
        private boolean workerFinished;
        private Job(SettlementDiagnosticsController.Query query, Supplier<List<String>> read, Target target) {
            this.query = query; this.read = read; this.target = target;
            // Non-scheduled senders have no stable authenticated identity across command calls.
            bucket = target == null ? new Bucket(Origin.POLLING, null) : target.bucket;
        }

        private long remaining() { return lifetimeNanos - (clock.getAsLong() - began); }
        private boolean current() { return active.get() && !closed && remaining() > 0 && !Thread.currentThread().isInterrupted(); }

        @Override public void run() {
            workerThread = Thread.currentThread();
            try {
                if (!current() || (target != null && !permission())) { finish(); return; }
                if (!current()) { finish(); return; }
                var result = List.copyOf(read.get());
                if (result.size() > 9) throw new IllegalStateException("Unbounded diagnostic response");
                if (!current()) { finish(); return; }
                if (target == null) {
                    synchronized (admission) {
                        if (current()) lines = result;
                        else finish();
                    }
                }
                else {
                    var task = target.schedule(() -> deliver(result), this::finish);
                    if (task == null) finish();
                    else {
                        response.set(task);
                        if (!current()) { cancel(task); finish(); }
                    }
                }
            } catch (RuntimeException | LinkageError unavailable) { finish(); }
            catch (Error fatal) { finish(); throw fatal; }
            finally { workerDone(); }
        }

        private boolean permission() {
            var check = new Check();
            waiting.set(check);
            try {
                if (!current()) return false;
                var task = target.schedule(check::run, check::retire);
                if (task == null) return false;
                check.task.set(task);
                if (check.retired.get() || !current()) { cancel(task); return false; }
                return check.result.get(Math.max(0, remaining()), TimeUnit.NANOSECONDS) && !check.retired.get() && current();
            } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return false; }
            catch (ExecutionException | TimeoutException unavailable) { return false; }
            finally { check.retire(); waiting.compareAndSet(check, null); }
        }

        private void deliver(List<String> result) {
            if (!delivered.compareAndSet(false, true)) return;
            try {
                for (String line : result) {
                    if (!current() || !target.authorized() || !current()) return;
                    target.sender.sendMessage(line);
                }
            } catch (RuntimeException | LinkageError unavailable) { /* Never fall back to another recipient. */ }
            finally { finish(); }
        }

        private void finish() {
            active.set(false);
            synchronized (admission) {
                lines = null;
                // Shutdown permanently closes admission and may discard queued runnables.
                if (workerFinished || closed) releaseSlot();
            }
            var check = waiting.get();
            if (check != null) check.retire();
            var task = response.get();
            if (task != null) cancel(task);
        }

        private void workerDone() {
            synchronized (admission) {
                workerFinished = true;
                if (!active.get()) releaseSlot();
            }
            if (!current()) finish();
        }

        /** Called only while holding admission; repeated callbacks cannot release another job. */
        private void releaseSlot() { jobs.remove(this); polling.remove(query, this); }

        private final class Check {
            private final AtomicBoolean invoked = new AtomicBoolean(), retired = new AtomicBoolean();
            private final AtomicReference<ScheduledTask> task = new AtomicReference<>();
            private final CompletableFuture<Boolean> result = new CompletableFuture<>();
            private void run() {
                if (!invoked.compareAndSet(false, true) || retired.get()) return;
                try { result.complete(current() && target.authorized() && current() && !retired.get()); }
                catch (RuntimeException | LinkageError failure) { result.complete(false); }
                catch (Error fatal) { result.completeExceptionally(fatal); throw fatal; }
            }
            private void retire() {
                retired.set(true);
                result.complete(false);
                var scheduled = task.get();
                if (scheduled != null) cancel(scheduled);
            }
        }
    }

    private static void cancel(ScheduledTask task) {
        try { task.cancel(); }
        catch (RuntimeException | LinkageError ignored) { /* Active/deadline guards still suppress late replies. */ }
    }
}
