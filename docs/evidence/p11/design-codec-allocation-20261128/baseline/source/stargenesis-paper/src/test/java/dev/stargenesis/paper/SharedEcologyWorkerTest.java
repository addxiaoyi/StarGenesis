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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class SharedEcologyWorkerTest {
    private static final UUID OWNER = new UUID(0, 901), MEMBER = new UUID(0, 902);
    @TempDir Path directory;

    @Test
    void slowCommitLeavesGlobalSchedulerFreeAndPublishesOnlyDurableState() throws Exception {
        try (Fixture fixture = new Fixture()) {
            byte[] original = fixture.bytes();
            fixture.operations.hold.set(true);
            var step = fixture.execute("step", fixture.group.toString(), "0");
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            try {
                CountDownLatch heartbeat = new CountDownLatch(1);
                fixture.global.execute(heartbeat::countDown);
                assertTrue(heartbeat.await(500, TimeUnit.MILLISECONDS), "Shared storage blocked the global scheduler");
                assertNotSame(fixture.globalThread.get(), fixture.operations.commitThread.get());
                assertFalse(step.isDone());
                assertArrayEquals(original, fixture.bytes());
                var query = fixture.execute("status", fixture.group.toString());
                fixture.operations.release.countDown();
                assertTrue(step.get(5, TimeUnit.SECONDS).contains("第 1 步"));
                assertTrue(query.get(5, TimeUnit.SECONDS).contains("步数=1"));
                assertEquals(1, fixture.saved().checkpoint().snapshot().tick());
                assertSame(fixture.globalThread.get(), fixture.replyThread.get());
            } finally { fixture.operations.release.countDown(); }
        }
    }

    @Test
    void availabilityCheckDoesNotWaitForTheStorageMonitor() throws Exception {
        try (Fixture fixture = new Fixture(); ExecutorService menu = Executors.newSingleThreadExecutor()) {
            fixture.operations.hold.set(true);
            fixture.execute("step", fixture.group.toString(), "0");
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            try {
                var checked = menu.submit(() -> { fixture.service.requireAvailable(); return true; });
                assertTrue(checked.get(500, TimeUnit.MILLISECONDS), "Availability check waited for a file write");
            } finally { fixture.operations.release.countDown(); }
        }
    }

    @Test
    void shutdownWaitsForAdmittedCommitAndCancelsTheNextStep() throws Exception {
        try (Fixture fixture = new Fixture(); ExecutorService closer = Executors.newSingleThreadExecutor()) {
            fixture.operations.hold.set(true);
            var first = fixture.execute("step", fixture.group.toString(), "0");
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            var next = fixture.execute("step", fixture.group.toString(), "1");
            CountDownLatch closing = new CountDownLatch(1), closed = new CountDownLatch(1);
            closer.execute(() -> { closing.countDown(); fixture.service.close(); closed.countDown(); });
            try {
                assertTrue(closing.await(5, TimeUnit.SECONDS));
                assertFalse(closed.await(200, TimeUnit.MILLISECONDS), "Shutdown completed while storage was still writing");
                fixture.operations.release.countDown();
                assertTrue(closed.await(5, TimeUnit.SECONDS));
                fixture.global.submit(() -> { }).get(5, TimeUnit.SECONDS);
                assertEquals(1, fixture.saved().checkpoint().snapshot().tick());
                assertFalse(first.isDone());
                assertFalse(next.isDone());
            } finally { fixture.operations.release.countDown(); }
        }
    }

    @Test
    void expiredQueuedChangeLeavesTheCommittedGroupUntouched() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.operations.hold.set(true);
            var first = fixture.execute("step", fixture.group.toString(), "0");
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            var expired = fixture.execute("remove", fixture.group.toString(), MEMBER.toString());
            fixture.clock.set(PlayerRequestGate.MAX_QUEUE_NANOS);
            fixture.operations.release.countDown();
            assertTrue(first.get(5, TimeUnit.SECONDS).contains("第 1 步"));
            assertTrue(expired.get(5, TimeUnit.SECONDS).contains("已过期"));
            assertEquals(List.of(OWNER, MEMBER), fixture.saved().members());
        }
    }

    @Test
    void inspectionCollectsOnlinePlayersAndRepliesOnTheGlobalScheduler() throws Exception {
        try (Fixture fixture = new Fixture()) {
            CompletableFuture<SharedEcologyService.View> inspected = new CompletableFuture<>();
            fixture.service.inspect(OWNER, inspected::complete, message -> inspected.completeExceptionally(new AssertionError(message)));
            var view = inspected.get(5, TimeUnit.SECONDS);
            assertEquals(List.of(OWNER, MEMBER), view.groups().getFirst().members());
            assertSame(fixture.globalThread.get(), fixture.onlineThread.get());
            assertThrows(UnsupportedOperationException.class, () -> view.groups().clear());
            assertThrows(UnsupportedOperationException.class, () -> view.onlineMembers().clear());
        }
    }

    @Test
    void pendingRepliesRetainTheActorQuotaAndClosingSuppressesThem() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.holdCallbacks.set(true);
            var replies = new java.util.ArrayList<CompletableFuture<String>>();
            var callbacks = new java.util.ArrayList<Runnable>();
            for (int i = 0; i < 4; i++) replies.add(fixture.execute("status", fixture.group.toString()));
            for (int i = 0; i < 4; i++) {
                Runnable callback = fixture.held.poll(5, TimeUnit.SECONDS); assertNotNull(callback); callbacks.add(callback);
            }
            assertTrue(fixture.execute("disband", fixture.group.toString()).get(5, TimeUnit.SECONDS).contains("队列繁忙"));
            assertTrue(fixture.service.close());
            callbacks.forEach(Runnable::run);
            assertTrue(replies.stream().noneMatch(CompletableFuture::isDone));
            assertEquals(0, fixture.saved().checkpoint().snapshot().tick());
        }
    }

    @Test
    void rejectedCallbacksReleaseQuotaForTheNextRequest() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.rejectCallbacks.set(true);
            for (int i = 0; i < 4; i++) fixture.execute("status", fixture.group.toString());
            for (int i = 0; i < 4; i++) assertNotNull(fixture.rejected.poll(5, TimeUnit.SECONDS));
            fixture.rejectCallbacks.set(false);
            assertTrue(fixture.execute("step", fixture.group.toString(), "0").get(5, TimeUnit.SECONDS).contains("第 1 步"));
        }
    }

    @Test
    void unexpectedStorageFailureFencesLaterCommandsWithoutReplacingTheWorker() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.operations.fail.set(true);
            assertTrue(fixture.execute("step", fixture.group.toString(), "0").get(5, TimeUnit.SECONDS).contains("内部错误"));
            assertTrue(fixture.execute("disband", fixture.group.toString()).get(5, TimeUnit.SECONDS).contains("已暂停"));
            assertEquals(0, fixture.saved().checkpoint().snapshot().tick());
            assertTrue(fixture.warnings.stream().anyMatch(value -> value.contains("worker failed")));
        }
    }

    @Test
    void shutdownReportsACommitThatDoesNotFinishWithinTheDeadline() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.operations.hold.set(true);
            fixture.execute("step", fixture.group.toString(), "0");
            assertTrue(fixture.operations.entered.await(5, TimeUnit.SECONDS));
            assertFalse(fixture.service.close());
            assertTrue(fixture.warnings.stream().anyMatch(value -> value.contains("exit was not confirmed")));
            fixture.operations.release.countDown();
            assertTrue(fixture.service.close());
            assertEquals(1, fixture.saved().checkpoint().snapshot().tick());
        }
    }

    @Test
    void shutdownAlsoWaitsForAnAlreadyRunningGlobalCallback() throws Exception {
        try (Fixture fixture = new Fixture(); ExecutorService closer = Executors.newSingleThreadExecutor()) {
            CountDownLatch replying = new CountDownLatch(1), releaseReply = new CountDownLatch(1);
            fixture.service.execute(OWNER, new String[] {"status", fixture.group.toString()}, message -> {
                replying.countDown();
                try { assertTrue(releaseReply.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
            });
            assertTrue(replying.await(5, TimeUnit.SECONDS));
            var stopped = closer.submit(fixture.service::close);
            try {
                assertThrows(java.util.concurrent.TimeoutException.class, () -> stopped.get(200, TimeUnit.MILLISECONDS));
            } finally { releaseReply.countDown(); }
            assertTrue(stopped.get(5, TimeUnit.SECONDS));
        }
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
        final SharedEcologyService service;
        final UUID group;
        Fixture() throws IOException {
            SharedEcologyCommands setup = new SharedEcologyCommands(directory);
            setup.execute(OWNER, new String[] {"create"});
            group = setup.groupsFor(OWNER).getFirst().id();
            setup.execute(OWNER, new String[] {"add", group.toString(), MEMBER.toString()});
            service = new SharedEcologyService(new EcologyGroupStore(directory, operations), work -> {
                if (rejectCallbacks.get()) { rejected.add(work); throw new RejectedExecutionException("fixture closing"); }
                if (holdCallbacks.get()) held.add(work); else global.execute(work);
            }, () -> {
                onlineThread.set(Thread.currentThread());
                return List.of(new SharedEcologyService.OnlineMember(OWNER, "Owner"));
            }, warnings::add, new PlayerRequestGate(clock::get));
        }
        CompletableFuture<String> execute(String... arguments) {
            CompletableFuture<String> reply = new CompletableFuture<>();
            service.execute(OWNER, arguments, message -> { replyThread.set(Thread.currentThread()); reply.complete(message); });
            return reply;
        }
        byte[] bytes() throws IOException { return Files.readAllBytes(directory.resolve("ecology-groups").resolve(group + ".eco")); }
        EcologyGroupRecord saved() throws IOException { return new EcologyGroupStore(directory).load(group).orElseThrow(); }
        @Override public void close() {
            operations.release.countDown(); service.close(); global.shutdown();
            try { assertTrue(global.awaitTermination(5, TimeUnit.SECONDS)); }
            catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
        }
    }

    private static final class Gate extends EcologyGroupStore.FileOperations {
        final AtomicBoolean hold = new AtomicBoolean();
        final AtomicBoolean fail = new AtomicBoolean();
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        final AtomicReference<Thread> commitThread = new AtomicReference<>();
        @Override void forceDirectory(Path path) throws IOException {
            if (fail.compareAndSet(true, false)) throw new NullPointerException("injected storage defect");
            if (hold.compareAndSet(true, false)) {
                commitThread.set(Thread.currentThread()); entered.countDown();
                try { if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("Diagnostic gate timed out"); }
                catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IOException(failure); }
            }
            super.forceDirectory(path);
        }
    }
}
