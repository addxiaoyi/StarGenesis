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

class PlayerRequestGateTest {
    @Test
    void actorBurstCannotStarveAnotherPlayerAndRefillsGradually() {
        AtomicLong now = new AtomicLong(-1_000_000_000L);
        PlayerRequestGate gate = new PlayerRequestGate(now::get);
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
        PlayerRequestGate gate = new PlayerRequestGate(now::get);
        UUID player = new UUID(0, 1);
        List<PlayerRequestGate.Permit> held = new ArrayList<>();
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
        held.forEach(PlayerRequestGate.Permit::close);
        try (var ignored = acquire(gate, player)) {
            assertThrows(IllegalStateException.class, () -> { throw new IllegalStateException("storage failed"); });
        }
        acquire(gate, player).close();
    }

    @Test
    void totalQueuedWorkIsBoundedAcrossManyActors() {
        PlayerRequestGate gate = new PlayerRequestGate(() -> 0L);
        List<PlayerRequestGate.Permit> held = new ArrayList<>();
        for (int i = 0; i < 256; i++) held.add(acquire(gate, new UUID(0, i)));
        UUID waiting = new UUID(0, 1000);
        assertNull(gate.tryAcquire(waiting));
        held.removeFirst().close();
        held.add(acquire(gate, waiting));
        assertNull(gate.tryAcquire(new UUID(0, 1001)));
        held.forEach(PlayerRequestGate.Permit::close);
        acquire(gate, waiting).close();
    }

