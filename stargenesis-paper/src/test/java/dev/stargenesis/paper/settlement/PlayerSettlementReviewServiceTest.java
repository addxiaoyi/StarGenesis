package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.*;
import dev.stargenesis.paper.runtime.PersistentWorker;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static dev.stargenesis.paper.settlement.SettlementDiagnosticFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class PlayerSettlementReviewServiceTest {
    private static final SettlementReviewRequest REQUEST = new SettlementReviewRequest(new UUID(0, 9981), ID, REVIEWER, 1, "case-async");
    @TempDir Path directory;

    @Test void realReconciliationSeparatesRegionPermissionFromWorkerIoAndRetriesOffline() throws Exception {
        try (var f = new Fixture(directory)) {
            var submitted = f.submit();
            var review = success(submitted);
            assertEquals(SettlementSaga.State.FAILED, review.after().state());
            assertEquals(List.of(review), new FileSettlementSagaRepository(directory).reviews(ID));
            assertEquals(3, f.queries.get());
            assertTrue(f.permissions.get() > 0);
            assertEquals(f.permissions.get(), f.scheduled.size());
            assertEquals(1, f.commits.get());
            assertFalse(submitted.cancel());
            byte[] committed = f.bytes();
            f.providerEnabled = false;
            assertEquals(review, success(f.submit()));
            assertEquals(3, f.queries.get());
            assertEquals(1, f.commits.get());
            assertArrayEquals(committed, f.bytes());
        }
    }

    @Test void queueCapacityRejectsAndCancellingQueuedWorkNeverOpensItsSaga() throws Exception {
        try (var f = new Fixture(directory, Duration.ofSeconds(2), 1)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            f.onQuery = () -> { entered.countDown(); awaitIgnoringInterrupt(release); };
            var running = f.submit();
            try {
                await(entered);
                int loads = f.loads.get();
                var queued = f.submit();
                assertThrows(RejectedExecutionException.class, f::submit);
                assertTrue(queued.cancel());
                assertFalse(queued.cancel());
                assertInstanceOf(CancellationException.class, failure(queued));
                assertEquals(loads, f.loads.get());
                assertEquals(1, f.queries.get());
            } finally { release.countDown(); }
            success(running);
            assertEquals(1, f.loads.get());
            assertEquals(1, f.commits.get());
        }
    }

    @Test void shutdownWakesPermissionWaitsAndSettlesQueuedRequestsBeforeAwaitingWorker() throws Exception {
        try (var f = new Fixture(directory, Duration.ofSeconds(5), 2)) {
            f.manual = true;
            byte[] original = f.bytes();
            var running = f.submit();
            var check = f.nextCheck();
            var queued = f.submit();
            var stopped = f.service.shutdown(Duration.ofSeconds(2), Duration.ZERO);
            assertTrue(stopped.complete(), stopped.toString());
            assertFalse(stopped.forced(), "Permission waits must wake before the five-second deadline");
            assertInstanceOf(SecurityException.class, failure(running));
            assertInstanceOf(CancellationException.class, failure(queued));
            assertThrows(RejectedExecutionException.class, f::submit);
            f.onRegion(check::run);
            assertTrue(check.cancels.get() > 0);
            f.unchanged(original, 0);
            assertEquals(0, f.permissions.get());
        }
    }

    @Test void shutdownKeepsDirectoryLeaseAndRunningResultUntilUncooperativeProviderExits() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] original = f.bytes();
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            f.onQuery = () -> { entered.countDown(); awaitIgnoringInterrupt(release); };
            var running = f.submit();
            try {
                await(entered);
                var queued = f.submit();
                var stopped = f.service.shutdown(Duration.ZERO, Duration.ofMillis(20));
                assertFalse(stopped.complete());
                assertFalse(stopped.directoryReleased());
                assertFalse(running.result().toCompletableFuture().isDone());
                assertInstanceOf(CancellationException.class, failure(queued));
                assertThrows(IOException.class, () -> PlayerSettlementReviewService.open(f.plugin, directory, f.port, 1, Duration.ofSeconds(1)));
            } finally { release.countDown(); }
            assertInstanceOf(SecurityException.class, failure(running));
            f.unchanged(original, 1);
            assertTrue(f.service.shutdown(Duration.ofSeconds(2), Duration.ZERO).complete());
            try (var replacement = PlayerSettlementReviewService.open(f.plugin, directory, f.port, 1, Duration.ofSeconds(2))) {
                f.onQuery = () -> { };
                success(f.onRegion(() -> replacement.submit(f.player, REQUEST, 201)));
            }
        }
    }

    @Test void cancellationInsideCommitReturnsActualCommittedResult() throws Exception {
        try (var f = new Fixture(directory)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            f.onCommit = () -> { entered.countDown(); awaitIgnoringInterrupt(release); };
            var submitted = f.submit();
            try {
                await(entered);
                assertTrue(submitted.cancel());
                assertFalse(submitted.result().toCompletableFuture().isDone());
                assertTrue(f.store.reviews(ID).isEmpty());
            } finally { release.countDown(); }
            var committed = success(submitted);
            assertEquals(List.of(committed), new FileSettlementSagaRepository(directory).reviews(ID));
            assertEquals(committed.after(), f.store.load(ID).orElseThrow());
        }
    }

    @Test void cancelledPermissionWaitCannotBeRevivedByLateCallback() throws Exception {
        try (var f = new Fixture(directory)) {
            f.manual = true;
            byte[] original = f.bytes();
            var submitted = f.submit();
            var check = f.nextCheck();
            assertTrue(submitted.cancel());
            assertInstanceOf(SecurityException.class, failure(submitted));
            f.onRegion(check::run);
            f.onRegion(check::run);
            assertEquals(0, f.permissions.get());
            f.unchanged(original, 0);
        }
    }

    @Test void timeoutCancelsCallbackAndLeavesWorkerAvailableForFreshRequest() throws Exception {
        try (var f = new Fixture(directory, Duration.ofMillis(250), 2)) {
            f.manual = true;
            byte[] original = f.bytes();
            var submitted = f.submit();
            var check = f.nextCheck();
            assertTrue(hasCause(failure(submitted), TimeoutException.class));
            f.onRegion(check::run);
            assertTrue(check.cancels.get() > 0);
            assertEquals(0, f.permissions.get());
            f.unchanged(original, 0);
            f.manual = false;
            success(f.submit());
        }
    }

    @Test void callbackAlreadyRunningAtDeadlineCannotPublishLateAuthorization() throws Exception {
        try (var f = new Fixture(directory, Duration.ofMillis(250), 2)) {
            byte[] original = f.bytes();
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            f.onPermission = () -> { entered.countDown(); awaitIgnoringInterrupt(release); };
            var submitted = f.submit();
            try {
                await(entered);
                assertTrue(hasCause(failure(submitted), TimeoutException.class));
                f.unchanged(original, 0);
            } finally { release.countDown(); }
            f.onRegion(() -> { });
            f.unchanged(original, 0);
        }
    }

    @Test void retiredSchedulerNullAndRetirementCallbackBothFailClosed() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] original = f.bytes();
            for (String mode : List.of("null", "retired")) {
                f.scheduleMode = mode;
                assertInstanceOf(SecurityException.class, failure(f.submit()));
                f.unchanged(original, 0);
            }
        }
    }

    @Test void retirementAfterCallbackButBeforeScheduleReturnsInvalidatesTheGrant() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] original = f.bytes();
            f.scheduleMode = "callback-then-retired";
            assertInstanceOf(SecurityException.class, failure(f.submit()));
            f.unchanged(original, 0);
        }
    }

    @Test void schedulerExceptionsAndLinkageErrorsDoNotStrandTheWorker() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] original = f.bytes();
            for (String mode : List.of("exception", "linkage")) {
                f.scheduleMode = mode;
                assertNotNull(failure(f.submit()));
                f.unchanged(original, 0);
            }
            f.scheduleMode = "normal";
            success(f.submit());
        }
    }

    @Test void schedulerCallbackOnWrongThreadNeverReadsPlayerPermissions() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] original = f.bytes();
            f.scheduleMode = "wrong-thread";
            assertInstanceOf(SecurityException.class, failure(f.submit()));
            assertEquals(0, f.permissions.get());
            f.unchanged(original, 0);
        }
    }

    @Test void disconnectReplacementAndPluginDisableBeforeCallbackDenyTheCapturedSession() throws Exception {
        try (var f = new Fixture(directory)) {
            f.manual = true;
            byte[] original = f.bytes();
            for (String mode : List.of("offline", "replacement", "disabled", "permission")) {
                var submitted = f.submit();
                var check = f.nextCheck();
                Player captured = f.player;
                f.onRegion(() -> {
                    switch (mode) {
                        case "offline" -> f.online = false;
                        case "replacement" -> f.player = f.newPlayer();
                        case "disabled" -> f.enabled = false;
                        default -> f.allowed = false;
                    }
                    check.run();
                });
                assertInstanceOf(SecurityException.class, failure(submitted));
                f.unchanged(original, 0);
                f.onRegion(() -> { f.player = captured; f.online = f.enabled = f.allowed = true; });
            }
        }
    }

    @Test void regionRevocationDuringProviderQueryPreventsFollowingQueriesAndCommit() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] original = f.bytes();
            f.onQuery = () -> f.onRegion(() -> f.allowed = false);
            assertInstanceOf(SecurityException.class, failure(f.submit()));
            f.unchanged(original, 1);
            f.onRegion(() -> f.allowed = true);
            f.onQuery = () -> { };
            success(f.submit());
            assertEquals(4, f.queries.get());
        }
    }

    @Test void duplicateCallbacksCannotAuthorizeOrCommitTwice() throws Exception {
        try (var f = new Fixture(directory)) {
            f.duplicate = true;
            success(f.submit());
            f.onRegion(() -> { });
            assertEquals(f.scheduled.size(), f.permissions.get());
            assertEquals(3, f.queries.get());
            assertEquals(1, f.store.reviews(ID).size());
            assertEquals(1, f.commits.get());
        }
    }

    @Test void workerInterruptionFailsPermissionWaitAndPreservesInterruptFlag() throws Exception {
        try (var f = new Fixture(directory)) {
            f.manual = true;
            byte[] original = f.bytes();
            var submitted = f.submit();
            var check = f.nextCheck();
            var interrupted = submitted.result().handle((value, failure) -> Thread.currentThread().isInterrupted());
            f.background.get().interrupt();
            assertTrue(hasCause(failure(submitted), InterruptedException.class));
            assertTrue(interrupted.toCompletableFuture().get(5, TimeUnit.SECONDS));
            f.onRegion(check::run);
            f.unchanged(original, 0);
        }
    }

    @Test void cancellationWhileWaitingForSagaLockRejectsBeforeReadingTheRecord() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] original = f.bytes();
            var submitted = f.store.withExclusiveSaga(ID, () -> {
                var waiting = f.submit();
                await(f.lockAttempt);
                assertEquals(0, f.loads.get());
                assertTrue(waiting.cancel());
                assertFalse(waiting.result().toCompletableFuture().isDone());
                return waiting;
            });
            assertInstanceOf(SecurityException.class, failure(submitted));
            assertEquals(0, f.loads.get());
            assertEquals(0, f.descriptors.get());
            f.unchanged(original, 0);
        }
    }

    @Test void startDeadlineIncludesSagaLockWaitAndExpiresBeforeAnyRecordRead() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] original = f.bytes(); var clock = new AtomicLong();
            var submitted = f.store.withExclusiveSaga(ID, () -> {
                var waiting = f.onRegion(() -> f.service.submit(f.player, REQUEST, 200, clock::get));
                await(f.lockAttempt);
                assertEquals(0, f.loads.get());
                clock.set(Duration.ofSeconds(30).toNanos());
                return waiting;
            });
            assertInstanceOf(CancellationException.class, failure(submitted));
            assertEquals(0, f.loads.get()); assertEquals(0, f.descriptors.get());
            f.unchanged(original, 0);
            success(f.submit());
        }
    }

    @Test void startDeadlineUsesElapsedTimeAcrossNanoTimeWrap() throws Exception {
        try (var f = new Fixture(directory)) {
            f.manual = true; byte[] original = f.bytes();
            var running = f.submit(); f.nextCheck();
            var clock = new AtomicLong(Long.MAX_VALUE - Duration.ofSeconds(10).toNanos());
            var queued = f.onRegion(() -> f.service.submit(f.player, REQUEST, 200, clock::get));
            clock.addAndGet(Duration.ofSeconds(30).toNanos());
            assertTrue(running.cancel());
            assertInstanceOf(SecurityException.class, failure(running));
            assertInstanceOf(CancellationException.class, failure(queued));
            assertEquals(1, f.loads.get()); assertEquals(1, f.scheduled.size());
            f.unchanged(original, 0);
        }
    }

    @Test void cancelledResultDoesNotReportDrainedUntilTheQueuedRunnableIsConsumed() throws Exception {
        try (var f = new Fixture(directory)) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onQuery = () -> { entered.countDown(); awaitIgnoringInterrupt(release); };
            var running = f.submit(); PlayerSettlementReviewService.Submission queued;
            try {
                await(entered); queued = f.submit();
                assertTrue(queued.cancel());
                assertInstanceOf(CancellationException.class, failure(queued));
                assertFalse(queued.isDrained()); assertFalse(running.isDrained());
            } finally { release.countDown(); }
            success(running);
            success(f.submit());
            assertTrue(queued.isDrained()); assertTrue(running.isDrained());
            assertEquals(1, f.commits.get()); assertEquals(3, f.queries.get());
        }
    }

    @Test void discardedCancelledRunnableIsDrainedOnlyAfterWorkerActuallyStops() throws Exception {
        try (var f = new Fixture(directory)) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onQuery = () -> { entered.countDown(); awaitIgnoringInterrupt(release); };
            var running = f.submit(); PlayerSettlementReviewService.Submission queued;
            try {
                await(entered); queued = f.submit();
                var stopped = f.service.shutdown(Duration.ZERO, Duration.ofMillis(20));
                assertFalse(stopped.complete()); assertEquals(1, stopped.cancelledTasks());
                assertInstanceOf(CancellationException.class, failure(queued));
                assertFalse(queued.isDrained()); assertFalse(running.isDrained());
            } finally { release.countDown(); }
            assertInstanceOf(SecurityException.class, failure(running));
            assertTrue(f.service.shutdown(Duration.ofSeconds(2), Duration.ZERO).complete());
            assertTrue(queued.isDrained()); assertTrue(running.isDrained());
            assertEquals(0, f.commits.get()); assertEquals(1, f.queries.get());
        }
    }

    @Test void inlineCompletionDoesNotReleaseDrainedStateBeforeItReturns() throws Exception {
        try (var f = new Fixture(directory)) {
            f.manual = true;
            var submitted = f.submit(); var check = f.nextCheck();
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            var callback = submitted.result().thenRun(() -> { entered.countDown(); awaitIgnoringInterrupt(release); });
            try {
                f.manual = false; f.onRegion(check::run); await(entered);
                assertFalse(submitted.isDrained());
                assertFalse(submitted.cancel());
            } finally { release.countDown(); }
            callback.toCompletableFuture().get(5, TimeUnit.SECONDS);
            success(f.submit());
            assertTrue(submitted.isDrained()); assertEquals(1, f.commits.get());
        }
    }

    @Test void submissionsValidateRegionIdentityAndTickBeforeAnyBackgroundIo() throws Exception {
        try (var f = new Fixture(directory)) {
            assertThrows(SecurityException.class, () -> f.service.submit(f.player, REQUEST, 200));
            var forged = new SettlementReviewRequest(REQUEST.reviewId(), ID, BUYER, 1, REQUEST.caseReference());
            assertThrows(SecurityException.class, () -> f.onRegion(() -> f.service.submit(f.player, forged, 200)));
            assertThrows(IllegalArgumentException.class, () -> f.onRegion(() -> f.service.submit(f.player, REQUEST, -1)));
            f.onRegion(() -> f.enabled = false);
            assertThrows(SecurityException.class, f::submit);
            assertEquals(0, f.loads.get());
            assertEquals(0, f.scheduled.size());
        }
    }

    @Test void deniedOfflineOrReplacedSessionCannotEnterTheWorkerQueue() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] original = f.bytes();
            f.onRegion(() -> f.allowed = false);
            assertThrows(SecurityException.class, f::submit);
            f.onRegion(() -> { f.allowed = true; f.online = false; });
            assertThrows(SecurityException.class, f::submit);
            f.onRegion(() -> { f.online = true; f.onAdmissionPermission = () -> f.player = f.newPlayer(); });
            assertThrows(SecurityException.class, f::submit);
            assertEquals(0, f.loads.get());
            assertEquals(0, f.descriptors.get());
            assertTrue(f.scheduled.isEmpty());
            f.unchanged(original, 0);
        }
    }

    @Test void invalidShutdownDurationsLeaveAdmissionOpenAndWorkerCannotAwaitItself() throws Exception {
        try (var f = new Fixture(directory)) {
            assertThrows(IllegalArgumentException.class, () -> f.service.shutdown(Duration.ofSeconds(-1), Duration.ZERO));
            assertThrows(ArithmeticException.class, () -> f.service.shutdown(Duration.ofSeconds(Long.MAX_VALUE), Duration.ZERO));
            f.manual = true;
            var submitted = f.submit();
            var selfWait = submitted.result().handle((review, failure) -> {
                assertThrows(IllegalStateException.class, f.service::close);
                return true;
            });
            var first = f.nextCheck();
            f.manual = false;
            f.onRegion(first::run);
            success(submitted);
            assertTrue(selfWait.toCompletableFuture().get(5, TimeUnit.SECONDS));
        }
    }

    @Test void startupValidatesLimitsBeforeCreatingDirectoryOrTakingLease() throws Exception {
        try (var f = new Fixture(directory)) {
            Path invalid = directory.resolve("invalid");
            for (var timeout : List.of(Duration.ZERO, Duration.ofNanos(-1), Duration.ofSeconds(6)))
                assertThrows(IllegalArgumentException.class, () -> PlayerSettlementReviewService.open(f.plugin, invalid, f.port, 1, timeout));
            assertThrows(IllegalArgumentException.class, () -> PlayerSettlementReviewService.open(f.plugin, invalid, f.port, 129, Duration.ofSeconds(1)));
            assertFalse(Files.exists(invalid));
            assertThrows(IOException.class, () -> PlayerSettlementReviewService.open(f.plugin, directory, f.port, 1, Duration.ofSeconds(1)));
            success(f.submit());
        }
    }

    @Test void cancellingResultCopyDoesNotCancelTheActualRequest() throws Exception {
        try (var f = new Fixture(directory)) {
            f.manual = true;
            var submitted = f.submit();
            var first = f.nextCheck();
            assertTrue(submitted.result().toCompletableFuture().cancel(false));
            assertFalse(submitted.result().toCompletableFuture().isDone());
            f.manual = false;
            f.onRegion(first::run);
            assertEquals(List.of(success(submitted)), f.store.reviews(ID));
        }
    }

    @Test void cancellationBeforeSchedulerReturnsStillCancelsTheLateTaskHandle() throws Exception {
        try (var f = new Fixture(directory)) {
            f.manual = true;
            byte[] original = f.bytes();
            var release = new CountDownLatch(1);
            f.beforeScheduleReturn = () -> awaitIgnoringInterrupt(release);
            var submitted = f.submit();
            var check = f.nextCheck();
            try { assertTrue(submitted.cancel()); }
            finally { release.countDown(); }
            assertInstanceOf(SecurityException.class, failure(submitted));
            assertTrue(check.cancels.get() > 0);
            f.onRegion(check::run);
            assertEquals(0, f.permissions.get());
            f.unchanged(original, 0);
        }
    }

    private static SettlementReview success(PlayerSettlementReviewService.Submission submitted) throws Exception {
        return submitted.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static Throwable failure(PlayerSettlementReviewService.Submission submitted) {
        try { success(submitted); throw new AssertionError("Review unexpectedly succeeded"); }
        catch (ExecutionException failed) { return failed.getCause(); }
        catch (CancellationException cancelled) { return cancelled; }
        catch (Exception unexpected) { throw new AssertionError(unexpected); }
    }

    private static boolean hasCause(Throwable failure, Class<? extends Throwable> type) {
        for (Throwable current = failure; current != null; current = current.getCause()) if (type.isInstance(current)) return true;
        return false;
    }

    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(5, TimeUnit.SECONDS), "Timed out waiting for test barrier"); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError(interrupted); }
    }

    private static void awaitIgnoringInterrupt(CountDownLatch latch) {
        boolean interrupted = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try {
            while (true) {
                try { assertTrue(latch.await(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)); return; }
                catch (InterruptedException ignored) { interrupted = true; }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }

    private static final class Fixture implements AutoCloseable {
        private final Path directory;
        private final AtomicReference<Thread> regionThread = new AtomicReference<>(), background = new AtomicReference<>();
        private final ExecutorService region = Executors.newSingleThreadExecutor(task -> {
            var thread = new Thread(task, "test-player-region");
            thread.setDaemon(true); regionThread.set(thread); return thread;
        });
        private final BlockingQueue<Check> waiting = new LinkedBlockingQueue<>();
        private final List<Check> scheduled = new CopyOnWriteArrayList<>();
        private final ThreadLocal<Boolean> inCallback = ThreadLocal.withInitial(() -> false);
        private final AtomicInteger permissions = new AtomicInteger(), queries = new AtomicInteger(), descriptors = new AtomicInteger(),
                loads = new AtomicInteger(), commits = new AtomicInteger();
        private final CountDownLatch lockAttempt = new CountDownLatch(1);
        private volatile boolean manual, duplicate, online = true, enabled = true, allowed = true, providerEnabled = true;
        private volatile String scheduleMode = "normal";
        private volatile Runnable onPermission = () -> { }, onAdmissionPermission = () -> { }, onQuery = () -> { },
                onCommit = () -> { }, beforeScheduleReturn = () -> { };
        private volatile Player player;
        private final EntityScheduler scheduler;
        private final Plugin plugin;
        private final FileSettlementSagaRepository store;
        private final IdempotentSettlementPort port;
        private final PlayerSettlementReviewService service;

        private Fixture(Path directory) throws IOException { this(directory, Duration.ofSeconds(2), 2); }
        @SuppressWarnings("unchecked")
        private Fixture(Path directory, Duration timeout, int capacity) throws IOException {
            this.directory = directory;
            scheduler = proxy(EntityScheduler.class, (method, args) -> {
                assertEquals("run", method);
                offRegion();
                if (scheduleMode.equals("exception")) throw new RejectedExecutionException("Scheduler unavailable");
                if (scheduleMode.equals("linkage")) throw new NoClassDefFoundError("Scheduler unavailable");
                if (scheduleMode.equals("null")) return null;
                var callback = (Consumer<ScheduledTask>) args[1];
                var check = new Check(task -> {
                    inCallback.set(true);
                    try { callback.accept(task); }
                    finally { inCallback.remove(); }
                }, (Runnable) args[2]);
                scheduled.add(check);
                if (scheduleMode.equals("retired")) check.retired.run();
                else if (scheduleMode.equals("callback-then-retired")) { onRegion(check::run); check.retired.run(); }
                else if (scheduleMode.equals("wrong-thread")) check.run();
                else if (manual) waiting.add(check);
                else region.execute(() -> { check.run(); if (duplicate) check.run(); });
                beforeScheduleReturn.run();
                return check.task;
            });
            player = newPlayer();
            var server = proxy(Server.class, (method, args) -> switch (method) {
                case "isOwnedByCurrentRegion" -> Thread.currentThread() == regionThread.get();
                case "getPlayer" -> { ownsRegion(); assertEquals(REVIEWER, args[0]); yield player; }
                default -> throw new AssertionError(method);
            });
            plugin = proxy(Plugin.class, (method, args) -> switch (method) {
                case "getServer" -> server;
                case "isEnabled" -> enabled;
                default -> throw new AssertionError(method);
            });
            store = new FileSettlementSagaRepository(directory);
            seed(store, true, 0);
            var initial = initial();
            store.replace(new SettlementSaga(1, initial.request(), initial.permit(), SettlementSaga.State.MANUAL_REVIEW,
                    1, "EXTERNAL_OUTCOME_UNKNOWN"), 0);
            port = new IdempotentSettlementPort() {
                @Override public Capability capability() { offRegion(); assertTrue(providerEnabled); return new Capability(true, true, "test-worker-provider"); }
                @Override public RecoveryDescriptor recoveryDescriptor() { descriptors.incrementAndGet(); return new RecoveryDescriptor(capability(), BINDING); }
                @Override public Observation inspect(SettlementOperation operation) {
                    offRegion(); queries.incrementAndGet(); onQuery.run(); return Observation.NOT_APPLIED;
                }
                @Override public Outcome apply(SettlementOperation operation) { throw new AssertionError("Review must not apply assets"); }
            };
            var tracked = new SettlementSagaRepository() {
                @Override public <T> T withExclusiveSaga(UUID id, Supplier<T> action) {
                    offRegion(); lockAttempt.countDown(); return store.withExclusiveSaga(id, action);
                }
                @Override public Optional<SettlementSaga> load(UUID id) { offRegion(); loads.incrementAndGet(); return store.load(id); }
                @Override public List<SettlementReview> reviews(UUID id) { offRegion(); return store.reviews(id); }
                @Override public Optional<SettlementAuthorityBinding> authorityBinding(UUID id) { offRegion(); return store.authorityBinding(id); }
                @Override public SettlementReview commitReview(SettlementReview review) {
                    offRegion(); commits.incrementAndGet(); onCommit.run(); return store.commitReview(review);
                }
                @Override public SettlementSaga create(SettlementSaga saga) { throw new AssertionError("Review cannot create a saga"); }
                @Override public SettlementSaga replace(SettlementSaga saga, long revision) { throw new AssertionError("Review must commit audit atomically"); }
            };
            service = new PlayerSettlementReviewService(plugin, port, tracked,
                    PersistentWorker.commands("test-settlement-review", directory, capacity), timeout);
        }

        private Player newPlayer() {
            return proxy(Player.class, (method, args) -> {
                ownsRegion();
                return switch (method) {
                    case "getUniqueId" -> REVIEWER;
                    case "getScheduler" -> scheduler;
                    case "isOnline" -> online;
                    case "hasPermission" -> {
                        assertEquals(PlayerSettlementReviewAuthorizer.PERMISSION, args[0]);
                        boolean permitted = allowed;
                        if (inCallback.get()) { permissions.incrementAndGet(); onPermission.run(); }
                        else onAdmissionPermission.run();
                        yield permitted;
                    }
                    default -> throw new AssertionError(method);
                };
            });
        }

        private void ownsRegion() { assertSame(regionThread.get(), Thread.currentThread(), "Player state read off region"); }
        private void offRegion() { assertNotSame(regionThread.get(), Thread.currentThread(), "Blocking work on region"); background.set(Thread.currentThread()); }
        private PlayerSettlementReviewService.Submission submit() { return onRegion(() -> service.submit(player, REQUEST, 200)); }
        private void onRegion(Runnable action) { onRegion(() -> { action.run(); return null; }); }
        private <T> T onRegion(Callable<T> action) {
            try { return region.submit(action).get(5, TimeUnit.SECONDS); }
            catch (ExecutionException failure) {
                if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
                if (failure.getCause() instanceof Error error) throw error;
                throw new AssertionError(failure.getCause());
            } catch (Exception failure) { throw new AssertionError(failure); }
        }
        private Check nextCheck() throws InterruptedException { var check = waiting.poll(5, TimeUnit.SECONDS); assertNotNull(check); return check; }
        private byte[] bytes() throws IOException { return Files.readAllBytes(directory.resolve(ID + ".settlement.json")); }
        private void unchanged(byte[] original, int expectedQueries) throws IOException {
            assertArrayEquals(original, bytes());
            assertTrue(store.reviews(ID).isEmpty());
            assertEquals(0, commits.get());
            assertEquals(expectedQueries, queries.get());
        }
        @Override public void close() {
            try { assertTrue(service.shutdown(Duration.ofSeconds(2), Duration.ofSeconds(1)).complete()); }
            finally {
                region.shutdownNow();
                try { assertTrue(region.awaitTermination(5, TimeUnit.SECONDS)); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError(interrupted); }
            }
        }
    }

    private static final class Check {
        private final AtomicInteger cancels = new AtomicInteger();
        private final Consumer<ScheduledTask> callback;
        private final Runnable retired;
        private final ScheduledTask task = proxy(ScheduledTask.class, (method, args) -> {
            assertEquals("cancel", method); cancels.incrementAndGet(); return ScheduledTask.CancelledState.CANCELLED_BY_CALLER;
        });
        private Check(Consumer<ScheduledTask> callback, Runnable retired) { this.callback = callback; this.retired = retired; }
        private void run() { callback.accept(task); }
    }

    @FunctionalInterface private interface Call { Object invoke(String method, Object[] args); }
    private static <T> T proxy(Class<T> type, Call call) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (instance, method, args) -> call.invoke(method.getName(), args)));
    }
}
