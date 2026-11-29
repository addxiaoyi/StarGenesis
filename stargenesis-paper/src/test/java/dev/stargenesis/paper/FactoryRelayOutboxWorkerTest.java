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
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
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

class FactoryRelayOutboxWorkerTest {
    private static final UUID ACTOR = new UUID(0, 901);
    private static final byte[] SECRET = new byte[32];
    private static final ProtocolRelaySettings SETTINGS = new ProtocolRelaySettings(true, "hub_a", Map.of("hub_b", SECRET));
    @TempDir Path directory;

    @Test
    void retryIntervalUsesElapsedTimeAcrossNanoTimeWraparound() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.clock.set(Long.MAX_VALUE - 3_000_000_000L);
            fixture.holdCallbacks.set(true);
            fixture.store.save(request(1).requestId(), encoded(request(1)));
            fixture.dispatch(); fixture.runGlobal(fixture.awaitHeld());
            assertEquals(request(1).requestId(), fixture.forwarded.poll());
            fixture.clock.addAndGet(5_000_000_000L);
            fixture.dispatch(); fixture.runGlobal(fixture.awaitHeld());
            assertEquals(request(1).requestId(), fixture.forwarded.poll(), "A signed nanoTime wrap must not stall a due retry");
            fixture.clock.addAndGet(4_999_999_999L);
            fixture.dispatch(); fixture.runGlobal(fixture.awaitHeld());
            assertTrue(fixture.forwarded.isEmpty(), "A retry must wait for the full five-second interval");
            fixture.clock.incrementAndGet(); fixture.dispatch(); fixture.runGlobal(fixture.awaitHeld());
            assertEquals(request(1).requestId(), fixture.forwarded.poll());
            assertArrayEquals(encoded(request(1)), Files.readAllBytes(path(request(1))));
        }
    }

    @Test
    void slowSaveAndPauseCheckLeaveGlobalSchedulerFreeAndPublishOnlyDurablePackets() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var request = request(1);
            fixture.operations.stage.set("move");
            var saved = fixture.save(request);
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            try {
                assertFalse(fixture.global.submit(fixture.store::isPaused).get(500, TimeUnit.MILLISECONDS));
                assertNotSame(fixture.globalThread.get(), fixture.operations.ioThread.get());
                assertFalse(saved.isDone()); assertFalse(Files.exists(path(request)));
                assertTrue(fixture.forwarded.isEmpty());
                fixture.operations.release.countDown();
                assertTrue(saved.get(5, TimeUnit.SECONDS).contains(request.requestId().toString()));
                assertEquals(request.requestId(), fixture.forwarded.poll(5, TimeUnit.SECONDS));
                assertArrayEquals(encoded(request), Files.readAllBytes(path(request)));
                assertSame(fixture.globalThread.get(), fixture.replyThread.get());
            } finally { fixture.operations.release.countDown(); }
        }
    }

    @Test
    void sharedSubmissionPermitsRemainHeldUntilCallbacksAndCloseSuppressesReplies() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.holdCallbacks.set(true);
            var replies = new java.util.ArrayList<CompletableFuture<String>>();
            var callbacks = new java.util.ArrayList<Runnable>();
            for (int i = 1; i <= 4; i++) replies.add(fixture.save(request(i)));
            for (int i = 0; i < 4; i++) callbacks.add(fixture.awaitHeld());
            assertTrue(fixture.save(request(5)).get(5, TimeUnit.SECONDS).contains("队列繁忙"));
            assertEquals(4, fixture.store.loadAll().size());
            assertTrue(fixture.service.close());
            for (Runnable callback : callbacks) fixture.runGlobal(callback);
            assertTrue(replies.stream().noneMatch(CompletableFuture::isDone));
            try (var permit = fixture.admission.tryAcquire(ACTOR)) { assertNotNull(permit); }
            assertTrue(fixture.forwarded.isEmpty());
        }
    }

    @Test
    void expiredQueuedSaveCreatesNoPacketAndReleasesSharedAdmission() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.operations.stage.set("move");
            var first = fixture.save(request(1));
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            var expired = fixture.save(request(2));
            fixture.clock.set(PlayerRequestGate.MAX_QUEUE_NANOS);
            fixture.operations.release.countDown();
            assertTrue(first.get(5, TimeUnit.SECONDS).contains("已持久排队"));
            assertTrue(expired.get(5, TimeUnit.SECONDS).contains("超过 30 秒"));
            assertTrue(Files.exists(path(request(1)))); assertFalse(Files.exists(path(request(2))));
            try (var permit = fixture.admission.tryAcquire(ACTOR)) { assertNotNull(permit); }
        }
    }

    @Test
    void rejectedCallbacksReleaseQuotaAndCommittedPacketStillDispatches() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.rejectCallbacks.set(true);
            for (int i = 1; i <= 4; i++) fixture.save(request(i));
            for (int i = 0; i < 4; i++) assertNotNull(fixture.rejected.poll(5, TimeUnit.SECONDS));
            fixture.rejectCallbacks.set(false);
            try (var permit = fixture.admission.tryAcquire(ACTOR)) { assertNotNull(permit); }
            fixture.dispatch();
            for (int i = 1; i <= 4; i++) assertEquals(request(i).requestId(), fixture.forwarded.poll(5, TimeUnit.SECONDS));
            assertEquals(4, fixture.store.loadAll().size());
        }
    }

    @Test
    void shutdownWaitsForSaveCancelsQueuedWriteAndRestartDispatchesOriginalBytes() throws Exception {
        byte[] original = encoded(request(1));
        try (Fixture fixture = new Fixture(); ExecutorService closer = Executors.newSingleThreadExecutor()) {
            fixture.operations.stage.set("move");
            var first = fixture.save(request(1));
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            var second = fixture.save(request(2));
            var stopped = closer.submit(fixture.service::close);
            try { assertThrows(java.util.concurrent.TimeoutException.class, () -> stopped.get(200, TimeUnit.MILLISECONDS)); }
            finally { fixture.operations.release.countDown(); }
            assertTrue(stopped.get(5, TimeUnit.SECONDS));
            assertArrayEquals(original, Files.readAllBytes(path(request(1))));
            assertFalse(Files.exists(path(request(2))));
            assertFalse(first.isDone()); assertFalse(second.isDone()); assertTrue(fixture.forwarded.isEmpty());
        }
        try (Fixture restarted = new Fixture()) {
            restarted.dispatch();
            assertEquals(request(1).requestId(), restarted.forwarded.poll(5, TimeUnit.SECONDS));
            assertArrayEquals(original, Files.readAllBytes(path(request(1))));
        }
    }

    @Test
    void actorWhoDisconnectsDuringResponseReadRetainsOriginalOutbox() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.store.save(request(1).requestId(), encoded(request(1)));
            fixture.holdCallbacks.set(true);
            fixture.operations.stage.set("directory");
            fixture.receive(response(1));
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            try {
                fixture.runGlobal(() -> { fixture.online.set(false); fixture.connected.set(false); });
                fixture.operations.release.countDown();
                fixture.runGlobal(fixture.awaitHeld());
                assertArrayEquals(encoded(request(1)), Files.readAllBytes(path(request(1))));
                assertTrue(fixture.feedback.isEmpty());
                fixture.online.set(true); fixture.connected.set(true);
                fixture.receive(response(1));
                fixture.runGlobal(fixture.awaitHeld()); fixture.runGlobal(fixture.awaitHeld());
                assertFalse(Files.exists(path(request(1)))); assertEquals("completed", fixture.feedback.poll(5, TimeUnit.SECONDS));
            } finally { fixture.operations.release.countDown(); }
        }
    }

    @Test
    void actorWhoDisconnectsWhileDeletionIsQueuedRetainsOriginalPacket() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.store.save(request(1).requestId(), encoded(request(1)));
            fixture.holdCallbacks.set(true);
            fixture.receive(response(1));
            Runnable prepared = fixture.awaitHeld();
            fixture.operations.stage.set("move");
            fixture.save(request(2));
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            try {
                fixture.runGlobal(prepared); // Online now; deletion waits behind the unrelated save.
                fixture.runGlobal(() -> { fixture.online.set(false); fixture.connected.set(false); });
                fixture.operations.release.countDown();
                Runnable saved = fixture.awaitHeld(), deleted = fixture.awaitHeld();
                fixture.runGlobal(deleted);
                assertArrayEquals(encoded(request(1)), Files.readAllBytes(path(request(1))));
                assertTrue(fixture.feedback.isEmpty());
                assertTrue(fixture.service.close()); fixture.runGlobal(saved);
            } finally { fixture.operations.release.countDown(); }
        }
    }

    @Test
    void acknowledgementRequiresMatchingActorAndPeerAndDuplicateReceivesGiveOneFeedback() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.store.save(request(1).requestId(), encoded(request(1)));
            fixture.holdCallbacks.set(true);
            fixture.receive(response(FactoryRelayPacket.request("hub_a", "hub_b", request(1).requestId(),
                    new UUID(0, 99), request(1).arguments())));
            fixture.runGlobal(fixture.awaitHeld()); assertTrue(Files.exists(path(request(1))));
            fixture.runGlobal(() -> fixture.service.receiveResponse(response(1), "hub_c", fixture.transport));
            fixture.runGlobal(fixture.awaitHeld()); assertTrue(Files.exists(path(request(1))));
            fixture.receive(response(1));
            fixture.receive(response(1));
            fixture.runGlobal(fixture.awaitHeld()); fixture.runGlobal(fixture.awaitHeld());
            assertFalse(Files.exists(path(request(1)))); assertEquals(List.of("completed"), List.copyOf(fixture.feedback));
            fixture.receive(response(1)); fixture.runGlobal(fixture.awaitHeld());
            assertEquals(List.of("completed"), List.copyOf(fixture.feedback));
        }
    }

    @Test
    void legacyResponseCannotAcknowledgeAnUnchangedRequest() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var request = request(1);
            fixture.store.save(request.requestId(), encoded(request)); fixture.holdCallbacks.set(true);
            var legacy = FactoryRelayPacket.response("hub_b", "hub_a", request.requestId(), ACTOR, "legacy");
            fixture.receive(FactoryRelayPacketCodec.decode(encoded(legacy), SECRET, "hub_a", java.util.Set.of("hub_b")));
            fixture.runGlobal(fixture.awaitHeld());
            assertArrayEquals(encoded(request), Files.readAllBytes(path(request))); assertTrue(fixture.feedback.isEmpty());
            fixture.receive(response(request)); fixture.runGlobal(fixture.awaitHeld()); fixture.runGlobal(fixture.awaitHeld());
            assertFalse(Files.exists(path(request))); assertEquals("completed", fixture.feedback.poll(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void responseForAnotherCommandCannotRemovePendingRequestWithSameIdentity() throws Exception {
        try (Fixture fixture = new Fixture()) {
            FactoryRelayPacket pending = request(1);
            FactoryRelayPacket different = FactoryRelayPacket.request(pending.sourceServer(), pending.targetServer(),
                    pending.requestId(), pending.actorId(), List.of("orders"));
            fixture.store.save(pending.requestId(), encoded(pending));
            fixture.holdCallbacks.set(true);
            fixture.receive(response(different));
            fixture.runGlobal(fixture.awaitHeld());
            fixture.dispatch(); // A scan queued after any deletion makes the file assertion deterministic.
            fixture.runGlobal(fixture.awaitHeld());
            assertArrayEquals(encoded(pending), Files.readAllBytes(path(pending)));
            assertTrue(fixture.feedback.isEmpty());
            fixture.receive(response(pending));
            fixture.runGlobal(fixture.awaitHeld()); fixture.runGlobal(fixture.awaitHeld());
            assertFalse(Files.exists(path(pending)));
            assertEquals(List.of("completed"), List.copyOf(fixture.feedback));
        }
    }

    @Test
    void replacedPacketBetweenResponseReadAndDeletionIsNotRemoved() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.store.save(request(1).requestId(), encoded(request(1)));
            fixture.holdCallbacks.set(true); fixture.receive(response(1));
            Runnable prepared = fixture.awaitHeld();
            byte[] replacement = encoded(FactoryRelayPacket.request("hub_a", "hub_b", request(1).requestId(), ACTOR, List.of("orders")));
            Files.write(path(request(1)), replacement);
            fixture.runGlobal(prepared); fixture.runGlobal(fixture.awaitHeld());
            assertArrayEquals(replacement, Files.readAllBytes(path(request(1))));
            assertTrue(fixture.feedback.isEmpty());
            assertTrue(fixture.warnings.stream().anyMatch(value -> value.contains("changed before acknowledgement")));
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {-10_000_000_000L, 0, Long.MAX_VALUE - 500_000_000L})
    void scansCoalesceAndSaturatedCarrierEventuallyServesEveryPendingIdentity(long initialNanos) throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.clock.set(initialNanos);
            for (int i = 1; i <= 3; i++) fixture.store.save(request(i).requestId(), encoded(request(i)));
            fixture.holdCallbacks.set(true); fixture.dispatch();
            Runnable scanned = fixture.awaitHeld();
            fixture.runGlobal(() -> { for (int i = 0; i < 2000; i++) fixture.service.dispatch(fixture.transport); });
            assertTrue(fixture.held.isEmpty(), "Pending scan was not coalesced through its callback");
            fixture.capacity.set(1); fixture.runGlobal(scanned);
            assertEquals(request(1).requestId(), fixture.forwarded.poll(5, TimeUnit.SECONDS));
            for (int i = 2; i <= 9; i++) {
                fixture.clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(6000)); // The first request is eligible again; a never-sent request must win.
                fixture.capacity.set(1); fixture.dispatch(); fixture.runGlobal(fixture.awaitHeld());
                assertEquals(request((i - 1) % 3 + 1).requestId(), fixture.forwarded.poll(5, TimeUnit.SECONDS));
            }
            assertEquals(3, fixture.store.loadAll().size());
        }
    }

    @Test
    void responseFloodCannotCreateUnboundedWorkOrLeakSharedSubmissionPermits() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.holdCallbacks.set(true);
            fixture.runGlobal(() -> { for (int i = 1; i <= 1000; i++) fixture.service.receiveResponse(response(i), "hub_b", fixture.transport); });
            for (int i = 0; i < PlayerRequestGate.MAX_PENDING; i++) fixture.awaitHeld();
            assertTrue(fixture.held.isEmpty());
            assertTrue(fixture.save(request(2000)).get(5, TimeUnit.SECONDS).contains("队列繁忙"));
            assertTrue(fixture.store.loadAll().isEmpty());
            assertTrue(fixture.service.close());
            try (var permit = fixture.admission.tryAcquire(ACTOR)) { assertNotNull(permit); }
        }
    }

    @Test
    void uncertainDeletionPausesDispatchAndNewSaveAndSuppressesSuccessFeedback() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.store.save(request(1).requestId(), encoded(request(1)));
            fixture.operations.failAfterDelete.set(true);
            fixture.receive(response(1));
            assertTrue(fixture.feedback.poll(5, TimeUnit.SECONDS).contains("存储结果待确认"));
            assertFalse(Files.exists(path(request(1))));
            assertTrue(fixture.store.isPaused());
            fixture.dispatch();
            assertTrue(fixture.save(request(2)).get(5, TimeUnit.SECONDS).contains("存储结果待确认"));
            assertFalse(Files.exists(path(request(2)))); assertTrue(fixture.forwarded.isEmpty());
        }
    }

    @Test
    void shutdownWaitsForActiveDeletionWithoutDeliveringLateFeedback() throws Exception {
        try (Fixture fixture = new Fixture(); ExecutorService closer = Executors.newSingleThreadExecutor()) {
            fixture.store.save(request(1).requestId(), encoded(request(1)));
            fixture.operations.stage.set("remove"); fixture.receive(response(1));
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            var stopped = closer.submit(fixture.service::close);
            try { assertThrows(java.util.concurrent.TimeoutException.class, () -> stopped.get(200, TimeUnit.MILLISECONDS)); }
            finally { fixture.operations.release.countDown(); }
            assertTrue(stopped.get(5, TimeUnit.SECONDS));
            assertFalse(Files.exists(path(request(1)))); assertTrue(fixture.feedback.isEmpty());
        }
    }

    @Test
    void shutdownReportsStorageThatDoesNotFinishWithinDeadline() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.operations.stage.set("move"); fixture.save(request(1));
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            assertFalse(fixture.service.close());
            assertTrue(fixture.warnings.stream().anyMatch(value -> value.contains("exit was not confirmed")));
            fixture.operations.release.countDown(); assertTrue(fixture.service.close());
            assertTrue(Files.exists(path(request(1))));
        }
    }

    @Test
    void unexpectedWorkerFailureFencesNewOperationsAndReleasesPermits() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.operations.unexpected.set(true);
            assertTrue(fixture.save(request(1)).get(5, TimeUnit.SECONDS).contains("已暂停"));
            assertTrue(fixture.save(request(2)).get(5, TimeUnit.SECONDS).contains("已暂停"));
            assertFalse(Files.exists(path(request(1)))); assertFalse(Files.exists(path(request(2))));
            try (var permit = fixture.admission.tryAcquire(ACTOR)) { assertNotNull(permit); }
        }
    }

    private static FactoryRelayPacket request(int id) { return FactoryRelayPacket.request("hub_a", "hub_b", new UUID(0, id), ACTOR, List.of("status")); }
    private static FactoryRelayPacket response(int id) { return response(request(id)); }
    private static FactoryRelayPacket response(FactoryRelayPacket request) {
        return FactoryRelayPacket.response(request, "completed");
    }
    private static byte[] encoded(FactoryRelayPacket packet) { return FactoryRelayPacketCodec.encode(packet, SECRET); }
    private Path path(FactoryRelayPacket packet) { return directory.resolve("factory-relay/outbox/" + packet.requestId() + ".bin"); }

    private final class Fixture implements AutoCloseable {
        final Operations operations = new Operations();
        final FactoryRelayOutboxStore store = new FactoryRelayOutboxStore(directory, operations);
        final AtomicLong clock = new AtomicLong();
        final PlayerRequestGate admission = new PlayerRequestGate(clock::get);
        final AtomicReference<Thread> globalThread = new AtomicReference<>(), replyThread = new AtomicReference<>();
        final ExecutorService global = Executors.newSingleThreadExecutor(work -> {
            Thread thread = new Thread(work, "outbox-fixture-global"); globalThread.set(thread); return thread;
        });
        final AtomicBoolean holdCallbacks = new AtomicBoolean(), rejectCallbacks = new AtomicBoolean();
        final AtomicBoolean online = new AtomicBoolean(true), connected = new AtomicBoolean(true);
        final AtomicInteger capacity = new AtomicInteger(Integer.MAX_VALUE);
        final LinkedBlockingQueue<Runnable> held = new LinkedBlockingQueue<>(), rejected = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<UUID> forwarded = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<String> feedback = new LinkedBlockingQueue<>();
        final List<String> warnings = new CopyOnWriteArrayList<>();
        final FactoryRelayOutboxService service = new FactoryRelayOutboxService(store, SETTINGS, work -> {
            if (rejectCallbacks.get()) { rejected.add(work); throw new RejectedExecutionException("fixture stopped"); }
            if (holdCallbacks.get()) held.add(work); else global.execute(work);
        }, (message, failure) -> warnings.add(message), clock::get);
        final FactoryRelayOutboxService.Transport transport = new FactoryRelayOutboxService.Transport() {
            @Override public boolean forward(String target, byte[] packet) {
                assertSame(globalThread.get(), Thread.currentThread());
                if (capacity.getAndDecrement() <= 0) return false;
                forwarded.add(FactoryRelayPacketCodec.decode(packet, SECRET, target, java.util.Set.of("hub_a")).requestId());
                return true;
            }
            @Override public boolean online(UUID actor) { assertSame(globalThread.get(), Thread.currentThread()); return online.get(); }
            @Override public boolean stillConnected(UUID actor) { assertNotSame(globalThread.get(), Thread.currentThread()); return connected.get(); }
            @Override public void feedback(UUID actor, String message) { assertSame(globalThread.get(), Thread.currentThread()); feedback.add(message); }
        };
        CompletableFuture<String> save(FactoryRelayPacket request) {
            CompletableFuture<String> reply = new CompletableFuture<>();
            service.save(request, admission.tryAcquire(request.actorId()), message -> {
                replyThread.set(Thread.currentThread()); reply.complete(message);
            }, transport);
            return reply;
        }
        void dispatch() throws Exception { runGlobal(() -> service.dispatch(transport)); }
        void receive(FactoryRelayPacket packet) throws Exception { runGlobal(() -> service.receiveResponse(packet, "hub_b", transport)); }
        void runGlobal(Runnable work) throws Exception { global.submit(work).get(5, TimeUnit.SECONDS); }
        Runnable awaitHeld() throws Exception { Runnable work = held.poll(5, TimeUnit.SECONDS); assertNotNull(work); return work; }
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
            if (failAfterDelete.compareAndSet(true, false)) throw new IOException("injected uncertain deletion");
            return removed;
        }
    }
}
