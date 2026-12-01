package dev.stargenesis.paper;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Bounds unauthenticated transport work before allocating payloads or scheduling verification. */
final class RelayIngressQueue {
    static final int MAX_PENDING = 128;
    static final int MAX_PENDING_PER_CARRIER = 16;
    static final int MAX_CARRIERS = 4096;
    static final int CARRIER_BURST = 64;
    static final int GLOBAL_BURST = 256;
    static final long CARRIER_TOKEN_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(1) / CARRIER_BURST;
    static final long GLOBAL_TOKEN_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(1) / GLOBAL_BURST;
    static final long MAX_QUEUE_NANOS = 5_000_000_000L;
    private static final long MAX_CREDIT = java.util.concurrent.TimeUnit.SECONDS.toNanos(1);
    private static final long IDLE_NANOS = 60_000_000_000L;
    private final LongSupplier clock;
    private final Map<UUID, Carrier> carriers = new HashMap<>();
    private long globalCredit = MAX_CREDIT;
    private long globalRefilledAt;
    private long lastWarning;
    private boolean warned;
    private boolean closed;
    private int pending;

    RelayIngressQueue() { this(System::nanoTime); }

    RelayIngressQueue(LongSupplier clock) {
        this.clock = Objects.requireNonNull(clock);
        globalRefilledAt = clock.getAsLong();
    }

    boolean submit(UUID carrierId, byte[] frame, Consumer<Runnable> scheduler, Consumer<byte[]> receiver) {
        if (frame == null || frame.length < 12 || frame.length > ProtocolRelayProxyFrame.MAX_FRAME_BYTES) return false;
        Permit permit = acquire(Objects.requireNonNull(carrierId));
        if (permit == null) return false;
        final byte[] payload;
        try { payload = ProtocolRelayProxyFrame.decode(frame); }
        catch (IllegalArgumentException malformed) { permit.close(); return false; }
        try {
            scheduler.accept(() -> {
                try (permit) {
                    if (permit.current()) receiver.accept(payload);
                }
            });
        } catch (RuntimeException failure) {
            permit.close();
            throw failure;
        }
        return true;
    }

    private synchronized Permit acquire(UUID carrierId) {
        if (closed || pending >= MAX_PENDING) return null;
        long now = clock.getAsLong();
        long elapsed = now - globalRefilledAt;
        if (elapsed > 0) {
            globalCredit = refill(globalCredit, elapsed);
            globalRefilledAt = now;
        }
        if (globalCredit < GLOBAL_TOKEN_NANOS) return null;
        Carrier carrier = carriers.get(carrierId);
        if (carrier == null) {
            if (carriers.size() >= MAX_CARRIERS) {
                carriers.values().removeIf(value -> value.pending == 0 && now - value.lastSeen >= IDLE_NANOS);
            }
            if (carriers.size() >= MAX_CARRIERS) return null;
            carrier = new Carrier(now);
            carriers.put(carrierId, carrier);
        }
        elapsed = now - carrier.refilledAt;
        if (elapsed > 0) {
            carrier.credit = refill(carrier.credit, elapsed);
            carrier.refilledAt = now;
        }
        carrier.lastSeen = now;
        if (carrier.pending >= MAX_PENDING_PER_CARRIER || carrier.credit < CARRIER_TOKEN_NANOS) return null;
        carrier.credit -= CARRIER_TOKEN_NANOS;
        globalCredit -= GLOBAL_TOKEN_NANOS;
        carrier.pending++;
        pending++;
        return new Permit(carrier, now);
    }

    private static long refill(long credit, long elapsed) {
        return Math.min(MAX_CREDIT, credit + Math.min(elapsed, MAX_CREDIT));
    }

    synchronized boolean shouldWarn() {
        if (closed) return false;
        long now = clock.getAsLong();
        if (warned && now - lastWarning < 10_000_000_000L) return false;
        warned = true;
        lastWarning = now;
        return true;
    }

    synchronized void close() { closed = true; }

    private static final class Carrier {
        private long credit = MAX_CREDIT;
        private long refilledAt;
        private long lastSeen;
        private int pending;
        private Carrier(long now) { refilledAt = now; lastSeen = now; }
    }

    private final class Permit implements AutoCloseable {
        private final Carrier carrier;
        private final long enqueuedAt;
        private boolean released;

        private Permit(Carrier carrier, long now) { this.carrier = carrier; enqueuedAt = now; }

        private boolean current() {
            synchronized (RelayIngressQueue.this) {
                return !closed && !released && clock.getAsLong() - enqueuedAt < MAX_QUEUE_NANOS;
            }
        }

        @Override public void close() {
            synchronized (RelayIngressQueue.this) {
                if (released) return;
                released = true;
                carrier.pending--;
                pending--;
            }
        }
    }
}
