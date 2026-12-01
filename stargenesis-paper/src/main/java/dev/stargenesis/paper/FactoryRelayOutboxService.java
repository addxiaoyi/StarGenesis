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
import java.util.function.Supplier;

/** Owns factory source files on one worker; transport and feedback callbacks run on the global scheduler. */
final class FactoryRelayOutboxService {
    static final String BUSY = "跨服请求过于频繁或队列繁忙，未进入发件箱；请稍后重试。";
    private static final String EXPIRED = "跨服请求排队已超过 30 秒，未创建发件箱记录；请重新提交。";
    private static final String FAILED = "跨服工厂发件服务已暂停，请检查发件箱并重启后核对原请求状态。";
    private static final long RETRY_NANOS = TimeUnit.SECONDS.toNanos(5);
    private final FactoryRelayOutboxStore outbox;
    private final ProtocolRelaySettings settings;
    private final Consumer<Runnable> callbacks;
    private final BiConsumer<String, Throwable> warning;
    private final LongSupplier nanos;
    private final ThreadPoolExecutor worker;
    private final Object lifecycle = new Object();
    private final Set<Job> pending = new HashSet<>();
    private final Set<UUID> responding = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean scanning = new AtomicBoolean();
    private final Map<UUID, Long> lastDispatchNanos = new HashMap<>(); // Global scheduler only.
    private volatile boolean closing, failed;
    private int runningCallbacks;

    FactoryRelayOutboxService(FactoryRelayOutboxStore outbox, ProtocolRelaySettings settings,
                             Consumer<Runnable> callbacks, BiConsumer<String, Throwable> warning) {
        this(outbox, settings, callbacks, warning, System::nanoTime);
    }

