package dev.stargenesis.paper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class FactoryWorkerTest {
    private static final UUID OWNER = new UUID(0, 901), MEMBER = new UUID(0, 902);
    private static final List<UUID> MEMBERS = List.of(OWNER, MEMBER, new UUID(0, 903), new UUID(0, 904));
    @TempDir Path directory;

    @Test
    void slowCommitLeavesGlobalSchedulerFreeAndPublishesOnlyDurableState() throws Exception {
        try (Fixture fixture = new Fixture()) {
            byte[] original = fixture.bytes();
            fixture.operations.hold.set(true);
            var advance = fixture.execute("advance", "0", "1");
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            try {
                CountDownLatch heartbeat = new CountDownLatch(1);
                fixture.global.execute(heartbeat::countDown);
                assertTrue(heartbeat.await(500, TimeUnit.MILLISECONDS), "Factory storage blocked the global scheduler");
                assertNotSame(fixture.globalThread.get(), fixture.operations.commitThread.get());
                assertFalse(advance.isDone());
                assertArrayEquals(original, fixture.bytes());
                var query = fixture.execute("status");
                fixture.operations.release.countDown();
                assertTrue(advance.get(5, TimeUnit.SECONDS).contains("tick 1"));
                assertTrue(query.get(5, TimeUnit.SECONDS).contains("tick 1"));
                assertEquals(1, fixture.saved().tick());
                assertSame(fixture.globalThread.get(), fixture.replyThread.get());
            } finally { fixture.operations.release.countDown(); }
        }
    }

    @Test
    void relayedCommitAndDuplicateLookupStayOffGlobalAndPublishOneReceipt() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var request = request("station", "queue", "factory:frame", "11", "1");
            byte[] original = fixture.bytes();
            fixture.operations.hold.set(true);
            var first = fixture.relay(request);
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            try {
                var duplicate = fixture.global.submit(() -> fixture.relay(request)).get(500, TimeUnit.MILLISECONDS);
                assertArrayEquals(original, fixture.bytes());
                assertFalse(first.isDone());
                fixture.operations.release.countDown();
                String response = first.get(5, TimeUnit.SECONDS);
                assertTrue(response.contains("预计 tick 2"));
                assertEquals(response, duplicate.get(5, TimeUnit.SECONDS));
                assertEquals(1, fixture.saved().stationJobs().size());
                var receipts = new FactoryRelayReceiptStore(directory);
                assertEquals(1, receipts.size());
                assertEquals(response, receipts.find(request.requestId()).orElseThrow().response());
                assertFalse(Files.exists(directory.resolve("factory-relay/transaction-v1.checkpoint")));
                assertSame(fixture.globalThread.get(), fixture.replyThread.get());
            } finally { fixture.operations.release.countDown(); }
        }
    }

    @Test
    void shutdownWaitsForAdmittedCommitAndCancelsTheNextAdvance() throws Exception {
        try (Fixture fixture = new Fixture(); ExecutorService closer = Executors.newSingleThreadExecutor()) {
            fixture.operations.hold.set(true);
            var first = fixture.execute("advance", "0", "1");
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            var next = fixture.execute("advance", "1", "2");
            CountDownLatch closing = new CountDownLatch(1), closed = new CountDownLatch(1);
            closer.execute(() -> { closing.countDown(); fixture.service.close(); closed.countDown(); });
            try {
                assertTrue(closing.await(5, TimeUnit.SECONDS));
                assertFalse(closed.await(200, TimeUnit.MILLISECONDS), "Shutdown completed while storage was still writing");
                fixture.operations.release.countDown();
                assertTrue(closed.await(5, TimeUnit.SECONDS));
                fixture.global.submit(() -> { }).get(5, TimeUnit.SECONDS);
                assertEquals(1, fixture.saved().tick());
                assertFalse(first.isDone());
                assertFalse(next.isDone());
            } finally { fixture.operations.release.countDown(); }
        }
    }

    @Test
    void expiredRelayCreatesNoReceiptAndTheOriginalRequestCanRetry() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.operations.hold.set(true);
            var first = fixture.execute("advance", "0", "1");
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            var packet = request("station", "queue", "factory:frame", "11", "1");
            var expired = fixture.relay(packet);
            var local = fixture.execute("advance", "1", "2");
            fixture.clock.set(PlayerRequestGate.MAX_QUEUE_NANOS);
            fixture.operations.release.countDown();
            assertTrue(first.get(5, TimeUnit.SECONDS).contains("tick 1"));
            assertNull(expired.get(5, TimeUnit.SECONDS));
            assertTrue(local.get(5, TimeUnit.SECONDS).contains("已过期"));
            assertEquals(1, fixture.saved().tick());
            assertEquals(0, new FactoryRelayReceiptStore(directory).size());
            String response = fixture.relay(packet).get(5, TimeUnit.SECONDS);
            assertTrue(response.contains("预计 tick 3"));
            assertEquals(response, fixture.relay(packet).get(5, TimeUnit.SECONDS));
            assertEquals(1, fixture.saved().stationJobs().size());
        }
    }

    @Test
    void inspectionCollectsOnlinePlayersAndRepliesOnGlobalScheduler() throws Exception {
        try (Fixture fixture = new Fixture()) {
            CompletableFuture<FactoryService.OrganizationView> inspected = new CompletableFuture<>();
            fixture.service.inspectOrganization(OWNER, inspected::complete,
                    message -> inspected.completeExceptionally(new AssertionError(message)));
            var view = inspected.get(5, TimeUnit.SECONDS);
            assertTrue(view.factoryStarted());
            assertSame(fixture.globalThread.get(), fixture.onlineThread.get());
            assertThrows(UnsupportedOperationException.class, () -> view.onlineMembers().clear());
        }
    }

    @Test
    void pendingRepliesRetainActorQuotaAcrossLocalRelayAndInspectionAndCloseSuppressesThem() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.holdCallbacks.set(true);
            var first = fixture.execute("status");
            var second = fixture.relay(request("status"));
            CompletableFuture<FactoryService.OrganizationView> inspected = new CompletableFuture<>();
            fixture.service.inspectOrganization(OWNER, inspected::complete, message -> fail(message));
            var fourth = fixture.execute("status");
            var callbacks = new java.util.ArrayList<Runnable>();
            for (int i = 0; i < 4; i++) {
                Runnable callback = fixture.held.poll(5, TimeUnit.SECONDS); assertNotNull(callback); callbacks.add(callback);
            }
            assertTrue(fixture.execute("advance", "0", "1").get(5, TimeUnit.SECONDS).contains("队列繁忙"));
            assertNull(fixture.relay(request("advance", "0", "1")).get(5, TimeUnit.SECONDS));
            assertTrue(fixture.service.close());
            callbacks.forEach(Runnable::run);
            assertFalse(first.isDone()); assertFalse(second.isDone()); assertFalse(inspected.isDone()); assertFalse(fourth.isDone());
            assertEquals(0, fixture.saved().tick());
            assertEquals(1, new FactoryRelayReceiptStore(directory).size());
        }
    }

    @Test
    void rejectedCallbacksReleaseQuotaAndDurableRelayReplyCanBeRecovered() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.rejectCallbacks.set(true);
            var packet = request("station", "queue", "factory:frame", "11", "1");
            fixture.relay(packet);
            for (int i = 0; i < 3; i++) fixture.execute("status");
            for (int i = 0; i < 4; i++) assertNotNull(fixture.rejected.poll(5, TimeUnit.SECONDS));
            fixture.rejectCallbacks.set(false);
            assertTrue(fixture.relay(packet).get(5, TimeUnit.SECONDS).contains("预计 tick 2"));
            assertEquals(1, fixture.saved().stationJobs().size());
            assertEquals(1, new FactoryRelayReceiptStore(directory).size());
        }
    }

    @Test
    void unexpectedStorageFailureFencesLocalRelayAndInspectionWithoutTerminalReceipt() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.operations.fail.set(true);
            assertNull(fixture.relay(request("advance", "0", "1")).get(5, TimeUnit.SECONDS));
            assertTrue(fixture.execute("advance", "0", "1").get(5, TimeUnit.SECONDS).contains("已暂停"));
            CompletableFuture<String> rejected = new CompletableFuture<>();
            fixture.service.inspectOrganization(OWNER, view -> fail("Fenced inspection ran"), rejected::complete);
            assertTrue(rejected.get(5, TimeUnit.SECONDS).contains("已暂停"));
            assertEquals(0, fixture.saved().tick());
            assertEquals(0, new FactoryRelayReceiptStore(directory).size());
            assertTrue(fixture.warnings.stream().anyMatch(value -> value.contains("worker failed")));
        }
    }

    @Test
    void shutdownReportsCommitThatDoesNotFinishWithinDeadline() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.operations.hold.set(true);
            fixture.execute("advance", "0", "1");
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            assertFalse(fixture.service.close());
            assertTrue(fixture.warnings.stream().anyMatch(value -> value.contains("exit was not confirmed")));
            fixture.operations.release.countDown();
            assertTrue(fixture.service.close());
            assertEquals(1, fixture.saved().tick());
        }
    }

    @Test
    void shutdownWaitsForAnAlreadyRunningGlobalCallback() throws Exception {
        try (Fixture fixture = new Fixture(); ExecutorService closer = Executors.newSingleThreadExecutor()) {
            CountDownLatch replying = new CountDownLatch(1), releaseReply = new CountDownLatch(1);
            fixture.service.execute(OWNER, new String[] {"status"}, message -> {
                replying.countDown();
                try { assertTrue(releaseReply.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
            });
            assertTrue(replying.await(5, TimeUnit.SECONDS));
            var stopped = closer.submit(fixture.service::close);
            try { assertThrows(java.util.concurrent.TimeoutException.class, () -> stopped.get(200, TimeUnit.MILLISECONDS)); }
            finally { releaseReply.countDown(); }
            assertTrue(stopped.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void relayedShutdownFinishesWalWithoutLateReplyAndRestartReturnsOriginalResult() throws Exception {
        var packet = request("station", "queue", "factory:frame", "11", "1");
        try (Fixture fixture = new Fixture(); ExecutorService closer = Executors.newSingleThreadExecutor()) {
            // Hold the checkpoint replacement after the WAL has committed.
            fixture.operations.holdLedgerMove.set(true);
            var reply = fixture.relay(packet);
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            assertTrue(Files.exists(directory.resolve("factory-relay/transaction-v1.checkpoint")));
            var stopped = closer.submit(fixture.service::close);
            try { assertThrows(java.util.concurrent.TimeoutException.class, () -> stopped.get(200, TimeUnit.MILLISECONDS)); }
            finally { fixture.operations.release.countDown(); }
            assertTrue(stopped.get(5, TimeUnit.SECONDS));
            assertFalse(reply.isDone());
            assertEquals(1, fixture.saved().stationJobs().size());
            assertFalse(Files.exists(directory.resolve("factory-relay/transaction-v1.checkpoint")));
        }
        byte[] committed = Files.readAllBytes(directory.resolve("factory-v1.checkpoint"));
        try (ExecutorService global = Executors.newSingleThreadExecutor()) {
            FactoryService restarted = new FactoryService(directory, global::execute, List::of, message -> fail(message), new PlayerRequestGate());
            try {
                CompletableFuture<String> reply = new CompletableFuture<>();
                restarted.executeRelayed(packet, reply::complete);
                assertTrue(reply.get(5, TimeUnit.SECONDS).contains("预计 tick 2"));
                assertArrayEquals(committed, Files.readAllBytes(directory.resolve("factory-v1.checkpoint")));
                assertEquals(1, new FactoryRelayReceiptStore(directory).size());
            } finally { assertTrue(restarted.close()); }
        }
    }

    private static FactoryRelayPacket request(String... arguments) {
        return FactoryRelayPacket.request("source", "target", UUID.randomUUID(), OWNER, List.of(arguments));
    }

    private final class Fixture implements AutoCloseable {
        final Gate operations = new Gate();
        final AtomicReference<Thread> globalThread = new AtomicReference<>(), replyThread = new AtomicReference<>();
        final AtomicReference<Thread> onlineThread = new AtomicReference<>();
        final AtomicBoolean holdCallbacks = new AtomicBoolean(), rejectCallbacks = new AtomicBoolean();
        final LinkedBlockingQueue<Runnable> held = new LinkedBlockingQueue<>(), rejected = new LinkedBlockingQueue<>();
        final List<String> warnings = new CopyOnWriteArrayList<>();
        final AtomicLong clock = new AtomicLong();
        final ExecutorService global = Executors.newSingleThreadExecutor(work -> {
            Thread thread = new Thread(work, "fixture-global"); globalThread.set(thread); return thread;
        });
        final FactoryService service;
        Fixture() throws IOException {
            new FactoryCheckpointStore(directory).save(FactorySession.start(MEMBERS).checkpoint());
            service = new FactoryService(new FactoryStorage(directory, operations), work -> {
                if (rejectCallbacks.get()) { rejected.add(work); throw new RejectedExecutionException("fixture closing"); }
                if (holdCallbacks.get()) held.add(work); else global.execute(work);
            }, () -> {
                onlineThread.set(Thread.currentThread());
                return List.of(new FactoryService.OnlineMember(OWNER, "Owner"));
            }, warnings::add, new PlayerRequestGate(clock::get));
        }
        CompletableFuture<String> execute(String... arguments) {
            CompletableFuture<String> reply = new CompletableFuture<>();
            service.execute(OWNER, arguments, message -> { replyThread.set(Thread.currentThread()); reply.complete(message); });
            return reply;
        }
        CompletableFuture<String> relay(FactoryRelayPacket request) {
            CompletableFuture<String> reply = new CompletableFuture<>();
            service.executeRelayed(request, message -> { replyThread.set(Thread.currentThread()); reply.complete(message); });
            return reply;
        }
        byte[] bytes() throws IOException { return Files.readAllBytes(directory.resolve("factory-v1.checkpoint")); }
        dev.stargenesis.sim.FactoryCheckpoint saved() throws IOException {
            return new FactoryCheckpointStore(directory).load().orElseThrow();
        }
        @Override public void close() {
            operations.release.countDown(); service.close(); global.shutdown();
            try { assertTrue(global.awaitTermination(5, TimeUnit.SECONDS)); }
            catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
        }
    }

    private static final class Gate extends FactoryStorage.FileOperations {
        final AtomicBoolean hold = new AtomicBoolean(), fail = new AtomicBoolean(), holdLedgerMove = new AtomicBoolean();
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        final AtomicReference<Thread> commitThread = new AtomicReference<>();
        @Override void forceDirectory(Path path) throws IOException {
            if (fail.compareAndSet(true, false)) throw new NullPointerException("injected storage defect");
            if (hold.compareAndSet(true, false)) awaitRelease();
            super.forceDirectory(path);
        }
        @Override void move(Path temporary, Path target, boolean replace) throws IOException {
            if (target.getFileName().toString().equals("factory-v1.checkpoint") && holdLedgerMove.compareAndSet(true, false))
                awaitRelease();
            super.move(temporary, target, replace);
        }
        private void awaitRelease() throws IOException {
            commitThread.set(Thread.currentThread()); entered.countDown();
            try { if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("Diagnostic gate timed out"); }
            catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IOException(failure); }
        }
    }
}
