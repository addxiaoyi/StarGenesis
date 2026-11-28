package dev.stargenesis.paper;

import dev.stargenesis.integrations.ExtensionGrant;
import dev.stargenesis.integrations.SettlementCheckpoint;
import dev.stargenesis.integrations.SettlementGateway;
import dev.stargenesis.integrations.SettlementObserver;
import dev.stargenesis.integrations.SettlementPlan;
import dev.stargenesis.integrations.SettlementSagaStore;
import dev.stargenesis.integrations.SettlementTransfer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import static dev.stargenesis.integrations.SettlementCheckpoint.State.*;
import static dev.stargenesis.integrations.SettlementGateway.Observation.*;
import static org.junit.jupiter.api.Assertions.*;

class SettlementCommandExecutorTest {
    private static final UUID SAGA = new UUID(0, 91);
    private static final SettlementPlan PLAN = new SettlementPlan(SAGA, new UUID(0, 92), "provider",
            List.of(new SettlementTransfer("buyer", "seller", "ore", 12)));
    private static final ExtensionGrant GRANT = new ExtensionGrant("extension.recovery", "Recovery", "1.0.0",
            "a".repeat(64), Set.of("settlement.observe"));
    private static final String PERMISSION = SettlementRecoveryCommands.PERMISSION;

