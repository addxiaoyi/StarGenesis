package dev.stargenesis.paper;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.BiPredicate;
import java.util.function.LongSupplier;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/** Bounded player admission before scheduler or storage work; each service owns its gate. */
final class PlayerRequestGate {
    static final int MAX_PENDING = 256;
    static final int MAX_PENDING_PER_ACTOR = 4;
    static final int MAX_ACTORS = 4096;
    static final int BURST = 8;
    static final long TOKEN_NANOS = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(250);
    static final long IDLE_NANOS = 60_000_000_000L;
    static final long MAX_QUEUE_NANOS = 30_000_000_000L;
    private final LongSupplier clock;
    private final int maximumPerActor;
    private final long tokenNanos, maximumCredit, maximumQueueNanos;
    private final Map<UUID, Actor> actors = new HashMap<>();
    private int pending;
    private boolean closed;

    PlayerRequestGate() { this(System::nanoTime); }

    PlayerRequestGate(LongSupplier clock) {
        this(clock, MAX_PENDING_PER_ACTOR, BURST, TOKEN_NANOS, MAX_QUEUE_NANOS);
    }

    PlayerRequestGate(LongSupplier clock, int maximumPerActor, int burst, long tokenNanos, long maximumQueueNanos) {
        this.clock = Objects.requireNonNull(clock);
        if (maximumPerActor < 1 || maximumPerActor > MAX_PENDING || burst < 1
                || tokenNanos < 1 || maximumQueueNanos < 1) throw new IllegalArgumentException("Invalid request limits");
        this.maximumPerActor = maximumPerActor;
        this.tokenNanos = tokenNanos;
        this.maximumCredit = Math.multiplyExact((long) burst, tokenNanos);
        this.maximumQueueNanos = maximumQueueNanos;
    }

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
            actor.credit += Math.min(elapsed, maximumCredit - actor.credit);
            actor.refilledAt = now;
        }
        actor.lastSeen = now;
        if (actor.pending >= maximumPerActor || actor.credit < tokenNanos) return null;
        actor.credit -= tokenNanos;
        actor.pending++;
        pending++;
        return new Permit(actor, now);
    }

    boolean schedule(UUID actorId, Consumer<Runnable> scheduler, Runnable operation, Runnable expired) {
        Objects.requireNonNull(scheduler);
        return schedule(actorId, (work, retired) -> { scheduler.accept(work); return true; }, operation, expired, () -> { });
    }

    boolean schedule(UUID actorId, BiPredicate<Runnable, Runnable> scheduler, Runnable operation,
                     Runnable expired, Runnable retired) {
        Objects.requireNonNull(operation);
        return scheduleAsync(actorId, scheduler, done -> {
            try { operation.run(); } finally { done.run(); }
        }, expired, retired);
    }

    boolean scheduleAsync(UUID actorId, BiPredicate<Runnable, Runnable> scheduler, Consumer<Runnable> operation,
                          Runnable expired, Runnable retired) {
        Objects.requireNonNull(operation);
        return scheduleAsyncChecked(actorId, scheduler, (current, done) -> operation.accept(done), expired, retired);
    }

    boolean scheduleAsyncChecked(UUID actorId, BiPredicate<Runnable, Runnable> scheduler,
                                 BiConsumer<BooleanSupplier, Runnable> operation, Runnable expired, Runnable retired) {
        Objects.requireNonNull(scheduler);
        Objects.requireNonNull(operation);
        Objects.requireNonNull(expired);
        Objects.requireNonNull(retired);
        Permit permit = tryAcquire(actorId);
        if (permit == null) return false;
        try {
            boolean scheduled = scheduler.test(() -> permit.runAsync(done -> operation.accept(permit::unexpired, done), expired, retired), () -> {
                if (permit.cancel()) retired.run();
            });
            if (!scheduled) permit.close();
            return scheduled;
        }
        catch (RuntimeException | Error failure) { permit.close(); throw failure; }
    }

    synchronized void close() { closed = true; }

    private final class Actor {
        private long credit = maximumCredit;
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

        boolean current() {
            synchronized (PlayerRequestGate.this) {
                return !started && unexpired();
            }
        }

        private boolean unexpired() {
            synchronized (PlayerRequestGate.this) {
                return !closed && !released && clock.getAsLong() - enqueuedAt < maximumQueueNanos;
            }
        }

        void run(Runnable operation, Runnable expired) {
            run(operation, expired, () -> { });
        }

        private void run(Runnable operation, Runnable expired, Runnable retired) {
            runAsync(done -> { try { operation.run(); } finally { done.run(); } }, expired, retired);
        }

        private void runAsync(Consumer<Runnable> operation, Runnable expired, Runnable retired) {
            final boolean stale, stopped;
            synchronized (PlayerRequestGate.this) {
                if (released || started) return;
                started = true;
                stopped = closed;
                stale = clock.getAsLong() - enqueuedAt >= maximumQueueNanos;
            }
            if (stopped || stale) {
                try (this) { if (stopped) retired.run(); else expired.run(); }
            } else {
                try { operation.accept(this::close); }
                catch (RuntimeException | Error failure) { close(); throw failure; }
            }
        }

        private boolean cancel() {
            synchronized (PlayerRequestGate.this) {
                if (released || started) return false;
                close();
                return true;
            }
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
