package dev.stargenesis.paper;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;

/** Bounded admission shared by local and relayed commands, before any scheduler or storage work. */
final class ArenaRequestGate {
    static final int MAX_PENDING = 256;
    static final int MAX_PENDING_PER_ACTOR = 4;
    static final int MAX_ACTORS = 4096;
    static final int BURST = 8;
    static final long TOKEN_NANOS = 250_000_000L;
    static final long IDLE_NANOS = 60_000_000_000L;
    private static final long MAX_CREDIT = BURST * TOKEN_NANOS;
    private final LongSupplier clock;
    private final Map<UUID, Actor> actors = new HashMap<>();
    private int pending;
    private boolean closed;

    ArenaRequestGate() { this(System::nanoTime); }

    ArenaRequestGate(LongSupplier clock) { this.clock = Objects.requireNonNull(clock); }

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
        return new Permit(actor);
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
        private boolean released;

        private Permit(Actor actor) { this.actor = actor; }

        @Override public void close() {
            synchronized (ArenaRequestGate.this) {
                if (released) return;
                released = true;
                actor.pending--;
                pending--;
            }
        }
    }
}
