package dev.stargenesis.paper;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class RelayIngressQueueTest {
    private static final byte[] FRAME = ProtocolRelayProxyFrame.encode(new byte[]{1, 2, 3});
    private static final Consumer<byte[]> IGNORE = payload -> { };

    @Test void oneCarrierCannotFillTheGlobalQueueAndPendingPayloadsRemainBounded() {
        var ingress = new RelayIngressQueue(() -> 0L);
        var work = new ArrayList<Runnable>();
        int admitted = 0;
        for (int i = 0; i < 2_000; i++) if (ingress.submit(id(0), FRAME, work::add, IGNORE)) admitted++;
        assertEquals(16, admitted);
        for (int carrier = 1; carrier < 8; carrier++)
            for (int i = 0; i < 16; i++) assertTrue(ingress.submit(id(carrier), FRAME, work::add, IGNORE));
        assertEquals(128, work.size());
        assertFalse(ingress.submit(id(8), FRAME, work::add, IGNORE));
        work.removeFirst().run();
        assertTrue(ingress.submit(id(8), FRAME, work::add, IGNORE));
        assertEquals(128, work.size());
        work.forEach(Runnable::run);
    }

    @Test void carrierAndGlobalRatesRefillGraduallyWithoutUnboundedIdleCredit() {
        AtomicLong now = new AtomicLong(-100);
        var ingress = new RelayIngressQueue(now::get);
        for (int carrier = 0; carrier < 4; carrier++) {
            for (int i = 0; i < 64; i++) assertTrue(ingress.submit(id(carrier), FRAME, Runnable::run, IGNORE));
            assertFalse(ingress.submit(id(carrier), FRAME, Runnable::run, IGNORE));
        }
        assertFalse(ingress.submit(id(4), FRAME, Runnable::run, IGNORE));
        now.addAndGet(3_906_249);
        assertFalse(ingress.submit(id(4), FRAME, Runnable::run, IGNORE));
        now.incrementAndGet();
        assertTrue(ingress.submit(id(4), FRAME, Runnable::run, IGNORE));
        assertFalse(ingress.submit(id(0), FRAME, Runnable::run, IGNORE));
        now.addAndGet(11_718_750);
        assertTrue(ingress.submit(id(0), FRAME, Runnable::run, IGNORE));
        assertFalse(ingress.submit(id(0), FRAME, Runnable::run, IGNORE));
        now.addAndGet(120_000_000_000L);
        for (int i = 0; i < 64; i++) assertTrue(ingress.submit(id(0), FRAME, Runnable::run, IGNORE));
        assertFalse(ingress.submit(id(0), FRAME, Runnable::run, IGNORE));
    }

    @Test void invalidFramesNeverScheduleAndMalformedEnvelopesConsumeAdmissionCredit() {
        AtomicLong now = new AtomicLong();
        var ingress = new RelayIngressQueue(now::get);
        Consumer<Runnable> unexpected = task -> fail("Invalid frame was scheduled");
        assertFalse(ingress.submit(id(0), null, unexpected, IGNORE));
        assertFalse(ingress.submit(id(0), new byte[11], unexpected, IGNORE));
        assertFalse(ingress.submit(id(0), new byte[ProtocolRelayProxyFrame.MAX_FRAME_BYTES + 1], unexpected, IGNORE));
        byte[] malformed = FRAME.clone();
        malformed[2] ^= 1;
        for (int i = 0; i < 64; i++) assertFalse(ingress.submit(id(0), malformed, unexpected, IGNORE));
        assertFalse(ingress.submit(id(0), FRAME, unexpected, IGNORE));
        now.set(15_625_000);
        assertTrue(ingress.submit(id(0), FRAME, Runnable::run, IGNORE));
        assertTrue(ingress.submit(id(1), FRAME, Runnable::run, IGNORE));
    }

    @Test void payloadIsCopiedBeforeSchedulingAndCompletionCannotBeReplayed() {
        var ingress = new RelayIngressQueue(() -> 0L);
        var work = new ArrayList<Runnable>();
        AtomicInteger delivered = new AtomicInteger();
        byte[] original = FRAME.clone();
        assertTrue(ingress.submit(id(0), original, work::add, payload -> {
            assertArrayEquals(new byte[]{1, 2, 3}, payload);
            delivered.incrementAndGet();
        }));
        java.util.Arrays.fill(original, (byte) 9);
        work.getFirst().run();
        work.getFirst().run();
        assertEquals(1, delivered.get());
    }

    @Test void schedulerAndReceiverFailuresReleaseEveryPermit() {
        var ingress = new RelayIngressQueue(() -> 0L);
        for (int i = 0; i < 20; i++) assertThrows(IllegalStateException.class, () ->
                ingress.submit(id(0), FRAME, task -> { throw new IllegalStateException("scheduler stopped"); }, IGNORE));
        for (int i = 0; i < 20; i++) assertThrows(IllegalStateException.class, () ->
                ingress.submit(id(0), FRAME, Runnable::run, payload -> { throw new IllegalStateException("receiver failed"); }));
        var held = new ArrayList<Runnable>();
        for (int i = 0; i < 16; i++) assertTrue(ingress.submit(id(0), FRAME, held::add, IGNORE));
        assertFalse(ingress.submit(id(0), FRAME, held::add, IGNORE));
        held.forEach(Runnable::run);
    }

    @Test void expiredAndShutdownWorkNeverReachesVerificationEvenAcrossNanoTimeWraparound() {
        AtomicLong now = new AtomicLong(Long.MAX_VALUE - 100);
        var ingress = new RelayIngressQueue(now::get);
        var work = new ArrayList<Runnable>();
        Consumer<byte[]> unexpected = payload -> fail("Stale or stopped work reached verification");
        for (int i = 0; i < 16; i++) assertTrue(ingress.submit(id(0), FRAME, work::add, unexpected));
        now.addAndGet(5_000_000_000L);
        work.forEach(Runnable::run);
        work.clear();
        assertTrue(ingress.submit(id(0), FRAME, work::add, unexpected));
        ingress.close();
        work.forEach(Runnable::run);
        assertFalse(ingress.submit(id(0), FRAME, Runnable::run, IGNORE));
        assertFalse(ingress.submit(id(1), FRAME, Runnable::run, IGNORE));
        assertFalse(ingress.shouldWarn());
    }

    @Test void identityChurnCannotEvictQueuedWorkAndIdleCarrierRecordsAreReclaimed() {
        AtomicLong now = new AtomicLong();
        var ingress = new RelayIngressQueue(now::get);
        var held = new ArrayList<Runnable>();
        for (int i = 0; i < 16; i++) assertTrue(ingress.submit(id(0), FRAME, held::add, IGNORE));
        for (int i = 1; i < 4096; i++) {
            now.addAndGet(4_000_000);
            assertTrue(ingress.submit(id(i), FRAME, Runnable::run, IGNORE));
        }
        assertFalse(ingress.submit(id(4096), FRAME, Runnable::run, IGNORE));
        now.addAndGet(60_000_000_000L);
        assertTrue(ingress.submit(id(4096), FRAME, Runnable::run, IGNORE));
        assertFalse(ingress.submit(id(0), FRAME, Runnable::run, IGNORE));
        held.forEach(Runnable::run);
        assertTrue(ingress.submit(id(0), FRAME, Runnable::run, IGNORE));
    }

    @Test void concurrentCarriersShareTheBoundAndAllWireRejectionsShareOneWarningBudget() throws Exception {
        AtomicLong now = new AtomicLong(Long.MAX_VALUE - 100);
        var ingress = new RelayIngressQueue(now::get);
        List<Runnable> work = java.util.Collections.synchronizedList(new ArrayList<>());
        CountDownLatch start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(8)) {
            var attempts = new ArrayList<java.util.concurrent.Future<Boolean>>();
            for (int i = 0; i < 512; i++) {
                UUID carrier = id(i % 32);
                attempts.add(workers.submit(() -> {
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    return ingress.submit(carrier, FRAME, work::add, IGNORE);
                }));
            }
            start.countDown();
            int admitted = 0;
            for (var attempt : attempts) if (attempt.get(5, TimeUnit.SECONDS)) admitted++;
            assertEquals(128, admitted);
        }
        work.forEach(Runnable::run);
        assertTrue(ingress.shouldWarn());
        for (int i = 0; i < 1_000; i++) assertFalse(ingress.shouldWarn());
        now.addAndGet(9_999_999_999L);
        assertFalse(ingress.shouldWarn());
        now.incrementAndGet();
        assertTrue(ingress.shouldWarn());
    }

    private static UUID id(long value) { return new UUID(0, value); }
}
