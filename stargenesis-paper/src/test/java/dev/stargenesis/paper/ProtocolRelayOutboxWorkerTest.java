package dev.stargenesis.paper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ProtocolRelayOutboxWorkerTest {
    private static final UUID ACTOR = new UUID(0, 901), RECIPIENT = new UUID(0, 902);
    private static final byte[] SECRET = new byte[32];
    private static final long NOW = 100_000;
    private static final ProtocolRelaySettings SETTINGS = new ProtocolRelaySettings(true, "hub_a", Map.of("hub_b", SECRET));
    @TempDir Path directory;

    @Test
    void retryIntervalUsesElapsedTimeWhilePacketExpiryStillUsesWallTime() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.clock.set(-10_000_000_000L);
            fixture.holdCallbacks.set(true); fixture.store.save(id(1), encoded(1));
            fixture.dispatch(); fixture.runGlobal(fixture.awaitHeld());
            assertEquals(id(1), fixture.forwarded.poll());
            fixture.millis.set(NOW - 10_000); fixture.clock.addAndGet(5_000_000_000L);
            fixture.dispatch(); fixture.runGlobal(fixture.awaitHeld());
            assertEquals(id(1), fixture.forwarded.poll(), "Clock rollback within allowed skew must not stall a due retry");
            fixture.millis.set(NOW + 20_000); fixture.clock.addAndGet(4_999_999_999L);
            fixture.dispatch(); fixture.runGlobal(fixture.awaitHeld());
            assertTrue(fixture.forwarded.isEmpty());
            fixture.clock.incrementAndGet(); fixture.dispatch(); fixture.runGlobal(fixture.awaitHeld());
            assertEquals(id(1), fixture.forwarded.poll());
            assertArrayEquals(encoded(1), Files.readAllBytes(path(1)));
            fixture.millis.set(NOW + ProtocolRelayPacketCodec.MAX_LIFETIME_MILLIS);
            fixture.dispatch(); fixture.runGlobal(fixture.awaitHeld());
            assertTrue(fixture.forwarded.isEmpty()); assertFalse(Files.exists(path(1)));
        }
    }

    @Test
    void slowSaveDoesNotBlockGlobalAndPublishesOnlyAfterDurableCommit() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.operations.stage.set("move"); fixture.save(1);
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            try {
                assertFalse(fixture.global.submit(fixture.store::isPaused).get(500, TimeUnit.MILLISECONDS));
                assertNotSame(fixture.globalThread.get(), fixture.operations.ioThread.get());
                assertFalse(Files.exists(path(1))); assertTrue(fixture.feedback.isEmpty()); assertTrue(fixture.forwarded.isEmpty());
                fixture.operations.release.countDown();
                assertTrue(fixture.message().contains("已进入持久发件箱"));
                assertEquals(id(1), fixture.forwarded.poll(5, TimeUnit.SECONDS));
                assertArrayEquals(encoded(1), Files.readAllBytes(path(1)));
            } finally { fixture.operations.release.countDown(); }
        }
    }

    @Test
    void sharedSubmissionQuotaRemainsHeldThroughCallbacksAndCloseReleasesIt() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.holdCallbacks.set(true);
            for (int i = 1; i <= 4; i++) fixture.save(i);
            var callbacks = new java.util.ArrayList<Runnable>();
            for (int i = 0; i < 4; i++) callbacks.add(fixture.awaitHeld());
            fixture.save(5); assertTrue(fixture.rejections.poll(5, TimeUnit.SECONDS).contains("队列繁忙"));
            assertEquals(4, fixture.store.loadAll().size());
            assertTrue(fixture.service.close());
            for (Runnable callback : callbacks) fixture.runGlobal(callback);
            assertTrue(fixture.feedback.isEmpty()); assertTrue(fixture.forwarded.isEmpty());
            try (var permit = fixture.admission.tryAcquire(ACTOR)) { assertNotNull(permit); }
        }
    }

    @Test
    void queuedSaveExpiresWithoutCreatingFileOrExtendingTheStartedMessagesLifetime() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.operations.stage.set("move"); fixture.save(1);
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            fixture.save(2); fixture.clock.set(PlayerRequestGate.MAX_QUEUE_NANOS); fixture.millis.addAndGet(30_000);
            fixture.operations.release.countDown();
            assertTrue(fixture.message().contains("已进入持久发件箱"));
            assertTrue(fixture.rejections.poll(5, TimeUnit.SECONDS).contains("超过 30 秒"));
            assertArrayEquals(encoded(1), Files.readAllBytes(path(1))); assertFalse(Files.exists(path(2)));
        }
    }

    @Test
    void messageLifetimeStartsWhenAnAdmittedQueuedSaveBegins() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.operations.stage.set("move"); fixture.save(1);
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS)); fixture.save(2);
            fixture.millis.addAndGet(10_000); fixture.clock.set(TimeUnit.SECONDS.toNanos(10));
            fixture.operations.release.countDown(); fixture.message(); fixture.message();
            var packet = ProtocolRelayPacketCodec.decode(Files.readAllBytes(path(2)), SECRET, "hub_b", Set.of("hub_a"), NOW + 10_000);
            assertEquals(NOW + 10_000, packet.createdAtMillis());
            assertEquals(NOW + 10_000 + ProtocolRelayPacketCodec.MAX_LIFETIME_MILLIS, packet.expiresAtMillis());
        }
    }

    @Test
    void rejectedGlobalCallbackReleasesAdmissionAndDurableMessageStillRetries() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.rejectCallbacks.set(true);
            for (int i = 1; i <= 4; i++) fixture.save(i);
            for (int i = 0; i < 4; i++) assertNotNull(fixture.rejected.poll(5, TimeUnit.SECONDS));
            fixture.rejectCallbacks.set(false);
            try (var permit = fixture.admission.tryAcquire(ACTOR)) { assertNotNull(permit); }
            fixture.dispatch();
            for (int i = 1; i <= 4; i++) assertEquals(id(i), fixture.forwarded.poll(5, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {-10_000_000_000L, 0, Long.MAX_VALUE - 500_000_000L})
    void scanCoalescesAndSaturatedCarrierEventuallyServesEveryPendingIdentity(long initialNanos) throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.clock.set(initialNanos);
            for (int i = 1; i <= 3; i++) fixture.store.save(id(i), encoded(i));
            fixture.holdCallbacks.set(true); fixture.dispatch(); Runnable callback = fixture.awaitHeld();
            fixture.runGlobal(() -> { for (int i = 0; i < 2000; i++) fixture.service.dispatch(fixture.transport); });
            assertTrue(fixture.held.isEmpty()); fixture.capacity.set(1); fixture.runGlobal(callback);
            assertEquals(id(1), fixture.forwarded.poll(5, TimeUnit.SECONDS));
            for (int i = 2; i <= 9; i++) {
                fixture.millis.addAndGet(6000); fixture.clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(6000)); fixture.capacity.set(1); fixture.dispatch(); fixture.runGlobal(fixture.awaitHeld());
                assertEquals(id((i - 1) % 3 + 1), fixture.forwarded.poll(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void delayedScanCallbackDoesNotSendExpiredPacketsAndNextScanCleansThem() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.store.save(id(1), encoded(1)); fixture.holdCallbacks.set(true); fixture.dispatch();
            Runnable callback = fixture.awaitHeld(); fixture.millis.set(NOW + ProtocolRelayPacketCodec.MAX_LIFETIME_MILLIS);
            fixture.runGlobal(callback); assertTrue(fixture.forwarded.isEmpty()); assertTrue(Files.exists(path(1)));
            fixture.dispatch(); fixture.runGlobal(fixture.awaitHeld());
            assertFalse(Files.exists(path(1))); assertTrue(fixture.feedback.isEmpty());
        }
    }

    @Test
    void invalidAndExpiredRecordsAreCleanedOnWorkerAndSymlinkIsRetained() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.store.save(id(1), encoded(1)); fixture.store.save(id(2), new byte[] {1, 2, 3});
            fixture.millis.set(NOW + ProtocolRelayPacketCodec.MAX_LIFETIME_MILLIS);
            fixture.operations.stage.set("remove"); fixture.holdCallbacks.set(true); fixture.dispatch();
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            try {
                assertFalse(fixture.global.submit(fixture.store::isPaused).get(500, TimeUnit.MILLISECONDS));
                fixture.operations.release.countDown(); fixture.runGlobal(fixture.awaitHeld());
                assertTrue(fixture.store.loadAll().isEmpty()); assertTrue(fixture.forwarded.isEmpty());
                Path preserved = directory.resolve("original.bin"); Files.write(preserved, encoded(1));
                Files.createSymbolicLink(path(1), preserved);
                fixture.dispatch(); fixture.runGlobal(fixture.awaitHeld());
                assertTrue(Files.isSymbolicLink(path(1))); assertArrayEquals(encoded(1), Files.readAllBytes(preserved));
            } finally { fixture.operations.release.countDown(); }
        }
    }

    @Test
    void wrongPeerCannotDeleteAndDuplicateAcksCauseOneDurableDeletionAndFeedback() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.store.save(id(1), encoded(1)); fixture.holdCallbacks.set(true);
            fixture.receive(new ProtocolRelayAcknowledgement("hub_c", "hub_a", id(1), ack(1, true).requestDigest(), true, NOW));
            fixture.runGlobal(fixture.awaitHeld()); assertTrue(Files.exists(path(1)));
            fixture.operations.stage.set("remove"); fixture.receive(ack(1, true));
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            try {
                fixture.receive(ack(1, true)); fixture.receive(ack(1, true));
                assertTrue(fixture.feedback.isEmpty()); assertTrue(Files.exists(path(1)));
                assertFalse(fixture.global.submit(fixture.store::isPaused).get(500, TimeUnit.MILLISECONDS));
                fixture.operations.release.countDown(); fixture.runGlobal(fixture.awaitHeld());
                assertEquals("跨服协议消息已写入目标收件箱。", fixture.message());
                assertFalse(Files.exists(path(1))); assertTrue(fixture.held.isEmpty()); assertTrue(fixture.feedback.isEmpty());
            } finally { fixture.operations.release.countDown(); }
        }
    }

    @Test
    void negativeAckCompletesEvenWhenNoSenderOrCarrierIsOnline() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.store.save(id(1), encoded(1)); fixture.available.set(false); fixture.receive(ack(1, false));
            assertEquals("目标服务器拒绝了跨服协议消息。", fixture.message()); assertFalse(Files.exists(path(1)));
        }
    }

    @Test
    void queuedAckExpiresWithoutFeedbackAndAnExpiredScanLaterCleansThePacket() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.holdCallbacks.set(true);
            fixture.store.save(id(1), encoded(1)); fixture.operations.stage.set("move"); fixture.save(2);
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS)); fixture.receive(ack(1, true));
            fixture.clock.set(PlayerRequestGate.MAX_QUEUE_NANOS); fixture.operations.release.countDown();
            Runnable saved = fixture.awaitHeld(), expired = fixture.awaitHeld();
            fixture.runGlobal(saved); fixture.runGlobal(expired);
            assertTrue(fixture.message().contains("已进入持久发件箱"));
            // The save callback schedules a scan; its completed callback also fences the expired ACK.
            fixture.runGlobal(fixture.awaitHeld()); assertTrue(Files.exists(path(1))); assertTrue(fixture.feedback.isEmpty());
            fixture.millis.set(NOW + ProtocolRelayPacketCodec.MAX_LIFETIME_MILLIS);
            fixture.dispatch(); fixture.runGlobal(fixture.awaitHeld()); assertFalse(Files.exists(path(1)));
        }
    }

    @Test
    void ackFloodIsBoundedAndRejectedSaveReleasesItsSharedPermit() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.holdCallbacks.set(true);
            fixture.runGlobal(() -> { for (int i = 1; i <= 1000; i++) fixture.service.receiveAcknowledgement(ack(i, true), fixture.transport); });
            for (int i = 0; i < PlayerRequestGate.MAX_PENDING; i++) fixture.awaitHeld();
            assertTrue(fixture.held.isEmpty()); fixture.save(2000);
            assertTrue(fixture.rejections.poll(5, TimeUnit.SECONDS).contains("队列繁忙"));
            assertTrue(fixture.service.close());
            try (var permit = fixture.admission.tryAcquire(ACTOR)) { assertNotNull(permit); }
        }
    }

    @Test
    void uncertainAcknowledgementDeletionPausesFurtherDispatchWithoutSuccessFeedback() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.store.save(id(1), encoded(1)); fixture.operations.failAfterDelete.set(true); fixture.receive(ack(1, true));
            assertTrue(fixture.message().contains("存储结果待确认")); assertTrue(fixture.store.isPaused());
            fixture.dispatch(); fixture.save(2); assertTrue(fixture.message().contains("存储结果待确认"));
            assertFalse(Files.exists(path(2))); assertTrue(fixture.forwarded.isEmpty());
        }
    }

    @Test
    void shutdownWaitsForSaveCancelsQueuedWriteAndRestartSendsOriginalPacket() throws Exception {
        try (Fixture fixture = new Fixture(); ExecutorService closer = Executors.newSingleThreadExecutor()) {
            fixture.operations.stage.set("move"); fixture.save(1);
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS)); fixture.save(2);
            var stopped = closer.submit(fixture.service::close);
            try { assertThrows(java.util.concurrent.TimeoutException.class, () -> stopped.get(200, TimeUnit.MILLISECONDS)); }
            finally { fixture.operations.release.countDown(); }
            assertTrue(stopped.get(5, TimeUnit.SECONDS)); assertArrayEquals(encoded(1), Files.readAllBytes(path(1)));
            assertFalse(Files.exists(path(2))); assertTrue(fixture.feedback.isEmpty());
        }
        try (Fixture restarted = new Fixture()) {
            restarted.dispatch(); assertEquals(id(1), restarted.forwarded.poll(5, TimeUnit.SECONDS));
            assertArrayEquals(encoded(1), Files.readAllBytes(path(1)));
        }
    }

    @Test
    void shutdownWaitsForDeletionAndSuppressesLateFeedback() throws Exception {
        try (Fixture fixture = new Fixture(); ExecutorService closer = Executors.newSingleThreadExecutor()) {
            fixture.store.save(id(1), encoded(1)); fixture.operations.stage.set("remove"); fixture.receive(ack(1, true));
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS)); var stopped = closer.submit(fixture.service::close);
            try { assertThrows(java.util.concurrent.TimeoutException.class, () -> stopped.get(200, TimeUnit.MILLISECONDS)); }
            finally { fixture.operations.release.countDown(); }
            assertTrue(stopped.get(5, TimeUnit.SECONDS)); assertFalse(Files.exists(path(1))); assertTrue(fixture.feedback.isEmpty());
        }
    }

    @Test
    void shutdownDeadlineReportsUnfinishedCommit() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.operations.stage.set("move"); fixture.save(1); assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            assertFalse(fixture.service.close()); fixture.operations.release.countDown(); assertTrue(fixture.service.close());
            assertTrue(Files.exists(path(1))); assertTrue(fixture.warnings.stream().anyMatch(value -> value.contains("exit was not confirmed")));
        }
    }

    @Test
    void unexpectedStorageDefectFencesServiceAndReleasesPermits() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.operations.unexpected.set(true); fixture.save(1);
            assertTrue(fixture.rejections.poll(5, TimeUnit.SECONDS).contains("已暂停")); fixture.save(2);
            assertTrue(fixture.rejections.poll(5, TimeUnit.SECONDS).contains("已暂停"));
            assertFalse(Files.exists(path(1))); assertFalse(Files.exists(path(2)));
            try (var permit = fixture.admission.tryAcquire(ACTOR)) { assertNotNull(permit); }
        }
    }

    @Test void authenticatedAckForDifferentRequestCannotDeleteOriginalOutboxOrReportAResult() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.store.save(id(1), encoded(1)); fixture.holdCallbacks.set(true);
            var original = ProtocolRelayPacketCodec.decode(encoded(1), SECRET, "hub_b", Set.of("hub_a"), NOW);
            for (String field : List.of("source", "target", "id", "sender", "name", "recipient", "protocol", "payload", "created", "expires")) {
                for (boolean accepted : new boolean[] {true, false}) {
                    var different = new ProtocolRelayAcknowledgement("hub_b", "hub_a", id(1),
                            ProtocolRelayPacketCodec.requestDigest(ProtocolRelayRequestBindingTest.changed(original, field)), accepted, NOW);
                    byte[] signed = ProtocolRelayAcknowledgementCodec.encode(different, SECRET);
                    fixture.receive(ProtocolRelayAcknowledgementCodec.decode(signed, SECRET, "hub_a", Set.of("hub_b"), NOW));
                    fixture.runGlobal(fixture.awaitHeld());
                    assertArrayEquals(encoded(1), Files.readAllBytes(path(1)), field);
                    assertTrue(fixture.feedback.isEmpty(), field); assertFalse(fixture.store.isPaused());
                }
            }
            fixture.receive(ack(1, true)); fixture.runGlobal(fixture.awaitHeld());
            assertTrue(fixture.message().contains("已写入目标收件箱")); assertFalse(Files.exists(path(1)));
        }
    }

    private static UUID id(int value) { return new UUID(0, value); }
    private static ProtocolRelayOutboxService.Submission submission(int value) {
        return new ProtocolRelayOutboxService.Submission(id(value), ACTOR, "Sender", RECIPIENT, "hub_b", "sg:starter", "sequence=2:1");
    }
    private static byte[] encoded(int value) {
        return ProtocolRelayPacketCodec.encode(new ProtocolRelayPacket("hub_a", "hub_b", id(value), ACTOR, "Sender", RECIPIENT,
                "sg:starter", "sequence=2:1", NOW, NOW + ProtocolRelayPacketCodec.MAX_LIFETIME_MILLIS), SECRET);
    }
    private static ProtocolRelayAcknowledgement ack(int value, boolean accepted) { return new ProtocolRelayAcknowledgement("hub_b", "hub_a", id(value), ProtocolRelayPacketCodec.requestDigest(ProtocolRelayPacketCodec.decode(encoded(value), SECRET, "hub_b", Set.of("hub_a"), NOW)), accepted, NOW); }
    private Path path(int value) { return directory.resolve("protocol-relay/outbox/" + id(value) + ".bin"); }

    private final class Fixture implements AutoCloseable {
        final Operations operations = new Operations();
        final ProtocolRelayOutboxStore store = new ProtocolRelayOutboxStore(directory, operations);
        final AtomicLong clock = new AtomicLong(), millis = new AtomicLong(NOW);
        final PlayerRequestGate admission = new PlayerRequestGate(clock::get);
        final AtomicReference<Thread> globalThread = new AtomicReference<>();
        final ExecutorService global = Executors.newSingleThreadExecutor(work -> { Thread thread = new Thread(work, "protocol-fixture-global"); globalThread.set(thread); return thread; });
        final AtomicBoolean holdCallbacks = new AtomicBoolean(), rejectCallbacks = new AtomicBoolean(), available = new AtomicBoolean(true);
        final AtomicInteger capacity = new AtomicInteger(Integer.MAX_VALUE);
        final LinkedBlockingQueue<Runnable> held = new LinkedBlockingQueue<>(), rejected = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<UUID> forwarded = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<String> feedback = new LinkedBlockingQueue<>(), rejections = new LinkedBlockingQueue<>();
        final List<String> warnings = new CopyOnWriteArrayList<>();
        final ProtocolRelayOutboxService service = new ProtocolRelayOutboxService(store, SETTINGS, work -> {
            if (rejectCallbacks.get()) { rejected.add(work); throw new RejectedExecutionException("fixture stopped"); }
            if (holdCallbacks.get()) held.add(work); else global.execute(work);
        }, (message, failure) -> warnings.add(message), clock::get, millis::get);
        final ProtocolRelayOutboxService.Transport transport = new ProtocolRelayOutboxService.Transport() {
            @Override public boolean available() { assertSame(globalThread.get(), Thread.currentThread()); return available.get(); }
            @Override public boolean forward(String target, byte[] packet) {
                assertSame(globalThread.get(), Thread.currentThread()); if (capacity.getAndDecrement() <= 0) return false;
                forwarded.add(ProtocolRelayPacketCodec.decode(packet, SECRET, target, Set.of("hub_a"), millis.get()).messageId()); return true;
            }
            @Override public void feedback(UUID actor, String message) { assertSame(globalThread.get(), Thread.currentThread()); feedback.add(message); }
        };
        void save(int value) { service.save(submission(value), admission.tryAcquire(ACTOR), rejections::add, transport); }
        void dispatch() throws Exception { runGlobal(() -> service.dispatch(transport)); }
        void receive(ProtocolRelayAcknowledgement acknowledgement) throws Exception { runGlobal(() -> service.receiveAcknowledgement(acknowledgement, transport)); }
        void runGlobal(Runnable work) throws Exception { global.submit(work).get(5, TimeUnit.SECONDS); }
        Runnable awaitHeld() throws Exception { Runnable work = held.poll(5, TimeUnit.SECONDS); assertNotNull(work); return work; }
        String message() throws Exception { String value = feedback.poll(5, TimeUnit.SECONDS); assertNotNull(value); return value; }
        @Override public void close() {
            operations.release.countDown(); service.close(); global.shutdown();
            try { assertTrue(global.awaitTermination(5, TimeUnit.SECONDS)); }
            catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
        }
    }

    private static final class Operations extends RelayStoragePaths.FileOperations {
        final AtomicReference<String> stage = new AtomicReference<>();
        final AtomicReference<Thread> ioThread = new AtomicReference<>();
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        final AtomicBoolean failAfterDelete = new AtomicBoolean(), unexpected = new AtomicBoolean();
        private void hold(String at) throws IOException {
            if (unexpected.compareAndSet(true, false)) throw new NullPointerException("injected worker defect");
            if (stage.compareAndSet(at, null)) {
                ioThread.set(Thread.currentThread()); entered.countDown();
                try { if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("Diagnostic gate timed out"); }
                catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IOException(failure); }
            }
        }
        @Override void forceDirectory(Path path) throws IOException { hold("directory"); super.forceDirectory(path); }
        @Override void move(Path temporary, Path target) throws IOException { hold("move"); super.move(temporary, target); }
        @Override boolean remove(Path path) throws IOException {
            hold("remove"); boolean removed = super.remove(path);
            if (failAfterDelete.compareAndSet(true, false)) throw new IOException("injected uncertain deletion"); return removed;
        }
    }
}