    @Test void blockedStorageDoesNotBlockCallerOrGlobalTasksAndRejectsBacklog() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var storageThread = new AtomicReference<Thread>();
        try (Harness h = new Harness()) {
            assertTrue(h.submit(work -> {
                storageThread.set(Thread.currentThread());
                entered.countDown();
                await(release);
                return List.of("finished");
            }));
            h.next().run();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertNotSame(Thread.currentThread(), storageThread.get());
            assertFalse(h.submit(work -> { fail("Queued backlog must not run"); return List.of(); }));
            var heartbeat = new AtomicBoolean();
            h.global.add(() -> heartbeat.set(true));
            h.next().run();
            assertTrue(heartbeat.get());
            release.countDown();
            assertEquals(List.of("finished"), h.finish());
        } finally { release.countDown(); }
        // Executor termination precedes the worker Thread's final exit bookkeeping.
        storageThread.get().join(5000);
        assertFalse(storageThread.get().isAlive(), "Owned storage worker must exit");
    }

    @Test void permissionRevokedBeforeExecutionDoesNotReadStorage() throws Exception {
        try (Harness h = new Harness()) {
            assertTrue(h.submit(work -> { fail("Unauthorized disk work"); return List.of(); }));
            h.authorized.set(false);
            assertDenied(h.finish());
        }
    }

    @Test void permissionRevokedAfterReadSuppressesResult() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (Harness h = new Harness()) {
            assertTrue(h.submit(work -> { entered.countDown(); await(release); return List.of("private checkpoint"); }));
            h.next().run();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            h.authorized.set(false);
            release.countDown();
            assertDenied(h.finish());
        } finally { release.countDown(); }
    }

    @Test void providerAndAuthorizationRunOnGlobalWhileCommitRunsOnWorker(@TempDir Path directory) throws Exception {
        Thread global = Thread.currentThread();
        var threads = new ArrayList<Thread>();
        var commits = new ArrayList<Thread>();
        var storage = new SettlementStorage(directory, new SettlementStorage.FileOperations() {
            @Override void move(Path source, Path target, boolean replace) throws IOException {
                commits.add(Thread.currentThread());
                super.move(source, target, replace);
            }
        });
        var store = seed(new SettlementSagaFileStore(storage));
        commits.clear();
        var audit = new SettlementRecoveryAuditStore(storage);
        try (Harness h = new Harness(id -> {
            threads.add(Thread.currentThread());
            return provider(() -> { threads.add(Thread.currentThread()); return "provider"; },
                    () -> { threads.add(Thread.currentThread()); return APPLIED; });
        })) {
            assertTrue(h.executor.submit(PERMISSION, () -> {
                threads.add(Thread.currentThread()); return h.authorized.get();
            }, work -> reconcile(store, audit, work, () -> {}), h.reply::complete));
            assertTrue(String.join("\n", h.finish()).contains("Settlement reconciled"));
            assertEquals(3, store.find(SAGA).orElseThrow().revision());
            assertEquals(1, audit.readPage(SAGA, 1).total());
            assertEquals(2, commits.size());
            assertTrue(commits.stream().allMatch(thread -> thread != global));
            assertTrue(threads.size() >= 10);
            assertTrue(threads.stream().allMatch(thread -> thread == global));
        }
    }

    @Test void permissionRevokedDuringObservationCannotWrite(@TempDir Path directory) throws Exception {
        try (Harness h = new Harness()) {
            h.provider = provider(() -> "provider", () -> { h.authorized.set(false); return APPLIED; });
            verifyNoCommit(h, directory, () -> {}, true);
        }
    }

    @Test void permissionRevokedAtCommitAdmissionCannotWrite(@TempDir Path directory) throws Exception {
        try (Harness h = new Harness()) {
            verifyNoCommit(h, directory, () -> h.authorized.set(false), true);
        }
    }

    @Test void providerIdentityChangedAtCommitAdmissionCannotWrite(@TempDir Path directory) throws Exception {
        var calls = new AtomicInteger();
        try (Harness h = new Harness()) {
            h.provider = provider(() -> calls.incrementAndGet() == 4 ? "changed" : "provider", () -> APPLIED);
            verifyNoCommit(h, directory, () -> {}, false);
            assertEquals(4, calls.get());
        }
    }

    @Test void providerWithdrawnAtCommitAdmissionCannotWrite(@TempDir Path directory) throws Exception {
        var calls = new AtomicInteger();
        try (Harness h = new Harness()) {
            h.provider = provider(() -> {
                if (calls.incrementAndGet() == 4) throw new IllegalStateException("withdrawn");
                return "provider";
            }, () -> APPLIED);
            verifyNoCommit(h, directory, () -> {}, false);
            assertEquals(4, calls.get());
        }
    }

    @Test void providerFailureRemainsUnknownWithoutNewDecision(@TempDir Path directory) throws Exception {
        try (Harness h = new Harness()) {
            h.provider = provider(() -> "provider", () -> { throw new IOException("unavailable receipt"); });
            verifyNoCommit(h, directory, () -> {}, false);
            assertTrue(String.join("\n", h.reply.join()).contains("UNKNOWN"));
        }
    }

    @Test void timedOutQueuedProviderLookupNeverRunsLater() throws Exception {
        var lookups = new AtomicInteger();
        try (Harness h = new Harness(id -> { lookups.incrementAndGet(); return null; }, Duration.ofMillis(150))) {
            assertTrue(h.submit(work -> { work.provider(GRANT.id()); return List.of("unexpected"); }));
            h.next().run();
            Runnable lookup = h.next();
            until(() -> ((Future<?>) lookup).isCancelled());
            lookup.run();
            assertEquals(List.of(SettlementCommandExecutor.UNAVAILABLE), h.finish());
            assertEquals(0, lookups.get());
        }
    }

    @Test void timedOutRunningProviderCannotCommitAfterReturning(@TempDir Path directory) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        var store = seed(new SettlementSagaFileStore(directory));
        var audit = new SettlementRecoveryAuditStore(directory);
        Thread callback = null;
        try (Harness h = new Harness(id -> provider(() -> "provider", () -> {
            entered.countDown();
            try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
            catch (InterruptedException error) { interrupted.set(true); throw error; }
            return APPLIED;
        }), Duration.ofMillis(200))) {
            assertTrue(h.submit(work -> reconcile(store, audit, work, () -> {})));
            // Authorization, provider selection, constructor identity, pre-query identity.
            for (int i = 0; i < 4; i++) h.next().run();
            Runnable observation = h.next();
            callback = new Thread(observation, "fixture-running-global-observer");
            callback.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            until(() -> ((Future<?>) observation).isCancelled());
            release.countDown();
            callback.join(5000);
            assertFalse(callback.isAlive());
            h.finish();
            assertFalse(interrupted.get(), "Cancellation does not stop an already running provider");
            assertEquals(review(), store.find(SAGA).orElseThrow());
            assertEquals(0, audit.readPage(SAGA, 1).total());
        } finally { release.countDown(); if (callback != null) callback.join(5000); }
    }

    @Test void shutdownCancelsQueuedProviderCallbacks() throws Exception {
        var calls = new AtomicInteger();
        try (Harness h = new Harness(id -> { calls.incrementAndGet(); return null; })) {
            assertTrue(h.submit(work -> { work.provider(GRANT.id()); return List.of("secret"); }));
            h.next().run();
            Runnable lookup = h.next();
            h.executor.close();
            lookup.run();
            h.global.forEach(Runnable::run);
            assertEquals(0, calls.get());
            assertFalse(h.reply.isDone());
            assertFalse(h.submit(work -> List.of()));
        }
    }

    @Test void shutdownReportsAlreadyRunningProviderInsteadOfClaimingCancellation() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Thread callback = null;
        try (Harness h = new Harness(id -> {
            entered.countDown();
            await(release);
            return null;
        })) {
            try {
                assertTrue(h.submit(work -> { work.provider(GRANT.id()); return List.of(); }));
                h.next().run();
                callback = new Thread(h.next(), "fixture-running-provider-lookup");
                callback.start();
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertTrue(assertThrows(IllegalStateException.class, h.executor::close)
                        .getMessage().contains("callback has not returned"));
                assertFalse(h.reply.isDone());
            } finally {
                release.countDown();
                if (callback != null) callback.join(5000);
            }
            assertFalse(callback.isAlive());
        }
    }

    @Test void shutdownInterruptsUnadmittedDiskWorkAndDoesNotDeliverLateResult() throws Exception {
        var entered = new CountDownLatch(1);
        var worker = new AtomicReference<Thread>();
        var interrupted = new AtomicBoolean();
        try (Harness h = new Harness()) {
            assertTrue(h.submit(work -> {
                worker.set(Thread.currentThread());
                entered.countDown();
                try { new CountDownLatch(1).await(); }
                catch (InterruptedException expected) { interrupted.set(true); Thread.currentThread().interrupt(); }
                return List.of("private checkpoint");
            }));
            h.next().run();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            h.executor.close();
            h.global.forEach(Runnable::run);
            assertTrue(interrupted.get());
            worker.get().join(5000);
            assertFalse(worker.get().isAlive());
            assertFalse(h.reply.isDone());
        }
    }

    @Test void shutdownBeforeCommitAdmissionCancelsDecisionAndCursor(@TempDir Path directory) throws Exception {
        var store = seed(new SettlementSagaFileStore(directory));
        var audit = new SettlementRecoveryAuditStore(directory);
        var admissionReached = new CountDownLatch(1);
        try (Harness h = new Harness()) {
            assertTrue(h.submit(work -> reconcile(store, audit, work, admissionReached::countDown)));
            // The last identity check completes, then the worker requests commit admission.
            for (int i = 0; i < 6; i++) h.next().run();
            assertTrue(admissionReached.await(5, TimeUnit.SECONDS));
            Runnable admission = h.next();
            h.executor.close();
            admission.run();
            assertEquals(review(), store.find(SAGA).orElseThrow());
            assertEquals(0, audit.readPage(SAGA, 1).total());
            assertFalse(h.reply.isDone());
        }
    }

    @Test void shutdownLetsAdmittedDecisionAndCursorFinishWithoutInterrupt(@TempDir Path directory) throws Exception {
        var commitStarted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var store = seed(new SettlementSagaFileStore(directory));
        var audit = new SettlementRecoveryAuditStore(directory);
        var interrupted = new AtomicBoolean();
        var closeFailure = new AtomicReference<Throwable>();
        Thread closer = null;
        try (Harness h = new Harness()) {
            assertTrue(h.submit(work -> {
                var messages = new ArrayList<String>();
                new SettlementRecoveryCommands(store, audit, id -> null).executeAuthorized("CONSOLE", command(),
                        work::provider, (provider, id, action) -> work.commit(provider, id, () -> {
                            commitStarted.countDown();
                            try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                            catch (InterruptedException error) { interrupted.set(true); throw new IOException(error); }
                            action.run();
                        }), messages::add);
                return messages;
            }));
            for (int i = 0; i < 7; i++) h.next().run();
            assertTrue(commitStarted.await(5, TimeUnit.SECONDS));
            closer = new Thread(() -> {
                try { h.executor.close(); }
                catch (Throwable failure) { closeFailure.set(failure); }
            });
            closer.start();
            Thread closing = closer;
            until(() -> closing.getState() == Thread.State.TIMED_WAITING);
            release.countDown();
            closer.join(5000);
            assertFalse(closer.isAlive());
            assertNull(closeFailure.get());
            assertFalse(interrupted.get());
            assertEquals(3, store.find(SAGA).orElseThrow().revision());
            var decision = audit.readPage(SAGA, 1).decisions().getFirst();
            assertEquals(review(), decision.before());
            assertEquals(store.find(SAGA).orElseThrow(), decision.after());
            assertFalse(h.reply.isDone());
        } finally { release.countDown(); if (closer != null) closer.join(5000); }
    }

    @Test void uninterruptibleStorageShutdownReportsTimeoutAndCanLaterBeJoined() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (Harness h = new Harness()) {
            assertTrue(h.submit(work -> {
                entered.countDown();
                boolean done = false;
                while (!done) {
                    try { release.await(); done = true; }
                    catch (InterruptedException ignored) { /* Deliberately emulate uninterruptible host I/O. */ }
                }
                return List.of("late result");
            }));
            h.next().run();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            try {
                assertTrue(assertThrows(IllegalStateException.class, h.executor::close).getMessage().contains("did not stop"));
            } finally { release.countDown(); }
            h.executor.close();
            assertFalse(h.reply.isDone());
        } finally { release.countDown(); }
    }

    @Test void schedulerRejectionReleasesAdmissionForNextRequest() throws Exception {
        var reject = new AtomicBoolean(true);
        var rejected = new CountDownLatch(2);
        BlockingQueue<Runnable> global = new LinkedBlockingQueue<>();
        var reply = new CompletableFuture<List<String>>();
        try (var executor = new SettlementCommandExecutor(task -> {
            if (reject.get()) { rejected.countDown(); throw new IllegalStateException("scheduler stopped"); }
            global.add(task);
        }, id -> null)) {
            assertTrue(executor.submit(PERMISSION, () -> true, work -> List.of(), ignored -> {}));
            assertTrue(rejected.await(5, TimeUnit.SECONDS));
            reject.set(false);
            until(() -> executor.submit(PERMISSION, () -> true, work -> List.of("recovered"), reply::complete));
            while (!reply.isDone()) {
                Runnable task = global.poll(5, TimeUnit.SECONDS);
                assertNotNull(task);
                task.run();
            }
            assertEquals(List.of("recovered"), reply.join());
        }
    }

    @Test void operationFailureReleasesAdmissionAndDoesNotExposeException() throws Exception {
        try (Harness h = new Harness()) {
            assertTrue(h.submit(work -> { throw new IllegalStateException("sensitive provider exception"); }));
            assertEquals(List.of(SettlementCommandExecutor.UNAVAILABLE), h.finish());
            var nextReply = new CompletableFuture<List<String>>();
            until(() -> h.executor.submit(PERMISSION, h.authorized::get, work -> List.of("next"), nextReply::complete));
            while (!nextReply.isDone()) h.next().run();
            assertEquals(List.of("next"), nextReply.join());
        }
    }

    @Test void replyFailureReleasesAdmissionForNextCommand() throws Exception {
        try (Harness h = new Harness()) {
            var attempts = new AtomicInteger();
            assertTrue(h.executor.submit(PERMISSION, h.authorized::get, work -> List.of("result"), messages -> {
                attempts.incrementAndGet();
                throw new IllegalStateException("sender disappeared");
            }));
            while (attempts.get() < 2) h.next().run();
            until(() -> h.submit(work -> List.of("next")));
            assertEquals(List.of("next"), h.finish());
        }
    }

    @Test void failedCursorWriteRetainsAuditAndWorkerCanHandleInspection(@TempDir Path directory) throws Exception {
        var real = seed(new SettlementSagaFileStore(directory));
        var audit = new SettlementRecoveryAuditStore(directory);
        SettlementSagaStore failing = new SettlementSagaStore() {
            @Override public java.util.Optional<SettlementCheckpoint> find(UUID id) throws IOException { return real.find(id); }
            @Override public List<SettlementCheckpoint> loadAll() throws IOException { return real.loadAll(); }
            @Override public void save(SettlementCheckpoint checkpoint) throws IOException { throw new IOException("cursor failure"); }
        };
        try (Harness h = new Harness()) {
            assertTrue(h.submit(work -> reconcile(failing, audit, work, () -> {})));
            assertTrue(String.join("\n", h.finish()).contains("Decision="));
            assertEquals(review(), real.find(SAGA).orElseThrow());
            assertEquals(1, audit.readPage(SAGA, 1).total());
            var next = new CompletableFuture<List<String>>();
            until(() -> h.executor.submit(PERMISSION, h.authorized::get, work -> {
                var messages = new ArrayList<String>();
                new SettlementJournalCommands(real, audit).execute(messages::add,
                        new String[]{"settlement", "reviews", SAGA.toString()});
                return messages;
            }, next::complete));
            while (!next.isDone()) h.next().run();
            assertTrue(String.join("\n", next.join()).contains("records=1"));
        }
    }

    private static List<String> reconcile(SettlementSagaStore store, SettlementRecoveryAuditStore audit,
                                          SettlementCommandExecutor.Request work, Runnable beforeAdmission) {
        var messages = new ArrayList<String>();
        new SettlementRecoveryCommands(store, audit, id -> null).executeAuthorized("CONSOLE", command(), work::provider,
                (provider, id, action) -> { beforeAdmission.run(); work.commit(provider, id, action); }, messages::add);
        return messages;
    }

    private static void verifyNoCommit(Harness h, Path directory, Runnable beforeAdmission, boolean denied) throws Exception {
        var store = seed(new SettlementSagaFileStore(directory));
        var audit = new SettlementRecoveryAuditStore(directory);
        assertTrue(h.submit(work -> reconcile(store, audit, work, beforeAdmission)));
        var reply = h.finish();
        if (denied) assertDenied(reply);
        assertEquals(review(), store.find(SAGA).orElseThrow());
        assertEquals(0, audit.readPage(SAGA, 1).total());
    }

    private static void assertDenied(List<String> messages) {
        assertEquals(List.of("StarGenesis: permission denied (" + PERMISSION + ")"), messages);
    }
    private static SettlementCheckpoint review() { return new SettlementCheckpoint(PLAN, APPLY_REVIEW, 0, 2, "pending"); }
    private static SettlementSagaFileStore seed(SettlementSagaFileStore store) throws IOException {
        store.save(new SettlementCheckpoint(PLAN, PREPARED, 0, 0, ""));
        store.save(new SettlementCheckpoint(PLAN, APPLYING, 0, 1, ""));
        store.save(review());
        return store;
    }
    private static String[] command() { return new String[]{"settlement", "reconcile", SAGA.toString(), "2", GRANT.id()}; }
    @FunctionalInterface private interface Query { SettlementGateway.Observation get() throws Exception; }
    private static SettlementRecoveryCommands.Provider provider(java.util.function.Supplier<String> id, Query query) {
        return new SettlementRecoveryCommands.Provider(GRANT, new SettlementObserver() {
            @Override public String providerId() { return id.get(); }
            @Override public SettlementGateway.Observation observe(String key, SettlementTransfer transfer,
                                                                  SettlementGateway.Operation operation) throws Exception {
                assertEquals(PLAN.applyKey(0), key);
                assertEquals(PLAN.transfers().getFirst(), transfer);
                assertEquals(SettlementGateway.Operation.APPLY, operation);
                return query.get();
            }
        });
    }
    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IllegalStateException(failure); }
    }
    private static void until(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("Timed out waiting for request boundary");
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }

    private static final class Harness implements AutoCloseable {
        final BlockingQueue<Runnable> global = new LinkedBlockingQueue<>();
        final AtomicBoolean authorized = new AtomicBoolean(true);
        final CompletableFuture<List<String>> reply = new CompletableFuture<>();
        final SettlementCommandExecutor executor;
        SettlementRecoveryCommands.Provider provider = provider(() -> "provider", () -> APPLIED);
        Harness() { executor = new SettlementCommandExecutor(global::add, id -> provider); }
        Harness(Function<String, SettlementRecoveryCommands.Provider> resolver) { this(resolver, Duration.ofSeconds(5)); }
        Harness(Function<String, SettlementRecoveryCommands.Provider> resolver, Duration timeout) {
            executor = new SettlementCommandExecutor(global::add, resolver, timeout);
        }
        boolean submit(Function<SettlementCommandExecutor.Request, List<String>> operation) {
            return executor.submit(PERMISSION, authorized::get, operation, reply::complete);
        }
        Runnable next() throws InterruptedException {
            Runnable task = global.poll(5, TimeUnit.SECONDS);
            assertNotNull(task, "Expected global dispatch");
            return task;
        }
        List<String> finish() throws Exception {
            while (!reply.isDone()) next().run();
            return reply.get(5, TimeUnit.SECONDS);
        }
        @Override public void close() { executor.close(); }
    }
}