    FactoryRelayOutboxService(FactoryRelayOutboxStore outbox, ProtocolRelaySettings settings,
                             Consumer<Runnable> callbacks, BiConsumer<String, Throwable> warning,
                             LongSupplier nanos) {
        this.outbox = Objects.requireNonNull(outbox);
        this.settings = Objects.requireNonNull(settings);
        this.callbacks = Objects.requireNonNull(callbacks);
        this.warning = Objects.requireNonNull(warning);
        this.nanos = Objects.requireNonNull(nanos);
        worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(PlayerRequestGate.MAX_PENDING),
                Thread.ofPlatform().daemon().name("StarGenesis-factory-outbox").factory(), new ThreadPoolExecutor.AbortPolicy());
    }

    void save(FactoryRelayPacket request, PlayerRequestGate.Permit permit, Consumer<String> reply, Transport transport) {
        Objects.requireNonNull(request); Objects.requireNonNull(reply); Objects.requireNonNull(transport);
        if (permit == null) { reply.accept(BUSY); return; }
        if (!submit(permit, () -> {
            try { outbox.save(request.requestId(), FactoryRelayPacketCodec.encode(request, settings.secretFor(request.targetServer()))); }
            catch (IOException | IllegalArgumentException | IllegalStateException failure) {
                if (failure instanceof RelayStoragePaths.CommitUncertainException)
                    warning.accept("Factory relay outbox paused", failure);
                return () -> reply.accept(RelayStoragePaths.failureMessage("跨服工厂请求未能排队：", failure));
            }
            return () -> {
                reply.accept("跨服工厂请求已持久排队，requestId=" + request.requestId() + "。等待目标服务器处理。");
                dispatch(transport);
            };
        }, () -> reply.accept(EXPIRED), () -> reply.accept(FAILED), () -> { })) {
            permit.close(); reply.accept(failed ? FAILED : BUSY);
        }
    }

    /** Called on the global scheduler. Only one scan, including its delivery callback, may be pending. */
    void dispatch(Transport transport) {
        if (closing || failed || outbox.isPaused() || !scanning.compareAndSet(false, true)) return;
        Map<UUID, Long> previousAttempts = Map.copyOf(lastDispatchNanos);
        long orderingNanos = nanos.getAsLong();
        if (!submit(null, () -> {
            final List<FactoryRelayOutboxStore.PendingRequest> stored;
            try { stored = outbox.loadAll(); }
            catch (IOException failure) {
                warning.accept("Could not read factory relay outbox: " + failure.getMessage(), failure);
                return () -> { };
            }
            List<Forward> forwards = new ArrayList<>();
            Set<UUID> present = new HashSet<>();
            for (var record : stored) {
                present.add(record.requestId());
                try {
                    byte[] encoded = record.packet();
                    forwards.add(new Forward(record.requestId(), decodePending(record, encoded).targetServer(), encoded,
                            RelayRetryTiming.age(previousAttempts.get(record.requestId()), orderingNanos)));
                } catch (IllegalArgumentException invalid) {
                    warning.accept("Retained an invalid factory relay outbox record " + record.requestId() + ": " + invalid.getMessage(), invalid);
                }
            }
            // A saturated carrier must not repeatedly serve the first UUIDs while starving later records.
            forwards.sort(Comparator.comparingLong(Forward::retryAge).reversed()
                    .thenComparing(Forward::id, RelayRetryTiming::compareIds));
            return () -> {
                lastDispatchNanos.keySet().retainAll(present);
                long now = nanos.getAsLong();
                for (Forward record : forwards) {
                    if (closing || failed || outbox.isPaused()) return;
                    if (!RelayRetryTiming.due(lastDispatchNanos.get(record.id()), now, RETRY_NANOS)) continue;
                    if (!transport.forward(record.target(), record.packet())) break;
                    lastDispatchNanos.put(record.id(), now);
                }
            };
        }, () -> { }, () -> { }, () -> scanning.set(false))) scanning.set(false);
    }

    /** Authenticated responses still have to match the durable source packet before any deletion. */
    void receiveResponse(FactoryRelayPacket response, String peer, Transport transport) {
        if (response.kind() != FactoryRelayPacket.Kind.RESPONSE
                || closing || failed || outbox.isPaused() || !transport.online(response.actorId())
                || !responding.add(response.requestId())) return;
        AtomicInteger phases = new AtomicInteger(1);
        Runnable settled = () -> { if (phases.decrementAndGet() == 0) responding.remove(response.requestId()); };
        if (!submit(null, () -> {
            final byte[] encoded;
            try {
                var stored = outbox.load(response.requestId()).orElse(null);
                if (stored == null) return () -> { };
                encoded = stored.packet();
                FactoryRelayPacket request = decodePending(stored, encoded);
                if (!request.targetServer().equals(peer) || !response.sourceServer().equals(peer)
                        || !response.targetServer().equals(settings.serverId())
                        || !response.actorId().equals(request.actorId())
                        || response.requestDigest() == null
                        || !response.requestDigest().equals(FactoryRelayPacketCodec.requestDigest(request))) return () -> { };
            } catch (IOException | IllegalArgumentException failure) {
                warning.accept("Could not process a factory relay response: " + failure.getMessage(), failure);
                return () -> { };
            }
            return () -> {
                if (!transport.online(response.actorId())) return;
                phases.incrementAndGet();
                if (!submit(null, () -> removeAcknowledged(response.requestId(), encoded, response, transport), () -> { }, () -> { }, settled)) settled.run();
            };
        }, () -> { }, () -> { }, settled)) settled.run();
    }

    private Runnable removeAcknowledged(UUID requestId, byte[] expected,
                                        FactoryRelayPacket response, Transport transport) {
        try {
            // This is a thread-safe connection snapshot, never a Bukkit call from the file worker.
            if (!transport.stillConnected(response.actorId())) return () -> { };
            var current = outbox.load(requestId).orElse(null);
            if (current == null) return () -> { };
            if (!Arrays.equals(current.packet(), expected))
                throw new IOException("Factory relay outbox changed before acknowledgement deletion");
            if (!transport.stillConnected(response.actorId())) return () -> { };
            if (!outbox.remove(requestId)) return () -> { };
            return () -> {
                lastDispatchNanos.remove(requestId);
                transport.feedback(response.actorId(), response.response());
            };
        } catch (IOException | IllegalArgumentException failure) {
            warning.accept("Could not process a factory relay response: " + failure.getMessage(), failure);
            return failure instanceof RelayStoragePaths.CommitUncertainException
                    ? () -> transport.feedback(response.actorId(), RelayStoragePaths.failureMessage("", failure)) : () -> { };
        }
    }

    private FactoryRelayPacket decodePending(FactoryRelayOutboxStore.PendingRequest record) {
        return decodePending(record, record.packet());
    }

    private FactoryRelayPacket decodePending(FactoryRelayOutboxStore.PendingRequest record, byte[] encoded) {
        try {
            FactoryRelayPacket packet = RelayPacketAuthentication.factoryOutgoing(encoded, settings);
            if (!packet.requestId().equals(record.requestId()) || packet.kind() != FactoryRelayPacket.Kind.REQUEST)
                throw new IllegalArgumentException("Factory relay outbox identity does not match its packet");
            return packet;
        } catch (IllegalArgumentException ignored) { /* Retain records that no configured peer can authenticate. */ }
        throw new IllegalArgumentException("No configured peer authenticates the pending factory request");
    }

    private boolean submit(PlayerRequestGate.Permit permit, Supplier<Runnable> work,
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
                                ? expired : failed ? rejected : work.get();
                    } catch (RuntimeException | LinkageError failure) {
                        failed = true;
                        warning.accept("Factory outbox worker failed; restart and inspect pending packets", failure);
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

    private void release(Job job) {
        synchronized (lifecycle) {
            if (!pending.remove(job)) return;
        }
        if (job.permit != null) job.permit.close();
        job.settled.run();
    }

    boolean close() {
        List<Job> abandoned;
        synchronized (lifecycle) {
            closing = true; worker.shutdown(); abandoned = List.copyOf(pending);
        }
        abandoned.forEach(this::release);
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
            warning.accept("Factory outbox worker or callback exit was not confirmed; inspect pending packets before restart", null);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt(); warning.accept("Interrupted while waiting for factory outbox to stop", failure);
        }
        return false;
    }

    interface Transport {
        boolean forward(String target, byte[] packet);
        boolean online(UUID actor);
        /** Reads only a thread-safe connection snapshot; may be called by the file worker. */
        boolean stillConnected(UUID actor);
        void feedback(UUID actor, String message);
    }

    private record Forward(UUID id, String target, byte[] packet, long retryAge) { }
    private final class Job {
        final PlayerRequestGate.Permit permit;
        final Runnable settled;
        final long enqueued = nanos.getAsLong();
        Job(PlayerRequestGate.Permit permit, Runnable settled) { this.permit = permit; this.settled = settled; }
    }
}
