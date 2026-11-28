package dev.stargenesis.paper;

import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Serializes shared ecology storage on one worker and returns replies through the global scheduler. */
final class SharedEcologyService {
    private static final String BUSY = "共享生态请求过于频繁或队列繁忙，请稍后重试。";
    private static final String EXPIRED = "共享生态请求在队列中已过期，请查看最新状态后重试。";
    private final Consumer<Runnable> scheduler;
    private final Consumer<Runnable> callbacks;
    private final java.util.concurrent.ThreadPoolExecutor worker;
    private final java.util.Set<PlayerRequestGate.Permit> pending = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Object lifecycle = new Object();
    private final Supplier<List<OnlineMember>> onlineMembers;
    private final Consumer<String> warning;
    private final PlayerRequestGate requests;
    private final SharedEcologyCommands commands;
    private volatile boolean closing;
    private volatile boolean failed;
    private int runningCallbacks;

    SharedEcologyService(JavaPlugin plugin) throws IOException {
        this(plugin.getDataFolder().toPath(), work -> plugin.getServer().getGlobalRegionScheduler().execute(plugin, work),
                () -> plugin.getServer().getOnlinePlayers().stream()
                        .map(player -> new OnlineMember(player.getUniqueId(), player.getName()))
                        .sorted(Comparator.comparing(OnlineMember::name, String.CASE_INSENSITIVE_ORDER)
                                .thenComparing(member -> member.id().toString()))
                        .toList(), plugin.getLogger()::warning, new PlayerRequestGate());
    }

    SharedEcologyService(Path dataDirectory, Consumer<Runnable> scheduler, Supplier<List<OnlineMember>> onlineMembers,
                        Consumer<String> warning, PlayerRequestGate requests) throws IOException {
        this(new EcologyGroupStore(dataDirectory), scheduler, onlineMembers, warning, requests);
    }

    SharedEcologyService(EcologyGroupStore store, Consumer<Runnable> scheduler, Supplier<List<OnlineMember>> onlineMembers,
                        Consumer<String> warning, PlayerRequestGate requests) throws IOException {
        this(store, null, scheduler, onlineMembers, warning, requests);
    }

    /** Separate dispatchers allow deterministic admission checks without a running server. */
    SharedEcologyService(EcologyGroupStore store, Consumer<Runnable> workDispatcher, Consumer<Runnable> callbacks,
                        Supplier<List<OnlineMember>> onlineMembers, Consumer<String> warning,
                        PlayerRequestGate requests) throws IOException {
        this.callbacks = Objects.requireNonNull(callbacks, "callbacks");
        this.onlineMembers = Objects.requireNonNull(onlineMembers, "onlineMembers");
        this.warning = Objects.requireNonNull(warning, "warning");
        this.requests = Objects.requireNonNull(requests, "requests");
        commands = new SharedEcologyCommands(store);
        worker = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0, java.util.concurrent.TimeUnit.MILLISECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(PlayerRequestGate.MAX_PENDING),
                Thread.ofPlatform().daemon().name("StarGenesis-shared-ecology-storage").factory(),
                new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
        scheduler = workDispatcher == null ? worker::execute : workDispatcher;
    }

    void execute(UUID actorId, String[] arguments, Consumer<String> reply) {
        if (actorId == null) throw new IllegalArgumentException("Shared ecology commands require a player");
        String[] copiedArguments = Arrays.copyOf(arguments, arguments.length);
        Objects.requireNonNull(reply, "reply");
        schedule(actorId, () -> {
            String message;
            try {
                message = commands.execute(actorId, copiedArguments);
            } catch (IOException failure) {
                warning.accept((failure instanceof EcologyGroupStore.CommitUncertainException
                        ? "Shared ecology storage paused: " : "Shared ecology state was not committed: ") + failure.getMessage());
                message = EcologyGroupStore.failureMessage(failure);
            } catch (IllegalArgumentException | IllegalStateException | SecurityException failure) {
                message = "共享生态操作未完成：" + failure.getMessage();
            }
            String completed = message;
            return () -> reply.accept(completed);
        }, reply);
    }

