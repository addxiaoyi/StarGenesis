package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.*;

import static dev.stargenesis.paper.settlement.SettlementDiagnosticFixtures.*;
import static dev.stargenesis.paper.settlement.SettlementExecutionFixture.await;
import static dev.stargenesis.paper.settlement.SettlementExecutionFixture.uninterruptible;
import static dev.stargenesis.paper.settlement.SettlementMigrationFixture.*;
import static org.junit.jupiter.api.Assertions.*;

class PlayerSettlementMigrationServiceTest {
    @TempDir Path directory;

    @Test void migrationCommitsExactSourceBindingAndAuditWithoutAdvancingLegacyTrade() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            var before = f.store.load(ID).orElseThrow(); var migrated = success(f.submit());
            assertEquals(before, f.store.load(ID).orElseThrow()); assertEquals(f.request, migrated.request());
            assertEquals(before, migrated.source().saga()); assertEquals(300, migrated.logicalTick());
            var reopened = new FileSettlementSagaRepository(directory);
            assertEquals(BINDING, reopened.authorityBinding(ID).orElseThrow());
            assertEquals(migrated, reopened.bindingMigration(ID).orElseThrow());
            assertEquals(1, f.commits.get()); assertEquals(2, f.verifies.get());
        }
    }

    @Test void reviewedLegacyHistoryAndOriginalPermitSurviveMigration() throws Exception {
        try (var f = new SettlementMigrationFixture(directory, 1, 32, Duration.ofSeconds(2))) {
            var before = f.store.load(ID).orElseThrow(); var history = f.store.reviews(ID);
            var saved = success(f.submit());
            assertEquals(2, saved.source().schemaVersion()); assertEquals(history, saved.source().reviews());
            assertEquals(history, f.store.reviews(ID)); assertEquals(before, f.store.load(ID).orElseThrow());
            assertEquals(before.permit(), saved.source().saga().permit());
        }
    }

    @Test void sameRequestRetryReauthorizesAndReturnsOriginalAuditUnchanged() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            var saved = success(f.submit()); byte[] committed = f.bytes();
            f.base.tick.set(310); assertEquals(saved, success(f.submit()));
            assertArrayEquals(committed, f.bytes()); assertEquals(2, f.grants.get()); assertEquals(1, f.commits.get());
            f.verified = false;
            assertInstanceOf(SecurityException.class, failure(f.submit())); assertArrayEquals(committed, f.bytes());
        }
    }

    @Test void changedCommittedRequestCannotRebindOrBypassOriginalReviewer() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            success(f.submit()); byte[] committed = f.bytes();
            var changed = request(f.request, UUID.randomUUID(), REVIEWER, f.request.sourceSha256(), BINDING);
            assertInstanceOf(IllegalStateException.class, failure(f.submit(changed)));
            assertArrayEquals(committed, f.bytes()); assertEquals(1, f.grants.get()); assertEquals(1, f.commits.get());
        }
    }

    @Test void participantSelfReviewAndMismatchedSessionRejectBeforePolicyDiscovery() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            byte[] before = f.bytes();
            var asBuyer = request(f.request, f.request.migrationId(), BUYER, f.request.sourceSha256(), BINDING);
            assertThrows(SecurityException.class, () -> f.submit(asBuyer));
            f.base.player = f.base.newPlayer(BUYER); f.base.onlinePlayers.put(BUYER, f.base.player);
            assertInstanceOf(SecurityException.class, failure(f.submit(asBuyer)));
            assertEquals(0, f.base.lookups.get()); f.unchanged(before);
        }
    }

    @Test void executionAndInspectPermissionsCannotSubstituteMigrationPermission() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            f.base.allowed = true; f.base.inspectAllowed = true; f.base.migrationAllowed = false;
            byte[] before = f.bytes(); assertThrows(SecurityException.class, f::submit);
            assertEquals(0, f.base.lookups.get()); f.unchanged(before);
        }
    }

    @Test void wrongHashAndRevisionRejectBeforePolicyAndPreserveOriginalBytes() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            byte[] before = f.bytes();
            assertInstanceOf(IllegalArgumentException.class, failure(f.submit(request(f.request, f.request.migrationId(), REVIEWER, "0".repeat(64), BINDING))));
            var stale = new SettlementBindingMigrationRequest(f.request.migrationId(), ID, REVIEWER, 1, f.request.sourceSha256(), BINDING, "stale-revision");
            assertInstanceOf(IllegalArgumentException.class, failure(f.submit(stale)));
            assertEquals(0, f.base.lookups.get()); f.unchanged(before);
        }
    }

    @Test void suppliedBindingStillRequiresIndependentOriginalHistoryEvidence() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            byte[] before = f.bytes();
            var other = new SettlementAuthorityBinding(BINDING.credits(), new SettlementAuthorityBinding.AuthorityDomain("other:items", "other:history"));
            assertInstanceOf(SecurityException.class, failure(f.submit(request(f.request, f.request.migrationId(), REVIEWER, f.request.sourceSha256(), other))));
            assertEquals(1, f.grants.get()); f.unchanged(before);
        }
    }

    @Test void missingAndDuplicateMigrationPolicyNeverFallBackToTransactionPolicy() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            byte[] before = f.bytes(); f.base.migrationPolicies.clear();
            assertInstanceOf(IllegalStateException.class, failure(f.submit()));
            f.base.migrationPolicies.add(f.registration(f.policy)); f.base.migrationPolicies.add(f.registration(f.policy));
            assertInstanceOf(IllegalStateException.class, failure(f.submit())); f.unchanged(before);
        }
    }

    @Test void policyReplacementDuringGrantInvalidatesEntireRequest() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            byte[] before = f.bytes();
            f.onGrant = () -> { f.base.migrationPolicies.clear(); f.base.migrationPolicies.add(f.registration(f.policy)); };
            assertInstanceOf(SecurityException.class, failure(f.submit())); f.unchanged(before);
        }
    }

    @Test void nullChangedOrWithdrawnGrantCannotCommit() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            byte[] before = f.bytes(); var original = f.grant; f.grant = null;
            assertInstanceOf(SecurityException.class, failure(f.submit()));
            f.grant = original; f.onGrant = () -> f.grant = new SettlementBindingMigrationAuthorizer.Authorization("other-policy", "other-proof");
            assertInstanceOf(SecurityException.class, failure(f.submit()));
            f.onGrant = () -> { }; f.grant = original; f.verified = false;
            assertInstanceOf(SecurityException.class, failure(f.submit())); f.unchanged(before);
        }
    }

    @Test void finalGrantVerificationCanWithdrawAuthorizationAfterCoordinatorCheck() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            byte[] before = f.bytes(); f.onVerify = () -> { if (f.verifies.get() == 2) f.verified = false; };
            assertInstanceOf(SecurityException.class, failure(f.submit()));
            assertEquals(2, f.verifies.get()); f.unchanged(before);
        }
    }

    @Test void freshClockReachesVerificationButOriginalAuditTickIsRetained() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            f.onGrant = () -> f.base.tick.set(310);
            var saved = success(f.submit()); assertEquals(300, saved.logicalTick());
            assertEquals(java.util.List.of(310L, 310L), f.verifyTicks);
        }
    }

    @Test void regressedClockOrClockOlderThanSavedAuditRejectsMigration() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            byte[] before = f.bytes(); f.onGrant = () -> f.base.tick.set(299);
            assertInstanceOf(SecurityException.class, failure(f.submit())); f.unchanged(before);
            f.onGrant = () -> { }; f.base.tick.set(300); success(f.submit()); var committed = f.bytes();
            f.base.tick.set(299); assertInstanceOf(SecurityException.class, failure(f.submit())); assertArrayEquals(committed, f.bytes());
        }
    }

    @Test void migrationClockCannotPredateExistingReviewHistory() throws Exception {
        try (var f = new SettlementMigrationFixture(directory, 1, 32, Duration.ofSeconds(2))) {
            byte[] before = f.bytes(); f.base.tick.set(199);
            assertInstanceOf(IllegalArgumentException.class, failure(f.submit()));
            assertEquals(0, f.grants.get()); f.unchanged(before);
        }
    }

    @Test void permissionRevokedDuringGrantOrPlayerReconnectedCannotCommit() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            byte[] before = f.bytes(); f.onGrant = () -> f.base.migrationAllowed = false;
            assertInstanceOf(SecurityException.class, failure(f.submit()));
            f.base.migrationAllowed = true; f.onGrant = () -> f.base.onlinePlayers.put(REVIEWER, f.base.newPlayer(REVIEWER));
            assertInstanceOf(SecurityException.class, failure(f.submit())); f.unchanged(before);
        }
    }

    @Test void rawSourceChangedInsidePolicyCannotBeAdoptedEvenWithSameParsedTrade() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            byte[] before = f.bytes();
            f.onVerify = () -> {
                if (f.verifies.get() != 1) return;
                try { Files.writeString(directory.resolve(ID + ".settlement.json"), new String(before, StandardCharsets.UTF_8) + "\n", StandardCharsets.UTF_8); }
                catch (IOException failed) { throw new AssertionError(failed); }
            };
            assertNotNull(failure(f.submit())); assertEquals(0, f.commits.get());
            assertTrue(f.store.authorityBinding(ID).isEmpty()); assertTrue(f.store.bindingMigration(ID).isEmpty());
            assertEquals(initial(), f.store.load(ID).orElseThrow());
        }
    }

    @Test void failedWriteCanRetryAndLostCommittedResponseReturnsOriginalAudit() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            byte[] before = f.bytes(); f.failBeforeCommit = true;
            assertInstanceOf(IllegalStateException.class, failure(f.submit())); f.unchanged(before);
            f.failBeforeCommit = false; f.failAfterCommit = true;
            assertInstanceOf(IllegalStateException.class, failure(f.submit()));
            var committed = f.store.bindingMigration(ID).orElseThrow(); byte[] bytes = f.bytes();
            f.failAfterCommit = false; assertEquals(committed, success(f.submit()));
            assertArrayEquals(bytes, f.bytes()); assertEquals(1, f.commits.get());
        }
    }

    @Test void duplicateQueuedRequestsOnlyCommitOnceAndBothReauthorize() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            var first = f.submit(); var second = f.submit(); assertEquals(success(first), success(second));
            assertEquals(1, f.commits.get()); assertEquals(2, f.grants.get());
        }
    }

    @Test void queuedCancellationRetainsQueueSlotUntilDrained() throws Exception {
        try (var f = new SettlementMigrationFixture(directory, 0, 1, Duration.ofSeconds(2))) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onGrant = () -> { entered.countDown(); uninterruptible(release); }; var running = f.submit();
            try {
                await(entered); var queued = f.submit(); assertTrue(queued.cancel()); assertFalse(queued.cancel());
                assertInstanceOf(CancellationException.class, failure(queued)); assertFalse(queued.isDrained());
                assertThrows(RejectedExecutionException.class, f::submit);
            } finally { release.countDown(); }
            success(running); assertEquals(1, f.grants.get());
        }
    }

    @Test void cancellationDuringPolicyCannotSaveButCancellationInsideCommitReportsTruth() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            byte[] before = f.bytes(); var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onGrant = () -> { entered.countDown(); uninterruptible(release); }; var running = f.submit();
            try { await(entered); assertTrue(running.cancel()); assertFalse(running.result().toCompletableFuture().isDone()); }
            finally { release.countDown(); }
            assertInstanceOf(SecurityException.class, failure(running)); f.unchanged(before); f.onGrant = () -> { };
            var inCommit = new CountDownLatch(1); var finish = new CountDownLatch(1);
            f.onCommit = () -> { inCommit.countDown(); uninterruptible(finish); }; var committing = f.submit();
            try { await(inCommit); assertTrue(committing.cancel()); } finally { finish.countDown(); }
            assertEquals(success(committing), f.store.bindingMigration(ID).orElseThrow());
        }
    }

    @Test void sagaLockDelayCountsTowardStartDeadline() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            byte[] before = f.bytes(); f.onLock = () -> f.base.nanoClock.addAndGet(Duration.ofSeconds(31).toNanos());
            assertInstanceOf(CancellationException.class, failure(f.submit())); assertEquals(0, f.base.lookups.get()); f.unchanged(before);
        }
    }

    @Test void timedOutLateAndRetiredPermissionCallbacksCannotGrantMigration() throws Exception {
        try (var f = new SettlementMigrationFixture(directory, 0, 1, Duration.ofMillis(40))) {
            byte[] before = f.bytes(); f.base.manualScheduler = true; var running = f.submit();
            var callback = f.base.checks.poll(5, TimeUnit.SECONDS); assertNotNull(callback);
            assertInstanceOf(SecurityException.class, failure(running)); f.base.onRegion(callback);
            f.base.manualScheduler = false; f.base.retireScheduler = true;
            assertInstanceOf(SecurityException.class, failure(f.submit())); assertEquals(0, f.base.lookups.get()); f.unchanged(before);
        }
    }

    @Test void duplicatePermissionCallbacksDoNotRepeatMigration() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            f.base.duplicateCallbacks = true; success(f.submit()); assertEquals(1, f.grants.get()); assertEquals(1, f.commits.get());
        }
    }

    @Test void shutdownWakesPermissionWaitAndQueuedWorkWithoutWaitingForDeadline() throws Exception {
        try (var f = new SettlementMigrationFixture(directory, 0, 1, Duration.ofSeconds(5))) {
            f.base.manualScheduler = true; var running = f.submit();
            var callback = f.base.checks.poll(5, TimeUnit.SECONDS); assertNotNull(callback); var queued = f.submit();
            assertTrue(f.service.shutdown(Duration.ofSeconds(2), Duration.ZERO).complete());
            assertInstanceOf(SecurityException.class, failure(running)); assertInstanceOf(CancellationException.class, failure(queued));
            f.base.onRegion(callback); assertEquals(0, f.base.lookups.get()); assertThrows(RejectedExecutionException.class, f::submit);
        }
    }

    @Test void uncooperativePolicyRetainsLeaseUntilActualExit() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            byte[] before = f.bytes(); var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onGrant = () -> { entered.countDown(); uninterruptible(release); }; var running = f.submit();
            try {
                await(entered); assertFalse(f.service.shutdown(Duration.ZERO, Duration.ofMillis(20)).complete());
                assertFalse(running.result().toCompletableFuture().isDone());
                assertThrows(IOException.class, () -> PlayerSettlementMigrationService.open(f.base.plugin, directory, "FixturePolicy"));
            } finally { release.countDown(); }
            assertInstanceOf(SecurityException.class, failure(running)); f.unchanged(before);
            assertTrue(f.service.shutdown(Duration.ofSeconds(2), Duration.ZERO).complete());
        }
    }

    @Test void cancellingResultCopyDoesNotCancelMigration() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onGrant = () -> { entered.countDown(); uninterruptible(release); }; var running = f.submit();
            try { await(entered); assertTrue(running.result().toCompletableFuture().cancel(false)); } finally { release.countDown(); }
            assertEquals(success(running), f.store.bindingMigration(ID).orElseThrow());
        }
    }

    private static SettlementBindingMigrationRequest request(SettlementBindingMigrationRequest original, UUID id,
            UUID reviewer, String hash, SettlementAuthorityBinding binding) {
        return new SettlementBindingMigrationRequest(id, original.sagaId(), reviewer, original.expectedRevision(), hash, binding, original.caseReference());
    }
}