    @Test
    void cyclingIdentitiesCannotEvictAnActiveLimitAndIdleEntriesAreReclaimed() {
        AtomicLong now = new AtomicLong();
        PlayerRequestGate gate = new PlayerRequestGate(now::get);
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
        PlayerRequestGate gate = new PlayerRequestGate(() -> 0L);
        UUID player = new UUID(0, 1);
        CountDownLatch start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(8)) {
            var attempts = new ArrayList<java.util.concurrent.Future<PlayerRequestGate.Permit>>();
            for (int i = 0; i < 32; i++) attempts.add(workers.submit(() -> {
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return gate.tryAcquire(player);
            }));
            start.countDown();
            var held = new ArrayList<PlayerRequestGate.Permit>();
            for (var attempt : attempts) {
                var permit = attempt.get(5, TimeUnit.SECONDS);
                if (permit != null) held.add(permit);
            }
            assertEquals(4, held.size());
            held.forEach(PlayerRequestGate.Permit::close);
        }
        acquire(gate, player).close();
    }

    @Test
    void nanoTimeWraparoundAndShutdownDoNotBypassAdmission() {
        AtomicLong now = new AtomicLong(Long.MAX_VALUE - 100);
        PlayerRequestGate gate = new PlayerRequestGate(now::get);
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

    @Test
    void rejectedSubmissionsNeverReachTheSchedulerOrWriteWorkAndOtherActorsCanProceed() {
        PlayerRequestGate gate = new PlayerRequestGate(() -> 0L);
        var scheduled = new ArrayList<Runnable>();
        var writes = new ArrayList<UUID>();
        UUID first = new UUID(0, 1), other = new UUID(0, 2);
        int accepted = 0;
        for (int i = 0; i < 2_000; i++)
            if (gate.schedule(first, scheduled::add, () -> writes.add(first), () -> fail("Unexpected expiry"))) accepted++;
        assertEquals(4, accepted);
        assertEquals(4, scheduled.size());
        assertTrue(writes.isEmpty());
        assertTrue(gate.schedule(other, scheduled::add, () -> writes.add(other), () -> fail("Unexpected expiry")));
        scheduled.forEach(Runnable::run);
        scheduled.forEach(Runnable::run);
        assertEquals(List.of(first, first, first, first, other), writes);
        assertTrue(gate.schedule(first, Runnable::run, () -> writes.add(first), () -> fail("Unexpected expiry")));
    }

    @Test
    void submissionExpiryAndShutdownDoNotCreateDeferredWrites() {
        AtomicLong now = new AtomicLong(Long.MAX_VALUE - 100);
        PlayerRequestGate gate = new PlayerRequestGate(now::get);
        var scheduled = new ArrayList<Runnable>();
        var expired = new java.util.concurrent.atomic.AtomicInteger();
        UUID player = new UUID(0, 1);
        assertTrue(gate.schedule(player, scheduled::add, () -> fail("Expired write"), expired::incrementAndGet));
        now.addAndGet(30_000_000_000L);
        scheduled.getFirst().run();
        scheduled.getFirst().run();
        assertEquals(1, expired.get());
        assertTrue(gate.schedule(player, scheduled::add, () -> fail("Stopped write"), () -> fail("Shutdown callback")));
        gate.close();
        scheduled.getLast().run();
        assertFalse(gate.schedule(player, task -> fail("Stopped scheduler"), () -> fail(), () -> fail()));
    }

    @Test
    void schedulingWorkAndExpiryCallbackFailuresReleaseSubmissionCapacity() {
        AtomicLong now = new AtomicLong();
        PlayerRequestGate gate = new PlayerRequestGate(now::get);
        UUID player = new UUID(0, 1);
        for (int i = 0; i < 20; i++) {
            now.addAndGet(1_000_000_000L);
            assertThrows(IllegalStateException.class, () -> gate.schedule(player,
                    task -> { throw new IllegalStateException("scheduler stopped"); }, () -> fail(), () -> fail()));
            assertThrows(IllegalStateException.class, () -> gate.schedule(player, Runnable::run,
                    () -> { throw new IllegalStateException("write failed"); }, () -> fail()));
            var scheduled = new ArrayList<Runnable>();
            assertTrue(gate.schedule(player, scheduled::add, () -> fail(),
                    () -> { throw new IllegalStateException("reply failed"); }));
            now.addAndGet(30_000_000_000L);
            assertThrows(IllegalStateException.class, scheduled.getFirst()::run);
            var held = new ArrayList<Runnable>();
            for (int j = 0; j < 4; j++) assertTrue(gate.schedule(player, held::add, () -> { }, () -> fail()));
            assertFalse(gate.schedule(player, held::add, () -> fail(), () -> fail()));
            held.forEach(Runnable::run);
        }
    }

    @Test
    void concurrentExecutionOfOneScheduledTaskCanStartItsWriteOnlyOnce() throws Exception {
        PlayerRequestGate gate = new PlayerRequestGate(() -> 0L);
        var scheduled = new ArrayList<Runnable>();
        var writes = new java.util.concurrent.atomic.AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1), finish = new CountDownLatch(1);
        assertTrue(gate.schedule(new UUID(0, 1), scheduled::add, () -> {
            writes.incrementAndGet(); entered.countDown();
            try { assertTrue(finish.await(5, TimeUnit.SECONDS)); }
            catch (InterruptedException failure) { throw new AssertionError(failure); }
        }, () -> fail()));
        try (var worker = Executors.newSingleThreadExecutor()) {
            var active = worker.submit(scheduled.getFirst());
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                scheduled.getFirst().run();
                assertEquals(1, writes.get());
            } finally { finish.countDown(); }
            active.get(5, TimeUnit.SECONDS);
        }
    }

    private static PlayerRequestGate.Permit acquire(PlayerRequestGate gate, UUID actor) {
        var permit = gate.tryAcquire(actor);
        assertNotNull(permit);
        return permit;
    }

    @Test
    void retirementCannotReleaseTheCapacityOfAnAlreadyRunningEntityTask() throws Exception {
        PlayerRequestGate gate = new PlayerRequestGate(() -> 0L);
        UUID player = new UUID(0, 1);
        var scheduled = new ArrayList<Runnable>();
        var retired = new ArrayList<Runnable>();
        CountDownLatch entered = new CountDownLatch(1), finish = new CountDownLatch(1);
        assertTrue(gate.schedule(player, (work, cancel) -> { scheduled.add(work); retired.add(cancel); return true; }, () -> {
            entered.countDown();
            try { assertTrue(finish.await(5, TimeUnit.SECONDS)); }
            catch (InterruptedException failure) { throw new AssertionError(failure); }
        }, () -> fail(), () -> fail("Running task cannot be retired")));
        var held = new ArrayList<PlayerRequestGate.Permit>();
        for (int i = 0; i < 3; i++) held.add(acquire(gate, player));
        try (var workers = Executors.newSingleThreadExecutor()) {
            var active = workers.submit(scheduled.getFirst());
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                retired.getFirst().run();
                assertNull(gate.tryAcquire(player));
            } finally { finish.countDown(); }
            active.get(5, TimeUnit.SECONDS);
        }
        held.add(acquire(gate, player));
        assertNull(gate.tryAcquire(player));
        held.forEach(PlayerRequestGate.Permit::close);
    }
}
