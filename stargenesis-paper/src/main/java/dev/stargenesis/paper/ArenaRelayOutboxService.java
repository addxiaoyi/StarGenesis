package dev.stargenesis.paper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Owns arena source files on one worker; transport and feedback callbacks run on the global scheduler. */
final class ArenaRelayOutboxService {
    static final String BUSY = "跨服请求过于频繁或队列繁忙，未进入发件箱；请稍后重试。";
    private static final String EXPIRED = "跨服请求排队已超过 30 秒，未创建发件箱记录；请重新提交。";
    private static final String FAILED = "跨服竞技发件服务已暂停，请检查发件箱并重启后核对原请求状态。";
    private static final long RETRY_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long COMMAND_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long DISPATCH_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final int MAX_DISPATCH_PER_WINDOW = 32;
    private static final String TIMEOUT = "远程竞技请求超时，结果未知；请查询房间当前状态后再提交新操作。";
    private final PeerCommandOutboxStore outbox;
    private final ProtocolRelaySettings settings;
    private final ArenaNetworkPolicy policy;
    private final Map<UUID, Long> lastCommandAtNanos = new HashMap<>(); // Worker only.
    private final Set<UUID> localDispatches = new HashSet<>(); // Global scheduler only.
    private long dispatchWindowNanos;
    private boolean dispatchWindowStarted;
    private int dispatchedInWindow;
    private final Consumer<Runnable> callbacks;
    private final BiConsumer<String, Throwable> warning;
    private final LongSupplier nanos, millis;
    private final ThreadPoolExecutor worker;
    private final Object lifecycle = new Object();
    private final Set<Job> pending = new HashSet<>();
    private final Set<UUID> responding = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean scanning = new AtomicBoolean();
    private final Map<UUID, Long> lastDispatchNanos = new HashMap<>(); // Global scheduler only.
    private volatile boolean closing, failed;
    private int runningCallbacks;

    ArenaRelayOutboxService(PeerCommandOutboxStore outbox, ProtocolRelaySettings settings, ArenaNetworkPolicy policy,
                             Consumer<Runnable> callbacks, BiConsumer<String, Throwable> warning) {
        this(outbox, settings, policy, callbacks, warning, System::nanoTime, System::currentTimeMillis);
    }

