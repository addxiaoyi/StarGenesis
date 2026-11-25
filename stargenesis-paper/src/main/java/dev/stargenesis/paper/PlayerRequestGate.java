package dev.stargenesis.paper;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Bounded player admission before scheduler or storage work; each service owns its gate. */
final class PlayerRequestGate {
    static final int MAX_PENDING = 256;
    static final int MAX_PENDING_PER_ACTOR = 4;
    static final int MAX_ACTORS = 4096;
    static final int BURST = 8;
    static final long TOKEN_NANOS = 250_000_000L;
    static final long IDLE_NANOS = 60_000_000_000L;
    static final long MAX_QUEUE_NANOS = 30_000_000_000L;
    private static final long MAX_CREDIT = BURST * TOKEN_NANOS;
    private final LongSupplier clock;
    private final Map<UUID, Actor> actors = new HashMap<>();
    private int pending;
    private boolean closed;

    PlayerRequestGate() { this(System::nanoTime); }

    PlayerRequestGate(LongSupplier clock) { this.clock = Objects.requireNonNull(clock); }

    synchronized Permit tryAcquire(UUID actorId) {
        Objects.requireNonNull(actorId, "actorId");
        if (closed || pending >= MAX_PENDING) return null;
        long now = clock.getAsLong();
        Actor actor = actors.get(actorId);
        if (actor == null) {
            // Idle entries can expire, but active limits cannot be evicted by cycling UUIDs.
            actors.values().removeIf(value -> value.pending == 0 && now - value.lastSeen >= IDLE_NANOS);
            if (actors.size() >= MAX_ACTORS) return null;
            actor = new Actor(now);
            actors.put(actorId, actor);
        }
        long elapsed = now - actor.refilledAt;
        if (elapsed > 0) {
            actor.credit = Math.min(MAX_CREDIT, actor.credit + Math.min(elapsed, MAX_CREDIT));
            actor.refilledAt = now;
        }
        actor.lastSeen = now;
        if (actor.pending >= MAX_PENDING_PER_ACTOR || actor.credit < TOKEN_NANOS) return null;
        actor.credit -= TOKEN_NANOS;
        actor.pending++;
        pending++;
        return new Permit(actor, now);
    }

    boolean schedule(UUID actorId, Consumer<Runnable> scheduler, Runnable operation, Runnable expired) {
        Objects.requireNonNull(scheduler);
        Objects.requireNonNull(operation);
        Objects.requireNonNull(expired);
        Permit permit = tryAcquire(actorId);
        if (permit == null) return false;
        try { scheduler.accept(() -> permit.run(operation, expired)); }
        catch (RuntimeException failure) { permit.close(); throw failure; }
        return true;
    }

    synchronized void close() { closed = true; }

    private static final class Actor {
        private long credit = MAX_CREDIT;
        private long refilledAt;
        private long lastSeen;
        private int pending;

        private Actor(long now) { refilledAt = now; lastSeen = now; }
    }

    final class Permit implements AutoCloseable {
        private final Actor actor;
        private final long enqueuedAt;
        private boolean released;
        private boolean started;

        private Permit(Actor actor, long now) { this.actor = actor; enqueuedAt = now; }

        private void run(Runnable operation, Runnable expired) {
            final boolean stale;
            synchronized (PlayerRequestGate.this) {
                if (released || started) return;
                if (closed) { close(); return; }
                started = true;
                stale = clock.getAsLong() - enqueuedAt >= MAX_QUEUE_NANOS;
            }
            try (this) { if (stale) expired.run(); else operation.run(); }
        }

        @Override public void close() {
            synchronized (PlayerRequestGate.this) {
                if (released) return;
                released = true;
                actor.pending--;
                pending--;
            }
        }
    }
}
