package dev.stargenesis.paper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class PlayerStorageWorkerTest {
    private static final UUID ACTOR = new UUID(0, 1);
    private final AtomicLong clock = new AtomicLong();
    private final BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
    private final List<Runnable> retired = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final List<String> warnings = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final PlayerStorageWorker worker = new PlayerStorageWorker("test-player", "测试", (message, failure) -> warnings.add(message), clock::get);
    private final AtomicInteger completed = new AtomicInteger(), abandoned = new AtomicInteger();
    private final AtomicBoolean connected = new AtomicBoolean(true);
    private final BiPredicate<Runnable, Runnable> schedule = (work, cancel) -> { callbacks.add(work); retired.add(cancel); return true; };

    @AfterEach void close() { assertTrue(worker.close()); }

    @Test void slowStorageDoesNotBlockAdmissionAndHoldsActorQuotaThroughCallback() throws Exception {
        var started = new CountDownLatch(1); var release = new CountDownLatch(1);
        try {
            assertTrue(submit(ACTOR, () -> { started.countDown(); await(release); return 1; }));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            for (int i = 0; i < 3; i++) assertTrue(submit(ACTOR, () -> 1));
            assertFalse(submit(ACTOR, () -> fail("Over quota operation ran")));
            release.countDown();
            Runnable first = take();
            assertFalse(submit(ACTOR, () -> 1), "Callback still owns the permit");
            first.run();
            assertTrue(submit(ACTOR, () -> 1));
            for (int i = 0; i < 4; i++) take().run();
            assertEquals(5, completed.get());
        } finally { release.countDown(); }
    }

    @Test void globalBudgetIncludesResultsWaitingForPlayerCallbacks() throws Exception {
        for (int i = 0; i < 256; i++) assertTrue(submit(new UUID(1, i), () -> 1));
        Runnable first = take();
        assertFalse(submit(ACTOR, () -> 1));
        first.run();
        assertTrue(submit(ACTOR, () -> 1));
        for (int i = 0; i < 256; i++) take().run();
        assertEquals(257, completed.get());
    }

    @Test void reservesCaptureBudgetBeforeCallingPlayerAndReturnsItAfterRetirement() throws Exception {
        assertTrue(worker.submit(ACTOR, connected::get, PlayerStorageWorker.MAX_CAPTURE_BYTES,
                () -> new PlayerStorageWorker.Prepared<>(PlayerStorageWorker.MAX_CAPTURE_BYTES, () -> 1), schedule,
                value -> completed.incrementAndGet(), failure -> fail(failure), abandoned::incrementAndGet));
        take(); // Keep the scheduled callback outstanding.
        assertFalse(worker.submit(new UUID(0, 2), connected::get, 1, () -> fail("Unadmitted capture ran"), schedule,
                value -> fail(), failure -> fail(), () -> fail()));
        retired.getFirst().run();
        assertTrue(submit(ACTOR, () -> 1));
        take().run();
        assertEquals(1, abandoned.get());
    }

    @Test void queuedWorkExpiresWithoutTouchingStorage() throws Exception {
        var started = new CountDownLatch(1); var release = new CountDownLatch(1);
        var expired = new AtomicInteger();
        try {
            assertTrue(submit(ACTOR, () -> { started.countDown(); await(release); return 1; }));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertTrue(worker.submit(ACTOR, connected::get, 0, () -> new PlayerStorageWorker.Prepared<>(0, () -> fail("Expired I/O ran")),
                    schedule, value -> fail(), failure -> { assertEquals(PlayerStorageWorker.expired("测试"), failure.getMessage()); expired.incrementAndGet(); }, () -> fail()));
            clock.set(PlayerRequestGate.MAX_QUEUE_NANOS);
            release.countDown(); take().run(); take().run();
            assertEquals(1, completed.get()); assertEquals(1, expired.get());
        } finally { release.countDown(); }
    }

    @Test void disconnectSkipsQueuedIoAndSuppressesAnAlreadyCommittedResult() throws Exception {
        var started = new CountDownLatch(1); var release = new CountDownLatch(1); var wrote = new AtomicInteger();
        try {
            assertTrue(submit(ACTOR, () -> { started.countDown(); await(release); return wrote.incrementAndGet(); }));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertTrue(submit(ACTOR, () -> fail("Disconnected queued I/O ran")));
            connected.set(false); release.countDown();
            assertTrue(worker.close());
            callbacks.forEach(Runnable::run);
            assertEquals(1, wrote.get()); assertEquals(0, completed.get()); assertEquals(2, abandoned.get());
        } finally { release.countDown(); }
    }

    @Test void falseThrowingAndRepeatedRetiredSchedulersSettleExactlyOnce() throws Exception {
        for (var scheduler : List.<BiPredicate<Runnable, Runnable>>of((work, cancel) -> false,
                (work, cancel) -> { throw new java.util.concurrent.RejectedExecutionException(); },
                (work, cancel) -> { cancel.run(); cancel.run(); work.run(); return true; })) {
            assertTrue(worker.submit(ACTOR, connected::get, 0, () -> new PlayerStorageWorker.Prepared<>(0, () -> 1),
                    scheduler, value -> fail(), failure -> fail(), abandoned::incrementAndGet));
        }
        assertTrue(submit(ACTOR, () -> 1)); take().run();
        assertEquals(3, abandoned.get()); assertEquals(1, completed.get());
    }

    @Test void duplicateExecutionOrRetirementDoesNotReleaseRunningCallback() throws Exception {
        assertTrue(submit(ACTOR, () -> 1));
        Runnable callback = take(); callback.run(); callback.run(); retired.getFirst().run();
        assertEquals(1, completed.get()); assertEquals(0, abandoned.get());
    }

    @Test void closeWaitsForAdmittedIoCancelsQueuedWorkAndDoesNotPublishLateUi() throws Exception {
        var started = new CountDownLatch(1); var release = new CountDownLatch(1);
        var closed = new CountDownLatch(1); var committed = new AtomicBoolean();
        try {
            assertTrue(submit(ACTOR, () -> { started.countDown(); await(release); committed.set(true); return 1; }));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertTrue(submit(ACTOR, () -> fail("Shutdown queue ran")));
            Thread closer = Thread.ofPlatform().start(() -> { assertTrue(worker.close()); closed.countDown(); });
            assertFalse(closed.await(100, TimeUnit.MILLISECONDS));
            release.countDown(); assertTrue(closed.await(5, TimeUnit.SECONDS)); closer.join();
            callbacks.forEach(Runnable::run);
            assertTrue(committed.get()); assertEquals(0, completed.get()); assertEquals(2, abandoned.get());
            assertFalse(submit(ACTOR, () -> 1));
        } finally { release.countDown(); }
    }

    @Test void closeWaitsForRunningPlayerCallbackAndRetirementCannotAbandonIt() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var closed = new CountDownLatch(1);
        try {
            assertTrue(worker.submit(ACTOR, connected::get, 0, () -> new PlayerStorageWorker.Prepared<>(0, () -> 1), schedule,
                    value -> { entered.countDown(); await(release); completed.incrementAndGet(); }, failure -> fail(), abandoned::incrementAndGet));
            Thread callback = Thread.ofPlatform().start(take());
            assertTrue(entered.await(5, TimeUnit.SECONDS)); retired.getFirst().run();
            Thread closer = Thread.ofPlatform().start(() -> { assertTrue(worker.close()); closed.countDown(); });
            assertFalse(closed.await(100, TimeUnit.MILLISECONDS)); release.countDown();
            assertTrue(closed.await(5, TimeUnit.SECONDS)); callback.join(); closer.join();
            assertEquals(1, completed.get()); assertEquals(0, abandoned.get());
        } finally { release.countDown(); }
    }

    @Test void expectedFailureAllowsRetryAndUnexpectedFailureFencesFurtherIo() throws Exception {
        var failures = new ArrayList<RuntimeException>();
        assertTrue(worker.submit(ACTOR, connected::get, 0, () -> new PlayerStorageWorker.Prepared<>(0, () -> { throw new IllegalStateException("disk"); }),
                schedule, value -> fail(), failures::add, () -> fail())); take().run();
        assertTrue(submit(ACTOR, () -> 1)); take().run();
        assertTrue(worker.submit(ACTOR, connected::get, 0, () -> new PlayerStorageWorker.Prepared<>(0, () -> { throw new NullPointerException("unexpected"); }),
                schedule, value -> fail(), failures::add, () -> fail())); take().run();
        assertFalse(submit(ACTOR, () -> 1));
        assertEquals(2, failures.size()); assertEquals(1, warnings.size());
    }

    @Test void authorizationDenialDoesNotPauseOtherPlayersStorage() throws Exception {
        var failures = new ArrayList<RuntimeException>();
        assertTrue(worker.submit(ACTOR, connected::get, 0,
                () -> new PlayerStorageWorker.Prepared<>(0, () -> { throw new SecurityException("private program"); }),
                schedule, value -> fail(), failures::add, () -> fail()));
        take().run();
        assertInstanceOf(SecurityException.class, failures.getFirst());
        assertTrue(submit(new UUID(0, 2), () -> 1)); take().run();
        assertEquals(1, completed.get()); assertTrue(warnings.isEmpty());
    }

    private boolean submit(UUID actor, Supplier<Integer> operation) {
        return worker.submit(actor, connected::get, 0, () -> new PlayerStorageWorker.Prepared<>(0, operation),
                schedule, result -> completed.addAndGet(result), failure -> fail(failure), abandoned::incrementAndGet);
    }
    private Runnable take() throws InterruptedException { Runnable result = callbacks.poll(5, TimeUnit.SECONDS); assertNotNull(result); return result; }
    private static void await(CountDownLatch latch) {
        try { if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("Latch timeout"); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
    }
}