    ArenaRelayOutboxService(PeerCommandOutboxStore outbox, ProtocolRelaySettings settings, ArenaNetworkPolicy policy,
                             Consumer<Runnable> callbacks, BiConsumer<String, Throwable> warning,
                             LongSupplier nanos, LongSupplier millis) {
        this.outbox = Objects.requireNonNull(outbox);
        this.settings = Objects.requireNonNull(settings);
        this.policy = Objects.requireNonNull(policy);
        this.callbacks = Objects.requireNonNull(callbacks);
        this.warning = Objects.requireNonNull(warning);
        this.nanos = Objects.requireNonNull(nanos);
        this.millis = Objects.requireNonNull(millis);
        worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(PlayerRequestGate.MAX_PENDING),
                Thread.ofPlatform().daemon().name("StarGenesis-arena-outbox").factory(), new ThreadPoolExecutor.AbortPolicy());
    }

    void execute(UUID actor, String target, ArenaRelayCommand command, PlayerRequestGate.Permit permit,
                 Consumer<String> reply, Transport transport) {
        execute(ArenaCommandActor.trusted(actor), target, command, permit, reply, transport);
    }

    void execute(ArenaCommandActor requestActor, String target, ArenaRelayCommand command, PlayerRequestGate.Permit permit,
                 Consumer<String> reply, Transport transport) {
        Objects.requireNonNull(requestActor); Objects.requireNonNull(command); Objects.requireNonNull(reply);
        UUID actor = requestActor.id();
        if (permit == null) { reply.accept(BUSY); return; }
        if (!submit(permit, job -> {
            try { requestActor.authorize(); }
            catch (SecurityException | IllegalStateException failure) {
                return () -> reply.accept("跨服竞技请求授权已结束：" + failure.getMessage());
            }
            if (!permit.current()) return () -> reply.accept(EXPIRED);
            if (closing) return () -> { };
            long now = millis.getAsLong();
            long nowNanos = nanos.getAsLong();
            if (!RelayRetryTiming.due(lastCommandAtNanos.get(actor), nowNanos, COMMAND_INTERVAL_NANOS))
                return () -> reply.accept("请间隔一秒提交远程竞技命令。");
            lastCommandAtNanos.entrySet().removeIf(entry -> RelayRetryTiming.due(entry.getValue(), nowNanos, COMMAND_INTERVAL_NANOS));
            if (lastCommandAtNanos.size() >= 4096) return () -> reply.accept("远程竞技请求繁忙，请稍后再试。");
            lastCommandAtNanos.put(actor, nowNanos);
            String destination = policy.clustered() ? policy.currentOwner() : target;
            if (destination.isEmpty()) return () -> reply.accept("竞技集群正在恢复，请稍后重试。");
            long deadline = now + ArenaRelayPacket.MAX_LIFETIME_MILLIS;
            if (destination.equals(settings.serverId())) return () -> {
                if (millis.getAsLong() >= deadline) { reply.accept(EXPIRED); return; }
                if (!retain(job)) return;
                try {
                    transport.local(requestActor, command, deadline, result -> deliver(job, () -> reply.accept(
                            result == null ? "竞技集群结果待复核，请稍后查询。" : result)));
                } catch (RuntimeException failure) {
                    release(job); warning.accept("Could not submit local arena command", failure); reply.accept(FAILED);
                }
            };
            ArenaRelayPacket request = policy.coordinate(ArenaRelayPacket.request(settings.serverId(), destination,
                    UUID.randomUUID(), actor, command.arguments(), now, deadline));
            try { outbox.save(request.requestId(), ArenaRelayPacketCodec.encode(request, settings.secretFor(destination))); }
            catch (IOException | IllegalArgumentException | IllegalStateException failure) {
                if (failure instanceof RelayStoragePaths.CommitUncertainException) warning.accept("Arena relay outbox paused", failure);
                return () -> reply.accept(RelayStoragePaths.failureMessage("跨服竞技请求未能排队：", failure));
            }
            return () -> {
                reply.accept("跨服竞技请求已持久排队，requestId=" + request.requestId() + "。有效期 30 秒。");
                dispatch(transport);
            };
        }, () -> reply.accept(EXPIRED), () -> reply.accept(FAILED), () -> { })) {
            permit.close(); reply.accept(failed ? FAILED : BUSY);
        }
    }

    /** One scan, including its callback, may be outstanding. All filesystem work stays on the owner worker. */
    void dispatch(Transport transport) {
        if (closing || failed || outbox.isPaused() || !scanning.compareAndSet(false, true)) return;
        Map<UUID, Long> previousAttempts = Map.copyOf(lastDispatchNanos);
        long orderingNanos = nanos.getAsLong();
        if (!submit(null, job -> {
            final List<PeerCommandOutboxStore.PendingRequest> stored;
            try { stored = outbox.loadAll(); }
            catch (IOException failure) {
                warning.accept("Could not read arena relay outbox: " + failure.getMessage(), failure);
                return () -> { };
            }
            List<Forward> forwards = new ArrayList<>();
            List<Feedback> feedback = new ArrayList<>();
            Set<UUID> present = new HashSet<>();
            for (var record : stored) {
                if (outbox.isPaused()) break;
                present.add(record.requestId());
                byte[] encoded;
                ArenaRelayPacket request;
                ArenaRelayCommand command;
                try {
                    encoded = record.packet();
                    request = decodePending(record, encoded);
                    command = parsePending(request);
                } catch (IllegalArgumentException invalid) {
                    warning.accept("Retained invalid arena relay request " + record.requestId(), invalid);
                    continue;
                }
                if (request.expired(millis.getAsLong())) {
                    try {
                        if (removeUnchanged(record.requestId(), encoded)) {
                            present.remove(record.requestId()); feedback.add(new Feedback(request.actorId(), TIMEOUT));
                        }
                    } catch (IOException failure) {
                        warning.accept("Could not remove expired arena relay request: " + failure.getMessage(), failure);
                        if (failure instanceof RelayStoragePaths.CommitUncertainException)
                            feedback.add(new Feedback(request.actorId(), RelayStoragePaths.failureMessage("", failure)));
                    }
                } else forwards.add(new Forward(request, command, encoded,
                        RelayRetryTiming.age(previousAttempts.get(request.requestId()), orderingNanos)));
            }
            forwards.sort(Comparator.comparingLong(Forward::retryAge).reversed()
                    .thenComparing(value -> value.request().requestId(), RelayRetryTiming::compareIds));
            return () -> {
                lastDispatchNanos.keySet().retainAll(present);
                for (Feedback value : feedback) transport.feedback(value.actor(), value.message());
                long now = millis.getAsLong();
                long nowNanos = nanos.getAsLong();
                if (!dispatchWindowStarted || nowNanos - dispatchWindowNanos >= DISPATCH_WINDOW_NANOS) {
                    dispatchWindowStarted = true; dispatchWindowNanos = nowNanos; dispatchedInWindow = 0;
                }
                for (Forward record : forwards) {
                    if (closing || failed || outbox.isPaused() || dispatchedInWindow >= MAX_DISPATCH_PER_WINDOW) return;
                    ArenaRelayPacket request = record.request();
                    if (request.expired(now)) continue; // Cleanup on the next worker scan; never renew a deadline.
                    if (!RelayRetryTiming.due(lastDispatchNanos.get(request.requestId()), nowNanos, RETRY_NANOS)) continue;
                    String destination = request.clustered() ? policy.currentOwner() : request.targetServer();
                    if (destination.isEmpty()) continue;
                    if (destination.equals(settings.serverId())) {
                        if (localDispatches.add(request.requestId())) {
                            lastDispatchNanos.put(request.requestId(), nowNanos); dispatchedInWindow++;
                            try {
                                transport.local(request.actorId(), record.command(), request.expiresAtMillis(), result -> {
                                    localDispatches.remove(request.requestId());
                                    if (result != null) receiveResult(request.requestId(), request.actorId(),
                                            request::equals, result, transport);
                                });
                            } catch (RuntimeException failure) {
                                localDispatches.remove(request.requestId());
                                warning.accept("Could not dispatch local arena relay request", failure);
                            }
                        }
                        continue;
                    }
                    byte[] routed = request.clustered() && !destination.equals(request.targetServer())
                            ? ArenaRelayPacketCodec.encode(request.retarget(destination), settings.secretFor(destination)) : record.packet();
                    if (!transport.forward(destination, routed)) break;
                    lastDispatchNanos.put(request.requestId(), nowNanos); dispatchedInWindow++;
                }
            };
        }, () -> { }, () -> { }, () -> scanning.set(false))) scanning.set(false);
    }

    void receiveResponse(ArenaRelayPacket response, Transport transport) {
        if (response.kind() != ArenaRelayPacket.Kind.RESPONSE) return;
        receiveResult(response.requestId(), response.actorId(), request ->
                response.kind() == ArenaRelayPacket.Kind.RESPONSE && response.targetServer().equals(settings.serverId())
                && (request.clustered() ? policy.member(response.sourceServer()) : request.targetServer().equals(response.sourceServer()))
                && request.clustered() == response.clustered() && request.actorId().equals(response.actorId())
                && request.createdAtMillis() == response.createdAtMillis() && request.expiresAtMillis() == response.expiresAtMillis()
                && request.authorityServer().equals(response.authorityServer())
                // The durable cluster request retains its first destination; the wire request follows the owner.
                && response.requestDigest() != null
                && response.requestDigest().equals(ArenaRelayPacketCodec.requestDigest(request.clustered()
                        ? request.retarget(response.sourceServer()) : request)), response.response(), transport);
    }

    private void receiveResult(UUID id, UUID actor, java.util.function.Predicate<ArenaRelayPacket> matches,
                               String message, Transport transport) {
        if (closing || failed || outbox.isPaused() || !transport.online(actor) || !responding.add(id)) return;
        AtomicInteger phases = new AtomicInteger(1);
        Runnable settled = () -> { if (phases.decrementAndGet() == 0) responding.remove(id); };
        if (!submit(null, job -> {
            final byte[] encoded;
            try {
                var stored = outbox.load(id).orElse(null);
                if (stored == null) return () -> { };
                encoded = stored.packet();
                ArenaRelayPacket request = decodePending(stored, encoded);
                parsePending(request);
                if (!matches.test(request)) return () -> { };
            } catch (IOException | IllegalArgumentException failure) {
                warning.accept("Could not commit arena relay response: " + failure.getMessage(), failure);
                return () -> { };
            }
            return () -> {
                if (!transport.online(actor)) return;
                phases.incrementAndGet();
                if (!submit(null, ignored -> removeAcknowledged(id, encoded, actor, message, transport),
                        () -> { }, () -> { }, settled)) settled.run();
            };
        }, () -> { }, () -> { }, settled)) settled.run();
    }

    private Runnable removeAcknowledged(UUID requestId, byte[] expected, UUID actor,
                                        String message, Transport transport) {
        try {
            if (!transport.stillConnected(actor)) return () -> { };
            var current = outbox.load(requestId).orElse(null);
            if (current == null) return () -> { };
            if (!Arrays.equals(current.packet(), expected)) throw new IOException("Arena relay outbox changed before response deletion");
            if (!transport.stillConnected(actor) || !outbox.remove(requestId)) return () -> { };
            return () -> {
                lastDispatchNanos.remove(requestId);
                transport.feedback(actor, "远程竞技结果 | " + message);
            };
        } catch (IOException | IllegalArgumentException failure) {
            warning.accept("Could not commit arena relay response: " + failure.getMessage(), failure);
            return failure instanceof RelayStoragePaths.CommitUncertainException
                    ? () -> transport.feedback(actor, RelayStoragePaths.failureMessage("", failure)) : () -> { };
        }
    }

    private boolean removeUnchanged(UUID requestId, byte[] expected) throws IOException {
        var current = outbox.load(requestId).orElse(null);
        if (current == null) return false;
        if (!Arrays.equals(current.packet(), expected)) throw new IOException("Arena relay outbox changed before deletion");
        return outbox.remove(requestId);
    }

    private ArenaRelayPacket decodePending(PeerCommandOutboxStore.PendingRequest stored) {
        ArenaRelayPacket packet = decodePending(stored, stored.packet());
        parsePending(packet);
        return packet;
    }

    private ArenaRelayPacket decodePending(PeerCommandOutboxStore.PendingRequest stored, byte[] encoded) {
        try {
            ArenaRelayPacket packet = RelayPacketAuthentication.arenaOutgoing(encoded, settings);
            if (!packet.requestId().equals(stored.requestId()) || packet.kind() != ArenaRelayPacket.Kind.REQUEST
                    || packet.clustered() != policy.clustered() || !packet.authorityServer().equals(policy.authorityServer()))
                throw new IllegalArgumentException("Arena relay outbox identity or authority mismatch");
            policy.requireTarget(packet.targetServer());
            return packet;
        } catch (IllegalArgumentException ignored) { /* Retain requests that current configuration cannot authenticate. */ }
        throw new IllegalArgumentException("No configured peer authenticates this arena request");
    }

    private ArenaRelayCommand parsePending(ArenaRelayPacket packet) {
        try {
            return ArenaRelayCommand.parse(packet.arguments());
        } catch (IllegalArgumentException ignored) {
            throw new IllegalArgumentException("No configured peer authenticates this arena request");
        }
    }

    private boolean submit(PlayerRequestGate.Permit permit, java.util.function.Function<Job, Runnable> work,
                           Runnable expired, Runnable rejected, Runnable settled) {
        Job job = new Job(permit, settled);
        synchronized (lifecycle) {
            if (closing || failed || pending.size() >= PlayerRequestGate.MAX_PENDING) return false;
            pending.add(job);
        }
        try {
            worker.execute(() -> {
                boolean delivered = false;
                try {
                    if (closing) return;
                    Runnable completion;
                    try {
                        completion = (permit != null ? !permit.current() : nanos.getAsLong() - job.enqueued >= PlayerRequestGate.MAX_QUEUE_NANOS)
                                ? expired : failed ? rejected : work.apply(job);
                    } catch (RuntimeException | LinkageError failure) {
                        failed = true;
                        warning.accept("Arena outbox worker failed; restart and inspect pending packets", failure);
                        completion = rejected;
                    }
                    deliver(job, completion); delivered = true;
                } finally { if (!delivered) release(job); }
            });
            return true;
        } catch (java.util.concurrent.RejectedExecutionException failure) {
            // The caller owns settlement on a failed admission, including its shared submission permit.
            // If close already settled this job, it was admitted and cancelled; do not settle twice.
            synchronized (lifecycle) { return !pending.remove(job); }
        }
    }

    private void deliver(Job job, Runnable completion) {
        boolean scheduled = false;
        try {
            if (!closing) {
                callbacks.accept(() -> {
                    synchronized (lifecycle) {
                        if (closing) { release(job); return; }
                        runningCallbacks++;
                    }
                    try { completion.run(); }
                    finally {
                        release(job);
                        synchronized (lifecycle) { runningCallbacks--; lifecycle.notifyAll(); }
                    }
                });
                scheduled = true;
            }
        } catch (java.util.concurrent.RejectedExecutionException | org.bukkit.plugin.IllegalPluginAccessException ignored) {
            // Durable packets remain retryable even when a stopped global scheduler cannot deliver a result.
        } finally { if (!scheduled) release(job); }
    }

    private boolean retain(Job job) {
        synchronized (lifecycle) {
            if (closing || !pending.contains(job)) return false;
            job.holds++;
            return true;
        }
    }

    private void release(Job job) {
        synchronized (lifecycle) {
            if (!pending.contains(job) || --job.holds != 0) return;
            pending.remove(job);
        }
        if (job.permit != null) job.permit.close();
        job.settled.run();
    }

    private void finish(Job job) {
        synchronized (lifecycle) { if (!pending.remove(job)) return; }
        if (job.permit != null) job.permit.close();
        job.settled.run();
    }

    boolean close() {
        List<Job> abandoned;
        synchronized (lifecycle) {
            closing = true; worker.shutdown(); abandoned = List.copyOf(pending);
        }
        abandoned.forEach(this::finish);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try {
            if (worker.awaitTermination(5, TimeUnit.SECONDS)) {
                synchronized (lifecycle) {
                    while (runningCallbacks != 0) {
                        long remaining = deadline - System.nanoTime();
                        if (remaining <= 0) break;
                        TimeUnit.NANOSECONDS.timedWait(lifecycle, remaining);
                    }
                    if (runningCallbacks == 0) return true;
                }
            }
            warning.accept("Arena outbox worker or callback exit was not confirmed; inspect pending packets before restart", null);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt(); warning.accept("Interrupted while waiting for arena outbox to stop", failure);
        }
        return false;
    }

    interface Transport {
        boolean forward(String target, byte[] packet);
        boolean online(UUID actor);
        /** Thread-safe connection snapshot; no Bukkit calls from the storage worker. */
        boolean stillConnected(UUID actor);
        void feedback(UUID actor, String message);
        void local(UUID actor, ArenaRelayCommand command, long expiresAt, Consumer<String> reply);
        /** Production transports retain this session authorization through the room-worker queue. */
        default void local(ArenaCommandActor actor, ArenaRelayCommand command, long expiresAt, Consumer<String> reply) {
            local(actor.id(), command, expiresAt, reply);
        }
    }

    private record Forward(ArenaRelayPacket request, ArenaRelayCommand command, byte[] packet, long retryAge) { }
    private record Feedback(UUID actor, String message) { }
    private final class Job {
        final PlayerRequestGate.Permit permit;
        final Runnable settled;
        final long enqueued = nanos.getAsLong();
        int holds = 1;
        Job(PlayerRequestGate.Permit permit, Runnable settled) { this.permit = permit; this.settled = settled; }
    }
}
