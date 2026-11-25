package dev.stargenesis.paper;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class ArenaRequestGateTest {
    @Test
    void actorBurstCannotStarveAnotherPlayerAndRefillsGradually() {
        AtomicLong now = new AtomicLong(-1_000_000_000L);
        ArenaRequestGate gate = new ArenaRequestGate(now::get);
        UUID player = new UUID(0, 1);
        for (int i = 0; i < 8; i++) acquire(gate, player).close();
        assertNull(gate.tryAcquire(player));
        acquire(gate, new UUID(0, 2)).close();
        now.addAndGet(249_999_999L);
        assertNull(gate.tryAcquire(player));
        now.incrementAndGet();
        acquire(gate, player).close();
        assertNull(gate.tryAcquire(player), "Only one request, not the entire burst, has refilled");
        now.addAndGet(100_000_000_000L);
        for (int i = 0; i < 8; i++) acquire(gate, player).close();
        assertNull(gate.tryAcquire(player), "Idle time must not accumulate an unbounded burst");
    }

    @Test
    void queuedRequestsRemainBoundedEvenAfterTokensRefillAndReleaseIsIdempotent() {
        AtomicLong now = new AtomicLong();
        ArenaRequestGate gate = new ArenaRequestGate(now::get);
        UUID player = new UUID(0, 1);
        List<ArenaRequestGate.Permit> held = new ArrayList<>();
        for (int i = 0; i < 4; i++) held.add(acquire(gate, player));
        now.set(120_000_000_000L);
        assertNull(gate.tryAcquire(player));
        // Introducing a new UUID must not expire an actor that still owns queued work.
        acquire(gate, new UUID(0, 2)).close();
        assertNull(gate.tryAcquire(player));
        held.getFirst().close();
        held.getFirst().close();
        held.add(acquire(gate, player));
        assertNull(gate.tryAcquire(player));
        held.forEach(ArenaRequestGate.Permit::close);
        try (var ignored = acquire(gate, player)) {
            assertThrows(IllegalStateException.class, () -> { throw new IllegalStateException("storage failed"); });
        }
        acquire(gate, player).close();
    }

    @Test
    void totalQueuedWorkIsBoundedAcrossManyActors() {
        ArenaRequestGate gate = new ArenaRequestGate(() -> 0L);
        List<ArenaRequestGate.Permit> held = new ArrayList<>();
        for (int i = 0; i < 256; i++) held.add(acquire(gate, new UUID(0, i)));
        UUID waiting = new UUID(0, 1000);
        assertNull(gate.tryAcquire(waiting));
        held.removeFirst().close();
        held.add(acquire(gate, waiting));
        assertNull(gate.tryAcquire(new UUID(0, 1001)));
        held.forEach(ArenaRequestGate.Permit::close);
        acquire(gate, waiting).close();
    }

    @Test
    void cyclingIdentitiesCannotEvictAnActiveLimitAndIdleEntriesAreReclaimed() {
        AtomicLong now = new AtomicLong();
        ArenaRequestGate gate = new ArenaRequestGate(now::get);
        UUID first = new UUID(0, 0);
        for (int i = 0; i < 8; i++) acquire(gate, first).close();
        for (int i = 1; i < 4096; i++) acquire(gate, new UUID(0, i)).close();
        assertNull(gate.tryAcquire(new UUID(0, 4096)));
        assertNull(gate.tryAcquire(first), "Identity churn must not reset the first actor's quota");
        now.set(60_000_000_000L);
        acquire(gate, new UUID(0, 4096)).close();
        acquire(gate, first).close();
    }

    @Test
    void concurrentLocalAndPeerAdmissionsShareTheSameActorLimit() throws Exception {
        ArenaRequestGate gate = new ArenaRequestGate(() -> 0L);
        UUID player = new UUID(0, 1);
        CountDownLatch start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(8)) {
            var attempts = new ArrayList<java.util.concurrent.Future<ArenaRequestGate.Permit>>();
            for (int i = 0; i < 32; i++) attempts.add(workers.submit(() -> {
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return gate.tryAcquire(player);
            }));
            start.countDown();
            var held = new ArrayList<ArenaRequestGate.Permit>();
            for (var attempt : attempts) {
                var permit = attempt.get(5, TimeUnit.SECONDS);
                if (permit != null) held.add(permit);
            }
            assertEquals(4, held.size());
            held.forEach(ArenaRequestGate.Permit::close);
        }
        acquire(gate, player).close();
    }

    @Test
    void nanoTimeWraparoundAndShutdownDoNotBypassAdmission() {
        AtomicLong now = new AtomicLong(Long.MAX_VALUE - 100);
        ArenaRequestGate gate = new ArenaRequestGate(now::get);
        UUID player = new UUID(0, 1);
        for (int i = 0; i < 8; i++) acquire(gate, player).close();
        now.addAndGet(250_000_000L);
        var held = acquire(gate, player);
        assertNull(gate.tryAcquire(player));
        gate.close();
        held.close();
        now.addAndGet(120_000_000_000L);
        assertNull(gate.tryAcquire(player));
        assertNull(gate.tryAcquire(new UUID(0, 2)));
    }

    private static ArenaRequestGate.Permit acquire(ArenaRequestGate gate, UUID actor) {
        var permit = gate.tryAcquire(actor);
        assertNotNull(permit);
        return permit;
    }
}
