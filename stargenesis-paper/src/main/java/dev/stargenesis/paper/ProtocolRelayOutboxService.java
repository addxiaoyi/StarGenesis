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
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Owns protocol source files on one worker; transport and feedback callbacks run on the global scheduler. */
final class ProtocolRelayOutboxService {
    static final String BUSY = "跨服请求过于频繁或队列繁忙，未进入发件箱；请稍后重试。";
    private static final String EXPIRED = "跨服请求排队已超过 30 秒，未创建发件箱记录；请重新提交。";
    private static final String FAILED = "跨服协议发件服务已暂停，请检查发件箱并重启后核对原请求状态。";
    private static final long RETRY_NANOS = TimeUnit.SECONDS.toNanos(5);
    private final ProtocolRelayOutboxStore outbox;
    private final ProtocolRelaySettings settings;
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

    ProtocolRelayOutboxService(ProtocolRelayOutboxStore outbox, ProtocolRelaySettings settings,
                             Consumer<Runnable> callbacks, BiConsumer<String, Throwable> warning) {
        this(outbox, settings, callbacks, warning, System::nanoTime, System::currentTimeMillis);
    }

    ProtocolRelayOutboxService(ProtocolRelayOutboxStore outbox, ProtocolRelaySettings settings,
                             Consumer<Runnable> callbacks, BiConsumer<String, Throwable> warning,
                             LongSupplier nanos, LongSupplier millis) {
        this.outbox = Objects.requireNonNull(outbox);
        this.settings = Objects.requireNonNull(settings);
        this.callbacks = Objects.requireNonNull(callbacks);
        this.warning = Objects.requireNonNull(warning);
        this.nanos = Objects.requireNonNull(nanos);
        this.millis = Objects.requireNonNull(millis);
        worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(PlayerRequestGate.MAX_PENDING),
                Thread.ofPlatform().daemon().name("StarGenesis-protocol-outbox").factory(), new ThreadPoolExecutor.AbortPolicy());
    }

    void save(Submission submission, PlayerRequestGate.Permit permit, Consumer<String> rejected, Transport transport) {
        Objects.requireNonNull(submission); Objects.requireNonNull(rejected); Objects.requireNonNull(transport);
        if (permit == null) { rejected.accept(BUSY); return; }
        if (!submit(permit, () -> {
            try {
                long now = millis.getAsLong();
                ProtocolRelayPacket packet = new ProtocolRelayPacket(settings.serverId(), submission.targetServer(),
                        submission.messageId(), submission.senderId(), submission.senderName(), submission.recipientId(),
                        submission.protocolId(), submission.payload(), now,
                        Math.addExact(now, ProtocolRelayPacketCodec.MAX_LIFETIME_MILLIS));
                outbox.save(packet.messageId(), ProtocolRelayPacketCodec.encode(packet, settings.secretFor(packet.targetServer())));
            } catch (IOException | IllegalArgumentException | IllegalStateException failure) {
                if (failure instanceof RelayStoragePaths.CommitUncertainException)
                    warning.accept("Protocol relay outbox paused", failure);
                return () -> transport.feedback(submission.senderId(), RelayStoragePaths.failureMessage("跨服协议消息未能排队：", failure));
            }
            return () -> {
                transport.feedback(submission.senderId(), "跨服协议消息已进入持久发件箱，等待目标服务器确认。");
                dispatch(transport);
            };
        }, () -> rejected.accept(EXPIRED), () -> rejected.accept(FAILED), () -> { })) {
            permit.close(); rejected.accept(failed ? FAILED : BUSY);
        }
    }

    /** Global caller; one scan, including its callback, may be pending at a time. */
    void dispatch(Transport transport) {
        if (closing || failed || outbox.isPaused() || !transport.available() || !scanning.compareAndSet(false, true)) return;
        Map<UUID, Long> previousAttempts = Map.copyOf(lastDispatchNanos);
        long orderingNanos = nanos.getAsLong();
        if (!submit(null, () -> {
            final List<ProtocolRelayOutboxStore.PendingRelay> stored;
            try { stored = outbox.loadAll(); }
            catch (IOException failure) {
                warning.accept("Could not read cross-server protocol outbox: " + failure.getMessage(), failure);
                return () -> { };
            }
            List<Forward> forwards = new ArrayList<>();
            Set<UUID> present = new HashSet<>();
            for (var record : stored) {
                if (outbox.isPaused()) break;
                present.add(record.messageId());
                byte[] encoded = record.packet();
                try {
                    ProtocolRelayPacket packet = decodePending(record, encoded);
                    forwards.add(new Forward(record.messageId(), packet.targetServer(), encoded, packet.expiresAtMillis(),
                            RelayRetryTiming.age(previousAttempts.get(record.messageId()), orderingNanos)));
                } catch (IllegalArgumentException expiredOrInvalid) {
                    try { if (removeUnchanged(record.messageId(), encoded)) present.remove(record.messageId()); }
                    catch (IOException failure) {
                        warning.accept("Could not remove expired relay packet: " + failure.getMessage(), failure);
                    }
                }
            }
            forwards.sort(Comparator.comparingLong(Forward::retryAge).reversed()
                    .thenComparing(Forward::id, RelayRetryTiming::compareIds));
            return () -> {
                lastDispatchNanos.keySet().retainAll(present);
                long now = millis.getAsLong();
                long nowNanos = nanos.getAsLong();
                for (Forward record : forwards) {
                    if (closing || failed || outbox.isPaused()) return;
                    if (record.expiresAt() <= now) continue; // A delayed callback cannot extend a packet's lifetime.
                    if (!RelayRetryTiming.due(lastDispatchNanos.get(record.id()), nowNanos, RETRY_NANOS)) continue;
                    if (!transport.forward(record.target(), record.packet())) break;
                    lastDispatchNanos.put(record.id(), nowNanos);
                }
            };
        }, () -> { }, () -> { }, () -> scanning.set(false))) scanning.set(false);
    }

    /** A durable recipient acknowledgement completes delivery even when the sender has gone offline. */
    void receiveAcknowledgement(ProtocolRelayAcknowledgement acknowledgement, Transport transport) {
        if (closing || failed || outbox.isPaused() || !responding.add(acknowledgement.messageId())) return;
        Runnable settled = () -> responding.remove(acknowledgement.messageId());
        if (!submit(null, () -> {
            ProtocolRelayPacket packet = null;
            try {
                var stored = outbox.load(acknowledgement.messageId()).orElse(null);
                if (stored == null) return () -> { };
                byte[] encoded = stored.packet();
                packet = decodePending(stored, encoded);
                if (!packet.sourceServer().equals(acknowledgement.targetServer())
                        || !packet.targetServer().equals(acknowledgement.sourceServer())) return () -> { };
                if (!ProtocolRelayPacketCodec.requestDigest(packet).equals(acknowledgement.requestDigest())) return () -> { };
                if (!removeUnchanged(stored.messageId(), encoded)) return () -> { };
                UUID sender = packet.senderId();
                return () -> {
                    lastDispatchNanos.remove(acknowledgement.messageId());
                    transport.feedback(sender, acknowledgement.accepted()
                            ? "跨服协议消息已写入目标收件箱。" : "目标服务器拒绝了跨服协议消息。");
                };
            } catch (IOException | IllegalArgumentException failure) {
                warning.accept("Could not acknowledge cross-server protocol packet: " + failure.getMessage(), failure);
                UUID sender = packet == null ? null : packet.senderId();
                return sender != null && failure instanceof RelayStoragePaths.CommitUncertainException
                        ? () -> transport.feedback(sender, RelayStoragePaths.failureMessage("", failure)) : () -> { };
            }
        }, () -> { }, () -> { }, settled)) settled.run();
    }

    private boolean removeUnchanged(UUID messageId, byte[] expected) throws IOException {
        var current = outbox.load(messageId).orElse(null);
        if (current == null) return false;
        if (!Arrays.equals(current.packet(), expected)) throw new IOException("Protocol relay outbox changed before deletion");
        return outbox.remove(messageId);
    }

    private ProtocolRelayPacket decodePending(ProtocolRelayOutboxStore.PendingRelay record) {
        return decodePending(record, record.packet());
    }

    private ProtocolRelayPacket decodePending(ProtocolRelayOutboxStore.PendingRelay record, byte[] encoded) {
        try {
            ProtocolRelayPacket packet = RelayPacketAuthentication.protocolOutgoing(encoded, settings, millis.getAsLong());
            if (!packet.messageId().equals(record.messageId())) throw new IllegalArgumentException("Outbox identity does not match its signed packet");
            return packet;
        } catch (IllegalArgumentException ignored) { /* Invalid/expired ordinary records keep the existing cleanup semantics. */ }
        throw new IllegalArgumentException("Relay packet is invalid or expired");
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
                        warning.accept("Protocol outbox worker failed; restart and inspect pending packets", failure);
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
            warning.accept("Protocol outbox worker or callback exit was not confirmed; inspect pending packets before restart", null);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt(); warning.accept("Interrupted while waiting for protocol outbox to stop", failure);
        }
        return false;
    }

    interface Transport {
        boolean available();
        boolean forward(String target, byte[] packet);
        void feedback(UUID actor, String message);
    }

    record Submission(UUID messageId, UUID senderId, String senderName, UUID recipientId,
                      String targetServer, String protocolId, String payload) { }
    private record Forward(UUID id, String target, byte[] packet, long expiresAt, long retryAge) { }
    private final class Job {
        final PlayerRequestGate.Permit permit;
        final Runnable settled;
        final long enqueued = nanos.getAsLong();
        Job(PlayerRequestGate.Permit permit, Runnable settled) { this.permit = permit; this.settled = settled; }
    }
}
