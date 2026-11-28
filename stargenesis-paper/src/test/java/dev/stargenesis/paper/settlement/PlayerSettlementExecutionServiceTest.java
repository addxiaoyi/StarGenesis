package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.*;

import static dev.stargenesis.paper.settlement.SettlementExecutionFixture.*;
import static dev.stargenesis.paper.settlement.PlayerSettlementExecutionService.ExecutionRequest;
import static org.junit.jupiter.api.Assertions.*;

class PlayerSettlementExecutionServiceTest {
    @TempDir Path directory;

    @Test void beginAndEachRevisionAdvanceRunOffRegionWithOriginalBindingAndPermit() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            var initial = success(f.begin());
            assertEquals(SettlementSaga.State.PREPARED, initial.state());
            assertEquals(0, f.applies.get()); assertEquals(1, f.grants.get());
            assertEquals(BINDING, f.store.authorityBinding(ID).orElseThrow());
            var paid = success(f.advance(0));
            assertEquals(SettlementSaga.State.PAYMENT_APPLIED, paid.state());
            assertEquals(paid, success(f.advance(0)), "Old revision must not deliver items");
            assertEquals(1, f.applies.get());
            var completed = success(f.advance(1));
            assertEquals(SettlementSaga.State.COMPLETED, completed.state());
            assertEquals(initial.permit(), completed.permit()); assertEquals(2, f.applies.get());
            assertEquals(2, f.applied.size()); assertEquals(3, f.commits.get());
        }
    }

    @Test void exactBeginRetryAndTerminalReadNeverDiscoverOfflineServices() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.seed(SettlementSaga.State.COMPLETED);
            f.ports.clear(); f.policies.clear();
            assertEquals(f.store.load(ID).orElseThrow(), success(f.begin()));
            assertEquals(f.store.load(ID).orElseThrow(), success(f.advance(2)));
            assertEquals(0, f.lookups.get()); assertEquals(0, f.applies.get());
        }
    }

    @Test void changedBeginAndFutureRevisionFailBeforeServiceDiscovery() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.seed(SettlementSaga.State.PREPARED);
            var changed = new SettlementRequest(ID, ACTOR, ACTOR, SELLER, 21, "fixture:iron", 2, 1000);
            assertInstanceOf(IllegalArgumentException.class, failure(f.submit(ExecutionRequest.begin(changed))));
            assertInstanceOf(IllegalArgumentException.class, failure(f.advance(1)));
            assertEquals(0, f.lookups.get());
        }
    }

    @Test void actorAndOwningRegionAreRequiredEvenForTerminalSnapshots() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.seed(SettlementSaga.State.COMPLETED);
            assertThrows(SecurityException.class, () -> f.service.submit(f.player, ExecutionRequest.advance(ID, 2)));
            f.player = f.newPlayer(SELLER); f.onlinePlayers.put(SELLER, f.player);
            assertThrows(SecurityException.class, f::begin);
            assertInstanceOf(SecurityException.class, failure(f.advance(2)));
            assertEquals(0, f.lookups.get());
        }
    }

    @Test void inspectPrivilegeDoesNotGrantExecutionOrConsent() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.allowed = false; f.inspectAllowed = true;
            assertThrows(SecurityException.class, f::begin);
            f.allowed = true; f.verify = false;
            assertInstanceOf(SecurityException.class, failure(f.begin()));
            assertTrue(f.store.load(ID).isEmpty()); assertEquals(0, f.applies.get());
        }
    }

    @Test void clockComesFromPolicyAndExpiredRequestCannotBePrepared() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.tick.set(1000);
            assertInstanceOf(IllegalArgumentException.class, failure(f.begin()));
            assertEquals(0, f.grants.get()); assertTrue(f.store.load(ID).isEmpty());
        }
    }

    @Test void nullOrMismatchedOrFuturePermitFailsEvenIfPolicySaysVerified() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.overridePermit = permit(TRADE, 100);
            assertInstanceOf(SecurityException.class, failure(f.begin()));
            var changed = new SettlementRequest(ID, ACTOR, ACTOR, SELLER, 21, "fixture:iron", 2, 1000);
            f.overridePermit = permit(changed, 1);
            assertInstanceOf(SecurityException.class, failure(f.begin()));
            f.policies.clear();
            f.policies.add(f.policyRegistration(new SettlementExecutionPolicy() {
                @Override public long currentTick() { return 10; }
                @Override public SettlementPermit authorize(SettlementRequest request, long tick) { return null; }
                @Override public boolean verify(SettlementRequest request, SettlementPermit permit, long tick) { return true; }
            }));
            assertInstanceOf(NullPointerException.class, failure(f.begin()));
            assertTrue(f.store.load(ID).isEmpty());
        }
    }

    @Test void clockRegressionAndExpiryInsideAuthorizationDoNotSave() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.onGrant = () -> f.tick.set(9);
            assertInstanceOf(SecurityException.class, failure(f.begin()));
            f.tick.set(10); f.onGrant = () -> f.tick.set(1000);
            assertInstanceOf(SecurityException.class, failure(f.begin()));
            assertTrue(f.store.load(ID).isEmpty()); assertEquals(0, f.commits.get());
        }
    }

    @Test void expiryDuringVerifyPreventsNewPayment() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.seed(SettlementSaga.State.PREPARED);
            f.onVerify = () -> f.tick.set(1000);
            assertEquals(SettlementSaga.State.FAILED, success(f.advance(0)).state());
            assertEquals(0, f.applies.get());
        }
    }

    @Test void revocationBetweenCoreVerifyAndApplyPreventsExternalEffect() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.seed(SettlementSaga.State.PREPARED);
            f.onVerify = () -> { if (f.verifies.get() == 2) f.verify = false; };
            assertEquals(SettlementSaga.State.PREPARED, success(f.advance(0)).state());
            assertEquals(0, f.applies.get());
            assertEquals(SettlementSaga.State.FAILED, success(f.advance(0)).state());
        }
    }

    @Test void historicalPaymentRecoversWithoutAvailablePolicyOrNewDebit() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.seed(SettlementSaga.State.PREPARED);
            var payment = SettlementOperation.forPhase(TRADE, SettlementOperation.Phase.PAYMENT);
            f.applied.put(payment.idempotencyKey(), payment); f.policies.clear();
            assertEquals(SettlementSaga.State.PAYMENT_APPLIED, success(f.advance(0)).state());
            assertEquals(0, f.applies.get()); assertEquals(0, f.verifies.get());
        }
    }

    @Test void deliveryFailureThenCompensationDoesNotNeedFreshTradePolicy() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.seed(SettlementSaga.State.PAYMENT_APPLIED); f.outcome = IdempotentSettlementPort.Outcome.NO_EFFECT;
            assertEquals(SettlementSaga.State.COMPENSATION_REQUIRED, success(f.advance(1)).state());
            f.policies.clear(); f.outcome = IdempotentSettlementPort.Outcome.APPLIED;
            assertEquals(SettlementSaga.State.COMPENSATED, success(f.advance(2)).state());
            assertEquals(2, f.applies.get());
            assertEquals(SettlementOperation.forPhase(TRADE, SettlementOperation.Phase.COMPENSATION), f.applied.values().iterator().next());
        }
    }

    @Test void unknownHistoryRequiresReviewWithoutApplying() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.seed(SettlementSaga.State.PREPARED); f.observation = IdempotentSettlementPort.Observation.UNKNOWN;
            assertEquals(SettlementSaga.State.MANUAL_REVIEW, success(f.advance(0)).state());
            assertEquals(0, f.applies.get());
        }
    }

    @Test void externalCommitBeforeThrownResponseRecoversWithoutDuplicatePayment() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.seed(SettlementSaga.State.PREPARED); f.onApply = () -> { throw new IllegalStateException("lost response"); };
            assertEquals(SettlementSaga.State.PREPARED, success(f.advance(0)).state());
            f.onApply = () -> { };
            assertEquals(SettlementSaga.State.PAYMENT_APPLIED, success(f.advance(0)).state());
            assertEquals(1, f.applies.get()); assertEquals(1, f.applied.size());
        }
    }

    @Test void externalCommitBeforeDiskFailureRecoversByOriginalKey() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.seed(SettlementSaga.State.PREPARED); f.failReplace = true;
            assertInstanceOf(IllegalStateException.class, failure(f.advance(0)));
            assertEquals(0, f.store.load(ID).orElseThrow().revision());
            f.failReplace = false;
            assertEquals(SettlementSaga.State.PAYMENT_APPLIED, success(f.advance(0)).state());
            assertEquals(1, f.applies.get());
        }
    }

    @Test void duplicateConcurrentAdvanceCannotExecuteNextPhase() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.seed(SettlementSaga.State.PREPARED);
            var first = f.advance(0); var second = f.advance(0);
            assertEquals(success(first), success(second)); assertEquals(1, f.applies.get());
        }
    }

    @Test void unboundLegacySagaCannotAdoptCurrentProvider() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.store.create(new SettlementSaga(1, TRADE, permit(TRADE, 1), SettlementSaga.State.PREPARED, 0, ""));
            assertInstanceOf(IllegalStateException.class, failure(f.advance(0)));
            assertEquals(0, f.applies.get()); assertTrue(f.store.authorityBinding(ID).isEmpty());
        }
    }

    @Test void providerRegistrationReplacementDuringEffectLeavesSnapshotForRecovery() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.seed(SettlementSaga.State.PREPARED);
            f.onApply = () -> { f.ports.clear(); f.ports.add(f.portRegistration(f.port)); };
            assertInstanceOf(IllegalStateException.class, failure(f.advance(0)));
            assertEquals(0, f.store.load(ID).orElseThrow().revision());
            f.onApply = () -> { };
            assertEquals(SettlementSaga.State.PAYMENT_APPLIED, success(f.advance(0)).state());
            assertEquals(1, f.applies.get());
        }
    }

    @Test void policyReplacementDuringAuthorizationCannotGrantTrade() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.onGrant = () -> { f.policies.clear(); f.policies.add(f.policyRegistration(f.policy)); };
            assertInstanceOf(IllegalStateException.class, failure(f.begin()));
            assertTrue(f.store.load(ID).isEmpty()); assertEquals(0, f.applies.get());
        }
    }

    @Test void ambiguousServicesFailClosedWithoutAssetEffects() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.policies.add(f.policyRegistration(f.policy));
            assertInstanceOf(IllegalStateException.class, failure(f.begin()));
            f.policies.removeLast(); f.ports.add(f.portRegistration(f.port));
            assertInstanceOf(IllegalStateException.class, failure(f.begin()));
            assertEquals(0, f.applies.get()); assertTrue(f.store.load(ID).isEmpty());
        }
    }

    @Test void changedDescriptorInsideFinalVerifyCannotApplyOrSave() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.seed(SettlementSaga.State.PREPARED);
            f.onVerify = () -> { if (f.verifies.get() == 2) f.binding = new SettlementAuthorityBinding(
                    new SettlementAuthorityBinding.AuthorityDomain("other:credits", "other:history"), BINDING.item()); };
            assertInstanceOf(IllegalStateException.class, failure(f.advance(0)));
            assertEquals(0, f.applies.get()); assertEquals(0, f.store.load(ID).orElseThrow().revision());
        }
    }

    @Test void permissionRevokedInsideProviderStopsBeforeAnyNewEffect() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.seed(SettlementSaga.State.PREPARED); f.onQuery = () -> f.allowed = false;
            assertPermissionFailure(failure(f.advance(0)));
            assertEquals(0, f.applies.get()); assertEquals(0, f.store.load(ID).orElseThrow().revision());
        }
    }

    @Test void permissionCallbackReconnectCannotReuseOldConnection() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.onPermission = () -> f.onlinePlayers.put(ACTOR, f.newPlayer(ACTOR));
            assertThrows(SecurityException.class, f::begin);
            assertEquals(0, f.lookups.get());
        }
    }

    @Test void queuedCancellationDoesNotReleaseUndrainedCapacity() throws Exception {
        try (var f = new SettlementExecutionFixture(directory, 1, Duration.ofSeconds(2))) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onGrant = () -> { entered.countDown(); uninterruptible(release); };
            var running = f.begin();
            try {
                await(entered); var queued = f.begin();
                assertTrue(queued.cancel()); assertFalse(queued.cancel());
                assertInstanceOf(CancellationException.class, failure(queued));
                assertFalse(queued.isDrained()); assertThrows(RejectedExecutionException.class, f::begin);
            } finally { release.countDown(); }
            success(running); assertEquals(1, f.grants.get());
        }
    }

    @Test void cancellationInsideExternalCommitLeavesSavedStateForLookup() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.seed(SettlementSaga.State.PREPARED);
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onApply = () -> { entered.countDown(); uninterruptible(release); };
            var running = f.advance(0);
            try { await(entered); assertTrue(running.cancel()); assertFalse(running.result().toCompletableFuture().isDone()); }
            finally { release.countDown(); }
            assertPermissionFailure(failure(running));
            f.onApply = () -> { };
            assertEquals(SettlementSaga.State.PAYMENT_APPLIED, success(f.advance(0)).state()); assertEquals(1, f.applies.get());
        }
    }

    @Test void cancellationInsideAtomicSaveReturnsActualCommittedResult() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onCommit = () -> { entered.countDown(); uninterruptible(release); };
            var running = f.begin();
            try { await(entered); assertTrue(running.cancel()); }
            finally { release.countDown(); }
            assertEquals(success(running), f.store.load(ID).orElseThrow());
        }
    }

    @Test void queuedAndSagaLockStartDeadlinePreventNewWork() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.onLock = () -> f.nanoClock.addAndGet(Duration.ofSeconds(31).toNanos());
            assertInstanceOf(CancellationException.class, failure(f.begin()));
            assertEquals(0, f.lookups.get()); assertTrue(f.store.load(ID).isEmpty());
        }
    }

    @Test void timedOutAndLatePermissionCallbackCannotPublishAuthorization() throws Exception {
        try (var f = new SettlementExecutionFixture(directory, 1, Duration.ofMillis(40))) {
            f.manualScheduler = true; var running = f.begin();
            var callback = f.checks.poll(5, TimeUnit.SECONDS); assertNotNull(callback);
            assertInstanceOf(SecurityException.class, failure(running));
            f.onRegion(callback); assertEquals(0, f.lookups.get()); assertTrue(f.store.load(ID).isEmpty());
        }
    }

    @Test void duplicateSchedulerCallbacksOnlyPerformOneTransaction() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.duplicateCallbacks = true; success(f.begin()); success(f.advance(0));
            assertEquals(1, f.grants.get()); assertEquals(1, f.applies.get());
        }
    }

    @Test void retiredSchedulerRejectsWithoutServiceDiscovery() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.retireScheduler = true;
            assertInstanceOf(SecurityException.class, failure(f.begin())); assertEquals(0, f.lookups.get());
        }
    }

    @Test void shutdownRetainsDirectoryUntilUncooperativeEffectDrains() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.seed(SettlementSaga.State.PREPARED);
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onApply = () -> { entered.countDown(); uninterruptible(release); };
            var running = f.advance(0);
            try {
                await(entered); var queued = f.advance(0);
                assertFalse(f.service.shutdown(Duration.ZERO, Duration.ofMillis(20)).complete());
                assertFalse(running.result().toCompletableFuture().isDone());
                assertInstanceOf(CancellationException.class, failure(queued));
                assertThrows(IOException.class, () -> PlayerSettlementExecutionService.open(f.plugin, directory, "FixtureAssets", "FixturePolicy"));
            } finally { release.countDown(); }
            assertPermissionFailure(failure(running));
            assertTrue(f.service.shutdown(Duration.ofSeconds(2), Duration.ZERO).complete());
        }
    }

    @Test void resultCopyCancellationDoesNotCancelRealWork() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onGrant = () -> { entered.countDown(); uninterruptible(release); };
            var running = f.begin();
            try { await(entered); assertTrue(running.result().toCompletableFuture().cancel(false)); }
            finally { release.countDown(); }
            assertEquals(SettlementSaga.State.PREPARED, success(running).state());
        }
    }

    @Test void expiryInsideLastProviderCallbackPreventsPaymentAndPrepareCommit() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.onDescriptor = () -> { if (f.verifies.get() >= 2) f.tick.set(1000); };
            assertInstanceOf(SecurityException.class, failure(f.begin()));
            assertTrue(f.store.load(ID).isEmpty());
            f.tick.set(10); f.verifies.set(0); f.seed(SettlementSaga.State.PREPARED);
            assertEquals(SettlementSaga.State.PREPARED, success(f.advance(0)).state());
            assertEquals(0, f.applies.get()); assertEquals(0, f.commits.get());
        }
    }

    @Test void observedServiceWithdrawalCannotBeUndoneWithinSameRequestHandle() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            var service = new RegisteredSettlementService<>(f.plugin, "FixturePolicy", SettlementExecutionPolicy.class);
            assertEquals(10L, service.call(SettlementExecutionPolicy::currentTick));
            var registration = f.policies.getFirst(); f.policies.clear();
            assertThrows(IllegalStateException.class, () -> service.call(SettlementExecutionPolicy::currentTick));
            f.policies.add(registration);
            assertThrows(IllegalStateException.class, () -> service.call(SettlementExecutionPolicy::currentTick));
            assertTrue(f.store.load(ID).isEmpty());
        }
    }

    @Test void missingPolicyCannotApplyPaymentDespitePlayerPermission() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.seed(SettlementSaga.State.PREPARED); f.policies.clear();
            assertInstanceOf(IllegalStateException.class, failure(f.advance(0)));
            assertEquals(0, f.applies.get()); assertEquals(0, f.store.load(ID).orElseThrow().revision());
        }
    }

    @Test void shutdownWakesPermissionWaitAndCancelsQueuedJobs() throws Exception {
        try (var f = new SettlementExecutionFixture(directory, 1, Duration.ofSeconds(5))) {
            f.manualScheduler = true; var running = f.begin();
            var callback = f.checks.poll(5, TimeUnit.SECONDS); assertNotNull(callback);
            var queued = f.begin();
            assertTrue(f.service.shutdown(Duration.ofSeconds(2), Duration.ZERO).complete());
            assertInstanceOf(SecurityException.class, failure(running));
            assertInstanceOf(CancellationException.class, failure(queued));
            f.onRegion(callback); assertEquals(0, f.lookups.get());
            assertThrows(RejectedExecutionException.class, f::begin);
        }
    }

    @Test void permissionRevocationAfterExternalCommitIsRecoverableWithoutAnotherDebit() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.seed(SettlementSaga.State.PREPARED); f.onApply = () -> f.allowed = false;
            assertPermissionFailure(failure(f.advance(0)));
            assertEquals(0, f.store.load(ID).orElseThrow().revision());
            f.allowed = true; f.onApply = () -> { };
            assertEquals(SettlementSaga.State.PAYMENT_APPLIED, success(f.advance(0)).state());
            assertEquals(1, f.applies.get());
        }
    }

    private static void assertPermissionFailure(Throwable failure) {
        var wrapped = assertInstanceOf(IllegalStateException.class, failure);
        assertInstanceOf(SecurityException.class, wrapped.getCause());
    }
}
