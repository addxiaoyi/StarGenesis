package dev.stargenesis.paper;

import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.DesignCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class ArenaMatchWorkerTest {
    private static final UUID HOST = new UUID(0, 1), MEMBER = new UUID(0, 2), ROOM = new UUID(0, 100);
    @TempDir Path directory;

    @Test
    void slowCommitLeavesGlobalSchedulerAvailableAndPublishesOnlyAfterDurability() throws Exception {
        try (Fixture fixture = new Fixture()) {
            byte[] saved = fixture.bytes();
            fixture.operations.hold.set(true);
            var joined = fixture.join(MEMBER, "red:2");
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            try {
                CountDownLatch heartbeat = new CountDownLatch(1);
                fixture.global.execute(heartbeat::countDown);
                assertTrue(heartbeat.await(500, TimeUnit.MILLISECONDS), "Slow arena storage blocked the global scheduler");
                assertNotSame(fixture.globalThread.get(), fixture.operations.commitThread.get());
                assertFalse(joined.isDone(), "Success cannot be published before the commit finishes");
                assertArrayEquals(saved, fixture.bytes());
                var query = fixture.status();
                assertFalse(query.isDone(), "Room queries must serialize with the pending change");
                fixture.operations.release.countDown();
                assertTrue(joined.get(5, TimeUnit.SECONDS).contains("已加入竞技房间"));
                assertTrue(query.get(5, TimeUnit.SECONDS).contains("revision 2"));
                ArenaRoom.Data committed = ArenaRoomCheckpointCodec.decode(fixture.bytes());
                assertEquals(MEMBER, committed.seats().get("red:2"));
                assertEquals(2, committed.revision());
                assertTrue(fixture.callbackThreads.stream().allMatch(thread -> thread == fixture.globalThread.get()));
            } finally { fixture.operations.release.countDown(); }
        }
    }

    @Test
    void shutdownWaitsForAdmittedCommitAndCancelsTheFollowingMutation() throws Exception {
        try (Fixture fixture = new Fixture(); ExecutorService closer = Executors.newSingleThreadExecutor()) {
            fixture.operations.hold.set(true);
            fixture.join(MEMBER, "red:2");
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            fixture.join(HOST, "blue:1");
            CountDownLatch closing = new CountDownLatch(1), closed = new CountDownLatch(1);
            closer.execute(() -> {
                closing.countDown();
                fixture.service.closeAll();
                closed.countDown();
            });
            try {
                assertTrue(closing.await(5, TimeUnit.SECONDS));
                assertFalse(closed.await(200, TimeUnit.MILLISECONDS), "Shutdown reported completion while a commit was still running");
                fixture.operations.release.countDown();
                assertTrue(closed.await(5, TimeUnit.SECONDS));
                CompletableFuture<Void> drained = new CompletableFuture<>();
                fixture.global.execute(() -> drained.complete(null));
                drained.get(5, TimeUnit.SECONDS);
                ArenaRoom.Data saved = ArenaRoomCheckpointCodec.decode(fixture.bytes());
                assertEquals(2, saved.revision());
                assertEquals(HOST, saved.seats().get("red:1"));
                assertEquals(MEMBER, saved.seats().get("red:2"));
                assertFalse(saved.seats().containsKey("blue:1"));
                assertTrue(fixture.callbackThreads.isEmpty(), "Closing suppresses late results and queued requests");
            } finally { fixture.operations.release.countDown(); }
        }
    }

    @Test
    void queuedMutationExpiresWithoutChangingTheCommittedRoster() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.operations.hold.set(true);
            var first = fixture.join(MEMBER, "red:2");
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            var expired = fixture.join(HOST, "blue:1");
            fixture.clock.addAndGet(PlayerRequestGate.MAX_QUEUE_NANOS);
            fixture.operations.release.countDown();
            assertTrue(first.get(5, TimeUnit.SECONDS).contains("已加入竞技房间"));
            assertTrue(expired.get(5, TimeUnit.SECONDS).contains("在队列中已过期"));
            ArenaRoom.Data saved = ArenaRoomCheckpointCodec.decode(fixture.bytes());
            assertEquals(2, saved.revision());
            assertEquals(HOST, saved.seats().get("red:1"));
            assertFalse(saved.seats().containsKey("blue:1"));
        }
    }

    @Test
    void admissionRemainsBoundedUntilRepliesAreDelivered() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.holdCallbacks.set(true);
            var requests = List.of(fixture.status(), fixture.status(), fixture.status(), fixture.status());
            assertTrue(fixture.status().get(5, TimeUnit.SECONDS).contains("请求过于频繁"));
            var other = fixture.request(reply -> fixture.service.status(ROOM, MEMBER, reply));
            for (int count = 0; count < 5; count++) {
                Runnable reply = fixture.heldCallbacks.poll(5, TimeUnit.SECONDS);
                assertNotNull(reply);
                fixture.global.execute(reply);
            }
            for (var request : requests) assertTrue(request.get(5, TimeUnit.SECONDS).contains("revision 1"));
            assertTrue(other.get(5, TimeUnit.SECONDS).contains("revision 1"));
            fixture.holdCallbacks.set(false);
            fixture.clock.addAndGet(1_000_000_000L);
            assertTrue(fixture.status().get(5, TimeUnit.SECONDS).contains("revision 1"));
        }
    }

    @Test
    void rejectedReplySchedulingReleasesAllAdmission() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.rejectCallbacks.set(true);
            for (int count = 0; count < 8; count++) {
                fixture.clock.addAndGet(1_000_000_000L);
                fixture.status();
                assertNotNull(fixture.rejectedCallbacks.poll(5, TimeUnit.SECONDS));
            }
            fixture.rejectCallbacks.set(false);
            fixture.clock.addAndGet(1_000_000_000L);
            assertTrue(fixture.status().get(5, TimeUnit.SECONDS).contains("revision 1"));
        }
    }

    @Test
    void unfinishedCommitMakesShutdownFailureExplicitUntilTheWorkerExits() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.operations.hold.set(true);
            fixture.join(MEMBER, "red:2");
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            assertFalse(fixture.service.closeAll());
            fixture.operations.release.countDown();
            assertTrue(fixture.service.closeAll());
            ArenaRoom.Data saved = ArenaRoomCheckpointCodec.decode(fixture.bytes());
            assertEquals(2, saved.revision());
            assertTrue(fixture.callbackThreads.isEmpty());
        }
    }

    @Test
    void unexpectedStorageFailureFencesTheServiceAndReportsTheRequest() throws Exception {
        try (Fixture fixture = new Fixture()) {
            byte[] saved = fixture.bytes();
            fixture.operations.unexpected.set(true);
            assertTrue(fixture.join(MEMBER, "red:2").get(5, TimeUnit.SECONDS).contains("内部错误"));
            fixture.clock.addAndGet(1_000_000_000L);
            assertTrue(fixture.status().get(5, TimeUnit.SECONDS).contains("Arena worker failed"));
            assertArrayEquals(saved, fixture.bytes());
            assertTrue(fixture.service.closeAll());
        }
    }

    @Test
    void closeSuppressesAlreadyQueuedResults() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.holdCallbacks.set(true);
            var result = fixture.status();
            Runnable callback = fixture.heldCallbacks.poll(5, TimeUnit.SECONDS);
            assertNotNull(callback);
            assertTrue(fixture.service.closeAll());
            callback.run();
            assertFalse(result.isDone());
            assertTrue(fixture.callbackThreads.isEmpty());
        }
    }

    @Test
    void closeWaitsForAnAlreadyRunningCallback() throws Exception {
        try (Fixture fixture = new Fixture(); ExecutorService closer = Executors.newSingleThreadExecutor()) {
            CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
            fixture.service.status(ROOM, HOST, ignored -> {
                entered.countDown();
                try { assertTrue(release.await(10, TimeUnit.SECONDS)); }
                catch (InterruptedException failure) { throw new AssertionError(failure); }
            });
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var closed = closer.submit(fixture.service::closeAll);
                assertThrows(java.util.concurrent.TimeoutException.class, () -> closed.get(200, TimeUnit.MILLISECONDS));
                release.countDown();
                assertTrue(closed.get(5, TimeUnit.SECONDS));
            } finally { release.countDown(); }
        }
    }

    private final class Fixture implements AutoCloseable {
        final AtomicReference<Thread> globalThread = new AtomicReference<>();
        final ExecutorService global = Executors.newSingleThreadExecutor(work -> {
            Thread thread = new Thread(work, "arena-test-global");
            globalThread.set(thread);
            return thread;
        });
        final AtomicLong clock = new AtomicLong(1);
        final BlockingOperations operations = new BlockingOperations();
        final AtomicBoolean holdCallbacks = new AtomicBoolean(), rejectCallbacks = new AtomicBoolean();
        final LinkedBlockingQueue<Runnable> heldCallbacks = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<Boolean> rejectedCallbacks = new LinkedBlockingQueue<>();
        final List<Thread> callbackThreads = new java.util.concurrent.CopyOnWriteArrayList<>();
        final ArenaMatchService service;

        Fixture() throws Exception {
            ArenaRuleset rules;
            try (var input = getClass().getResourceAsStream("/examples/arena_ruleset-v2.json")) {
                assertNotNull(input);
                rules = (ArenaRuleset) new DesignCodec().load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            }
            ArenaRoom room = new ArenaRoom(ROOM, HOST, rules);
            room.join(HOST, "red:1");
            new ArenaRoomStore(directory).save(room.checkpoint());
            PublishedDesignStore releases = new PublishedDesignStore(directory.resolve("published"), new DesignCodec());
            releases.seedBundled(rules);
            Logger logger = Logger.getAnonymousLogger(); logger.setUseParentHandlers(false);
            service = new ArenaMatchService(releases, new ArenaRoomStore(directory, operations),
                    new ArenaNetworkPolicy("local", ""), null,
                    new ArenaMatchService.Environment(work -> {
                        if (rejectCallbacks.get()) {
                            rejectedCallbacks.add(true);
                            throw new java.util.concurrent.RejectedExecutionException("scheduler unavailable");
                        }
                        if (holdCallbacks.get()) heldCallbacks.add(work); else global.execute(work);
                    }, ignored -> { }, (player, text) -> { }, logger, clock::get));
            service.start();
            for (int attempt = 0; ; attempt++) {
                clock.addAndGet(1_000_000_000L);
                String status = status().get(5, TimeUnit.SECONDS);
                if (status.contains("revision 1")) break;
                assertTrue(attempt < 20 && status.contains("仍在恢复"), status);
                Thread.sleep(10);
            }
            callbackThreads.clear();
        }

        CompletableFuture<String> join(UUID actor, String slot) {
            return request(reply -> service.join(ROOM, actor, slot, reply));
        }
        CompletableFuture<String> status() { return request(reply -> service.status(ROOM, HOST, reply)); }
        CompletableFuture<String> request(Consumer<Consumer<String>> action) {
            CompletableFuture<String> result = new CompletableFuture<>();
            action.accept(message -> { callbackThreads.add(Thread.currentThread()); result.complete(message); });
            return result;
        }
        byte[] bytes() throws IOException { return Files.readAllBytes(directory.resolve("arena-matches/" + ROOM + ".match")); }
        @Override public void close() throws Exception {
            operations.release.countDown();
            service.closeAll();
            global.shutdown();
            assertTrue(global.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private static final class BlockingOperations extends ArenaRoomStore.FileOperations {
        final AtomicBoolean hold = new AtomicBoolean();
        final AtomicBoolean unexpected = new AtomicBoolean();
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        final AtomicReference<Thread> commitThread = new AtomicReference<>();
        @Override void forceDirectory(Path path) throws IOException {
            if (unexpected.getAndSet(false)) throw new UnsupportedOperationException("injected unexpected failure");
            if (hold.compareAndSet(true, false)) {
                commitThread.set(Thread.currentThread());
                entered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("Test did not release held storage");
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new IOException(failure);
                }
            }
            super.forceDirectory(path);
        }
    }
}