    void inspect(UUID actorId, Consumer<View> reply, Consumer<String> rejected) {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(reply, "reply");
        Objects.requireNonNull(rejected, "rejected");
        schedule(actorId, () -> {
            final List<EcologyGroupRecord> groups;
            try { groups = commands.groupsFor(actorId); }
            catch (IOException failure) { return () -> rejected.accept(EcologyGroupStore.failureMessage(failure)); }
            // Online players are server state; collect them only when delivering the immutable group snapshot.
            return () -> reply.accept(new View(groups, onlineMembers.get()));
        }, rejected);
    }

    boolean close() {
        synchronized (lifecycle) {
            closing = true;
            requests.close();
            worker.shutdown();
            pending.forEach(this::release);
        }
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        try {
            if (worker.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
                synchronized (lifecycle) {
                    while (runningCallbacks != 0) {
                        long remaining = deadline - System.nanoTime();
                        if (remaining <= 0) break;
                        java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(lifecycle, remaining);
                    }
                    if (runningCallbacks == 0) return true;
                }
            }
            warning.accept("Shared ecology storage worker or callback exit was not confirmed; inspect checkpoints before restart");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            warning.accept("Interrupted while waiting for shared ecology storage to stop");
        }
        return false;
    }

    void requireAvailable() throws EcologyGroupStore.CommitUncertainException { commands.requireAvailable(); }

    private void schedule(UUID actorId, Supplier<Runnable> work, Consumer<String> rejected) {
        PlayerRequestGate.Permit permit = requests.tryAcquire(actorId);
        if (permit == null) { rejected.accept(BUSY); return; }
        pending.add(permit);
        try {
            scheduler.accept(() -> {
                boolean dispatched = false;
                try {
                    if (closing) return;
                    Runnable completion;
                    try {
                        completion = !permit.current() ? () -> rejected.accept(EXPIRED)
                                : failed ? () -> rejected.accept("共享生态服务已暂停，请检查存档并重启后查询状态。") : work.get();
                    } catch (RuntimeException | LinkageError failure) {
                        failed = true;
                        warning.accept("Shared ecology worker failed; restart and inspect checkpoints: " + failure);
                        completion = () -> rejected.accept("共享生态服务发生内部错误；请检查存档并重启后查询状态。");
                    }
                    callback(completion, permit);
                    dispatched = true;
                } finally { if (!dispatched) release(permit); }
            });
        } catch (java.util.concurrent.RejectedExecutionException | org.bukkit.plugin.IllegalPluginAccessException failure) {
            release(permit);
            rejected.accept(BUSY);
        }
    }

    private void release(PlayerRequestGate.Permit permit) {
        permit.close();
        pending.remove(permit);
    }

    private void callback(Runnable work, PlayerRequestGate.Permit permit) {
        boolean scheduled = false;
        try {
            if (!closing) {
                callbacks.accept(() -> {
                    synchronized (lifecycle) {
                        if (closing) { release(permit); return; }
                        runningCallbacks++;
                    }
                    try { work.run(); }
                    finally {
                        release(permit);
                        synchronized (lifecycle) { runningCallbacks--; lifecycle.notifyAll(); }
                    }
                });
                scheduled = true;
            }
        } catch (java.util.concurrent.RejectedExecutionException | org.bukkit.plugin.IllegalPluginAccessException ignored) {
            // A stopped scheduler cannot deliver a result, but must still release the actor's quota.
        } finally { if (!scheduled) release(permit); }
    }

    record OnlineMember(UUID id, String name) {
        OnlineMember {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
        }
    }

    record View(List<EcologyGroupRecord> groups, List<OnlineMember> onlineMembers) {
        View {
            groups = List.copyOf(groups);
            onlineMembers = List.copyOf(onlineMembers);
        }
    }
}
