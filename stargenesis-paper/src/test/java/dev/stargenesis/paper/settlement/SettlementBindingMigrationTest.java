package dev.stargenesis.paper.settlement;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.stargenesis.integrations.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static dev.stargenesis.integrations.IdempotentSettlementPort.Observation.*;
import static dev.stargenesis.integrations.SettlementOperation.Phase.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real files and independent policy fixtures; no actual provider or migration trust root is installed. */
class SettlementBindingMigrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID SAGA = new UUID(0, 7201), BUYER = new UUID(0, 7202),
            SELLER = new UUID(0, 7203), REVIEWER = new UUID(0, 7204), MIGRATION = new UUID(0, 7205);
    private static final SettlementAuthorityBinding BINDING = binding("original");

    @Test void v1MigrationPreservesStateAndSurvivesBothOrdinaryLegs(@TempDir Path directory) throws Exception {
        var fixture = new Fixture(directory);
        byte[] original = Files.readAllBytes(fixture.file);
        var request = fixture.request();
        var migrated = fixture.coordinator().migrate(request, 10);
        assertEquals(fixture.initial, fixture.repository.load(SAGA).orElseThrow());
        assertEquals(hash(original), migrated.source().sha256());
        assertEquals(fixture.initial, migrated.source().saga());
        assertEquals(List.of(), migrated.source().reviews());
        assertEquals(4, JSON.readTree(Files.readAllBytes(fixture.file)).path("schemaVersion").intValue());
        var reopened = new FileSettlementSagaRepository(directory);
        assertEquals(BINDING, reopened.authorityBinding(SAGA).orElseThrow());
        assertEquals(migrated, reopened.bindingMigration(SAGA).orElseThrow());
        assertEquals(BINDING, reopened.inspect(SAGA).orElseThrow().authorityBinding().orElseThrow());
        var paid = reopened.replace(next(fixture.initial, SettlementSaga.State.PAYMENT_APPLIED, ""), 0);
        var complete = reopened.replace(next(paid, SettlementSaga.State.COMPLETED, ""), 1);
        assertEquals(complete, new FileSettlementSagaRepository(directory).load(SAGA).orElseThrow());
        assertEquals(migrated, reopened.bindingMigration(SAGA).orElseThrow());
        assertEquals(fixture.initial.permit(), complete.permit());
    }

    @Test void v2HistoryIsPreservedThroughFreshReviewAndRefund(@TempDir Path directory) throws Exception {
        var fixture = new Fixture(directory);
        var pending = fixture.awaitReview();
        var first = fixture.repository.commitReview(review(pending, 1, 2, UNKNOWN, UNKNOWN, UNKNOWN));
        var request = fixture.request();
        var migrated = fixture.coordinator().migrate(request, 10);
        assertEquals(2, migrated.source().schemaVersion());
        assertEquals(List.of(first), migrated.source().reviews());
        var observations = new ArrayList<SettlementOperation>();
        var port = new IdempotentSettlementPort() {
            @Override public Capability capability() { return new Capability(true, true, "fixture:recovery"); }
            @Override public RecoveryDescriptor recoveryDescriptor() { return new RecoveryDescriptor(capability(), BINDING); }
            @Override public Observation inspect(SettlementOperation operation) {
                observations.add(operation);
                return operation.equals(SettlementOperation.forPhase(fixture.initial.request(), PAYMENT)) ? APPLIED : NOT_APPLIED;
            }
            @Override public Outcome apply(SettlementOperation operation) { throw new AssertionError("Review must not apply assets"); }
        };
        var coordinator = new SettlementReviewCoordinator((saga, input, tick) ->
                new SettlementReviewAuthorizer.Authorization("fixture:review", "fixture:review-grant"), port, fixture.repository);
        var result = coordinator.reconcile(new SettlementReviewRequest(new UUID(1, 2), SAGA, REVIEWER,
                first.after().revision(), "new-review"), 11);
        assertEquals(SettlementSaga.State.COMPENSATION_REQUIRED, result.after().state());
        assertEquals(3, observations.size());
        var refunded = fixture.repository.replace(next(result.after(), SettlementSaga.State.COMPENSATED, "CURRENCY_REFUNDED"),
                result.after().revision());
        var reopened = new FileSettlementSagaRepository(directory);
        assertEquals(refunded, reopened.load(SAGA).orElseThrow());
        assertEquals(List.of(first, result), reopened.reviews(SAGA));
        assertEquals(migrated, reopened.bindingMigration(SAGA).orElseThrow());
        assertEquals(migrated, fixture.coordinator().migrate(request, 12));
    }

    @Test void migratedPaidSagaRecoversWithOriginalAuthorityAndNeverRepeatsPayment(@TempDir Path directory) throws Exception {
        var fixture = new Fixture(directory);
        fixture.repository.replace(next(fixture.initial, SettlementSaga.State.PAYMENT_APPLIED, ""), 0);
        var operations = new ArrayList<SettlementOperation>();
        var reads = new AtomicInteger();
        var currentBinding = new java.util.concurrent.atomic.AtomicReference<>(BINDING);
        var port = new IdempotentSettlementPort() {
            @Override public Capability capability() { return new Capability(true, true, "fixture:recovery"); }
            @Override public RecoveryDescriptor recoveryDescriptor() { return new RecoveryDescriptor(capability(), currentBinding.get()); }
            @Override public Observation inspect(SettlementOperation operation) { reads.incrementAndGet(); return NOT_APPLIED; }
            @Override public Outcome apply(SettlementOperation operation) { operations.add(operation); return Outcome.APPLIED; }
        };
        var authorizer = new SettlementAuthorizer() {
            @Override public SettlementPermit authorize(SettlementRequest request, long tick) { throw new AssertionError("No new permit"); }
            @Override public boolean verify(SettlementRequest request, SettlementPermit permit, long tick) { return false; }
        };
        var coordinator = new SettlementSagaCoordinator(authorizer, port, fixture.repository);
        assertThrows(IllegalStateException.class, () -> coordinator.advance(SAGA, 200));
        assertEquals(0, reads.get());
        var migrated = fixture.coordinator().migrate(fixture.request(), 10);
        currentBinding.set(binding("different-history"));
        var replacement = new SettlementSagaCoordinator(authorizer, port, fixture.repository);
        assertThrows(IllegalStateException.class, () -> replacement.advance(SAGA, 200));
        assertEquals(0, reads.get());
        currentBinding.set(BINDING);
        assertEquals(SettlementSaga.State.COMPENSATION_REQUIRED, coordinator.advance(SAGA, 200).state());
        assertEquals(SettlementSaga.State.COMPENSATED, coordinator.advance(SAGA, 201).state());
        assertEquals(List.of(SettlementOperation.forPhase(fixture.initial.request(), COMPENSATION)), operations);
        assertEquals(2, reads.get());
        assertEquals(migrated, new FileSettlementSagaRepository(directory).bindingMigration(SAGA).orElseThrow());
    }

    @Test void fixedLegacyGoldenFileCanBeExplicitlyMigratedWithoutChangingItsTrade(@TempDir Path directory) throws Exception {
        byte[] original;
        try (var input = getClass().getResourceAsStream("/settlement-v1-paid.json")) {
            assertNotNull(input); original = input.readAllBytes();
        }
        assertEquals("98d09f245dbf71f198d86fe18291ecb872711a7c23122bbe4ac45a9d1426c7e5", hash(original));
        UUID id = new UUID(0, 1103);
        Path file = directory.resolve(id + ".settlement.json");
        Files.write(file, original);
        var repository = new FileSettlementSagaRepository(directory);
        var before = repository.load(id).orElseThrow();
        var request = new SettlementBindingMigrationRequest(MIGRATION, id, REVIEWER, before.revision(), hash(original), BINDING, "legacy-golden");
        var coordinator = new SettlementBindingMigrationCoordinator((source, input, tick) -> grant("fixture:golden-source"), repository);
        var audit = coordinator.migrate(request, 10);
        assertEquals(before, repository.load(id).orElseThrow());
        assertEquals(before, audit.source().saga());
        assertEquals(hash(original), audit.source().sha256());
        assertEquals(audit, new FileSettlementSagaRepository(directory).bindingMigration(id).orElseThrow());
    }

    @Test void terminalLegacyMigrationCannotReopenTheTransaction(@TempDir Path directory) throws Exception {
        var fixture = new Fixture(directory);
        var paid = fixture.repository.replace(next(fixture.initial, SettlementSaga.State.PAYMENT_APPLIED, ""), 0);
        var complete = fixture.repository.replace(next(paid, SettlementSaga.State.COMPLETED, ""), 1);
        var audit = fixture.coordinator().migrate(fixture.request(), 10);
        assertEquals(complete, audit.source().saga());
        byte[] committed = Files.readAllBytes(fixture.file);
        assertThrows(IllegalArgumentException.class,
                () -> fixture.repository.replace(next(complete, SettlementSaga.State.COMPENSATION_REQUIRED, ""), complete.revision()));
        assertArrayEquals(committed, Files.readAllBytes(fixture.file));
        assertEquals(complete, new FileSettlementSagaRepository(directory).load(SAGA).orElseThrow());
    }

    @Test void repeatedRequestRequiresCurrentPolicyAndReturnsOriginalAuditWithoutRewriting(@TempDir Path directory) throws Exception {
        var fixture = new Fixture(directory);
        var request = fixture.request();
        var migrated = fixture.coordinator().migrate(request, 10);
        fixture.repository.replace(next(fixture.initial, SettlementSaga.State.FAILED, "PAYMENT_REJECTED"), 0);
        byte[] committed = Files.readAllBytes(fixture.file);
        fixture.grant = grant("fresh-authorization");
        assertEquals(migrated, fixture.coordinator().migrate(request, 100));
        assertArrayEquals(committed, Files.readAllBytes(fixture.file));
        fixture.allowed = false;
        assertThrows(SecurityException.class, () -> fixture.coordinator().migrate(request, 101));
        assertArrayEquals(committed, Files.readAllBytes(fixture.file));
        assertEquals(migrated.authorization(), fixture.repository.bindingMigration(SAGA).orElseThrow().authorization());
    }

    @Test void existingMigrationCannotBeRelabeledOrRebound(@TempDir Path directory) throws Exception {
        var fixture = new Fixture(directory);
        var request = fixture.request();
        fixture.coordinator().migrate(request, 10);
        byte[] committed = Files.readAllBytes(fixture.file);
        int calls = fixture.authorizations;
        for (var changed : List.of(
                request(new UUID(0, 7290), REVIEWER, request.expectedRevision(), request.sourceSha256(), BINDING, "case"),
                request(MIGRATION, new UUID(0, 7291), request.expectedRevision(), request.sourceSha256(), BINDING, "case"),
                request(MIGRATION, REVIEWER, request.expectedRevision(), request.sourceSha256(), binding("replacement"), "case"),
                request(MIGRATION, REVIEWER, request.expectedRevision(), request.sourceSha256(), BINDING, "different-case"))) {
            assertThrows(IllegalStateException.class, () -> fixture.coordinator().migrate(changed, 11));
        }
        assertEquals(calls, fixture.authorizations);
        assertArrayEquals(committed, Files.readAllBytes(fixture.file));
        assertThrows(FileSettlementSagaRepository.SagaStorageException.class, () -> fixture.repository.bindingMigrationSource(SAGA));
    }

    @Test void exactOriginalBytesIncludeWhitespaceAndStaleHashIsRejectedBeforePolicy(@TempDir Path directory) throws Exception {
        var fixture = new Fixture(directory);
        var request = fixture.request();
        Files.writeString(fixture.file, Files.readString(fixture.file) + "\n");
        byte[] changed = Files.readAllBytes(fixture.file);
        assertThrows(IllegalArgumentException.class, () -> fixture.coordinator().migrate(request, 10));
        assertEquals(0, fixture.authorizations);
        assertArrayEquals(changed, Files.readAllBytes(fixture.file));
        var fresh = fixture.request();
        assertNotEquals(request.sourceSha256(), fresh.sourceSha256());
        assertEquals(hash(changed), fixture.coordinator().migrate(fresh, 10).source().sha256());
    }

    @Test void staleRevisionMissingSagaAndParticipantReviewersCannotAuthorize(@TempDir Path directory) throws Exception {
        var fixture = new Fixture(directory);
        var source = fixture.source();
        assertThrows(IllegalArgumentException.class, () -> fixture.coordinator().migrate(
                request(MIGRATION, REVIEWER, 1, source.sha256(), BINDING, "case"), 10));
        for (UUID participant : List.of(BUYER, SELLER))
            assertThrows(SecurityException.class, () -> fixture.coordinator().migrate(
                    request(MIGRATION, participant, 0, source.sha256(), BINDING, "case"), 10));
        var missing = new SettlementBindingMigrationRequest(MIGRATION, new UUID(0, 9999), REVIEWER, 0,
                source.sha256(), BINDING, "case");
        assertThrows(IllegalArgumentException.class, () -> fixture.coordinator().migrate(missing, 10));
        assertEquals(0, fixture.authorizations);
        assertTrue(fixture.repository.authorityBinding(SAGA).isEmpty());
    }

    @Test void denialNullExceptionAndLinkageFailureLeaveOriginalFile(@TempDir Path directory) throws Exception {
        var fixture = new Fixture(directory);
        byte[] original = Files.readAllBytes(fixture.file);
        var request = fixture.request();
        for (int mode = 0; mode < 5; mode++) {
            int failure = mode;
            var policy = new SettlementBindingMigrationAuthorizer() {
                @Override public Authorization authorize(SettlementBindingMigrationSource source, SettlementBindingMigrationRequest input, long tick) {
                    return switch (failure) {
                        case 0 -> null;
                        case 1 -> throw new SecurityException("denied");
                        case 2 -> throw new NoClassDefFoundError("policy");
                        default -> grant("allowed");
                    };
                }
                @Override public boolean verify(SettlementBindingMigrationSource source, SettlementBindingMigrationRequest input,
                                                Authorization authorization, long tick) {
                    if (failure == 4) throw new NoClassDefFoundError("verification");
                    return false;
                }
            };
            var coordinator = new SettlementBindingMigrationCoordinator(policy, fixture.repository);
            assertThrows(SecurityException.class, () -> coordinator.migrate(request, 10));
            assertArrayEquals(original, Files.readAllBytes(fixture.file));
            assertTrue(fixture.repository.bindingMigration(SAGA).isEmpty());
        }
    }

    @Test void changedAuthorizationEvidenceFailsDefaultReverification(@TempDir Path directory) throws Exception {
        var fixture = new Fixture(directory);
        var calls = new AtomicInteger();
        var coordinator = new SettlementBindingMigrationCoordinator((source, input, tick) -> grant("grant-" + calls.incrementAndGet()),
                fixture.repository);
        var request = fixture.request();
        byte[] original = Files.readAllBytes(fixture.file);
        assertThrows(SecurityException.class, () -> coordinator.migrate(request, 10));
        assertEquals(2, calls.get());
        assertArrayEquals(original, Files.readAllBytes(fixture.file));
    }

    @Test void sourceChangedDuringApprovalIsRecheckedBeforePublication(@TempDir Path directory) throws Exception {
        var fixture = new Fixture(directory);
        var request = fixture.request();
        byte[] changed = (Files.readString(fixture.file) + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        fixture.beforeVerify = () -> {
            try { Files.write(fixture.file, changed); }
            catch (java.io.IOException failure) { throw new AssertionError(failure); }
        };
        assertThrows(FileSettlementSagaRepository.SagaStorageException.class, () -> fixture.coordinator().migrate(request, 10));
        assertArrayEquals(changed, Files.readAllBytes(fixture.file));
        assertTrue(fixture.repository.authorityBinding(SAGA).isEmpty());
    }

    @Test void sourceSnapshotCannotBeForgedByRetainingOnlyItsByteHash(@TempDir Path directory) throws Exception {
        var fixture = new Fixture(directory);
        var source = fixture.source();
        var altered = new SettlementSaga(1, fixture.initial.request(), fixture.initial.permit(), SettlementSaga.State.FAILED, 0, "forged");
        var fake = new SettlementBindingMigrationSource(1, source.sha256(), altered, List.of());
        var audit = new SettlementBindingMigration(1, fixture.request(), fake, grant("fixture"), 10);
        byte[] original = Files.readAllBytes(fixture.file);
        assertThrows(FileSettlementSagaRepository.SagaStorageException.class, () -> fixture.repository.commitBindingMigration(audit));
        assertArrayEquals(original, Files.readAllBytes(fixture.file));
    }

    @Test void concurrentDifferentBindingsCommitExactlyOneAudit(@TempDir Path directory) throws Exception {
        var fixture = new Fixture(directory);
        var source = fixture.source();
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var results = new ArrayList<java.util.concurrent.Future<SettlementBindingMigration>>();
            for (int index = 0; index < 2; index++) {
                int serial = index;
                results.add(executor.submit(() -> {
                    var repository = new FileSettlementSagaRepository(directory);
                    var coordinator = new SettlementBindingMigrationCoordinator((observed, input, tick) -> grant("fixture"), repository);
                    var request = request(new UUID(3, serial), REVIEWER, 0, source.sha256(), binding("authority-" + serial), "case");
                    ready.countDown();
                    if (!start.await(15, TimeUnit.SECONDS)) throw new AssertionError("Start timed out");
                    try { return coordinator.migrate(request, 10); }
                    catch (IllegalStateException conflict) { return null; }
                }));
            }
            assertTrue(ready.await(15, TimeUnit.SECONDS)); start.countDown();
            var committed = new ArrayList<SettlementBindingMigration>();
            for (var result : results) {
                var audit = result.get(15, TimeUnit.SECONDS);
                if (audit != null) committed.add(audit);
            }
            assertEquals(1, committed.size());
            var reopened = new FileSettlementSagaRepository(directory);
            assertEquals(committed.getFirst(), reopened.bindingMigration(SAGA).orElseThrow());
            assertEquals(committed.getFirst().request().authorityBinding(), reopened.authorityBinding(SAGA).orElseThrow());
            assertEquals(fixture.initial, reopened.load(SAGA).orElseThrow());
        } finally { start.countDown(); executor.shutdownNow(); }
    }

    @Test void failedAtomicPublicationLeavesLegacyFileAndAllowsRetry(@TempDir Path directory) throws Exception {
        var fixture = new Fixture(directory);
        var request = fixture.request();
        byte[] original = Files.readAllBytes(fixture.file);
        var temporary = directory.resolve(SAGA + ".settlement.json.tmp");
        Files.createDirectory(temporary);
        assertThrows(FileSettlementSagaRepository.SagaStorageException.class, () -> fixture.coordinator().migrate(request, 10));
        assertArrayEquals(original, Files.readAllBytes(fixture.file));
        assertTrue(new FileSettlementSagaRepository(directory).authorityBinding(SAGA).isEmpty());
        Files.delete(temporary);
        assertEquals(request, fixture.coordinator().migrate(request, 11).request());
    }

    @Test void exceptionAfterCommittedWriteCanRetryWithoutReplacingOriginalAudit(@TempDir Path directory) throws Exception {
        var fixture = new Fixture(directory);
        var fail = new AtomicBoolean(true);
        var repository = (SettlementSagaRepository) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{SettlementSagaRepository.class}, (proxy, method, args) -> {
                    Object result;
                    try { result = method.invoke(fixture.repository, args); }
                    catch (InvocationTargetException failure) { throw failure.getCause(); }
                    if (method.getName().equals("commitBindingMigration") && fail.getAndSet(false))
                        throw new IllegalStateException("fixture lost response after commit");
                    return result;
                });
        var coordinator = new SettlementBindingMigrationCoordinator(fixture, repository);
        var request = fixture.request();
        assertThrows(IllegalStateException.class, () -> coordinator.migrate(request, 10));
        byte[] committed = Files.readAllBytes(fixture.file);
        var saved = new FileSettlementSagaRepository(directory).bindingMigration(SAGA).orElseThrow();
        assertEquals(saved, coordinator.migrate(request, 11));
        assertEquals(10, saved.logicalTick());
        assertArrayEquals(committed, Files.readAllBytes(fixture.file));
    }

    @Test void migrationAuditNeverTruncatesHistoryToFitTheByteBudget(@TempDir Path directory) throws Exception {
        var fixture = new Fixture(directory, true);
        var pending = fixture.awaitReview();
        for (int index = 1; Files.size(fixture.file) < 34 * 1024; index++) {
            assertTrue(index <= SettlementReview.MAX_REVIEWS);
            pending = fixture.repository.commitReview(review(pending, index, index + 1, UNKNOWN, UNKNOWN, UNKNOWN)).after();
        }
        var source = fixture.source();
        var request = fixture.request();
        byte[] original = Files.readAllBytes(fixture.file);
        var failure = assertThrows(FileSettlementSagaRepository.SagaStorageException.class,
                () -> fixture.coordinator().migrate(request, 100));
        assertTrue(failure.getCause().getMessage().contains("64 KiB"));
        assertArrayEquals(original, Files.readAllBytes(fixture.file));
        assertEquals(source.reviews(), fixture.repository.reviews(SAGA));
        assertTrue(fixture.repository.authorityBinding(SAGA).isEmpty());
    }

    @Test void hashAndSnapshotComeFromOneBoundedRead(@TempDir Path directory) throws Exception {
        var fixture = new Fixture(directory);
        byte[] original = Files.readAllBytes(fixture.file);
        var reads = new AtomicInteger();
        var reader = new FileSettlementSagaRepository(directory, file -> {
            reads.incrementAndGet();
            byte[] observed = FileSettlementSagaRepository.readSnapshot(file);
            Files.writeString(file, Files.readString(file) + "\n");
            return observed;
        });
        var source = reader.bindingMigrationSource(SAGA).orElseThrow();
        assertEquals(1, reads.get());
        assertEquals(hash(original), source.sha256());
        assertEquals(fixture.initial, source.saga());
        var request = request(MIGRATION, REVIEWER, 0, source.sha256(), BINDING, "case");
        var audit = new SettlementBindingMigration(1, request, source, grant("fixture"), 10);
        assertThrows(FileSettlementSagaRepository.SagaStorageException.class, () -> fixture.repository.commitBindingMigration(audit));
    }

    @Test void nativeBoundRecordRejectsMigrationBeforeAuthorization(@TempDir Path directory) throws Exception {
        var repository = new FileSettlementSagaRepository(directory);
        var initial = initial(false);
        repository.createBound(initial, BINDING);
        var coordinator = new SettlementBindingMigrationCoordinator((source, input, tick) -> {
            throw new AssertionError("Bound trades cannot acquire migration authorization");
        }, repository);
        var request = request(MIGRATION, REVIEWER, 0, "0".repeat(64), BINDING, "case");
        assertThrows(FileSettlementSagaRepository.SagaStorageException.class, () -> coordinator.migrate(request, 10));
        assertEquals(3, JSON.readTree(Files.readAllBytes(directory.resolve(SAGA + ".settlement.json"))).path("schemaVersion").intValue());
    }

    @Test void repositoryAuditRetryIsExactAndDoesNotReissueEvidence(@TempDir Path directory) throws Exception {
        var fixture = new Fixture(directory);
        var audit = fixture.coordinator().migrate(fixture.request(), 10);
        byte[] committed = Files.readAllBytes(fixture.file);
        assertEquals(audit, fixture.repository.commitBindingMigration(audit));
        var changed = new SettlementBindingMigration(1, audit.request(), audit.source(), grant("replacement"), 10);
        assertThrows(FileSettlementSagaRepository.SagaStorageException.class, () -> fixture.repository.commitBindingMigration(changed));
        assertArrayEquals(committed, Files.readAllBytes(fixture.file));
    }

    @Test void malformedOrInconsistentMigrationEnvelopeIsRejectedWithoutRepair(@TempDir Path directory) throws Exception {
        var fixture = new Fixture(directory);
        var pending = fixture.awaitReview();
        fixture.repository.commitReview(review(pending, 1, 2, UNKNOWN, UNKNOWN, UNKNOWN));
        fixture.coordinator().migrate(fixture.request(), 10);
        byte[] committed = Files.readAllBytes(fixture.file);
        List<Consumer<ObjectNode>> corruptions = List.of(
                root -> root.remove("migration"),
                root -> root.putNull("migration"),
                root -> root.put("reviewCount", 0),
                root -> object(root, "authorityBinding", "credits").put("assetAuthorityId", "different"),
                root -> object(root, "migration", "request", "authorityBinding", "item").put("idempotencyHistoryId", 12),
                root -> object(root, "migration", "request").put("caseReference", true),
                root -> object(root, "migration", "authorization").put("evidenceId", 123),
                root -> object(root, "migration", "source").put("schemaVersion", 3),
                root -> object(root, "migration", "source").put("sha256", "1".repeat(64)),
                root -> object(root, "migration", "source").withArray("reviews").removeAll(),
                root -> object(root, "migration", "source", "saga").put("revision", 0),
                root -> object(root, "migration", "source", "saga", "permit").put("evidenceId", "forged"),
                root -> object(root, "migration").put("logicalTick", 1),
                root -> object(root, "saga").put("revision", 100),
                root -> object(root, "migration").put("unexpected", true));
        for (var corrupt : corruptions) {
            ObjectNode root = (ObjectNode) JSON.readTree(committed);
            corrupt.accept(root);
            byte[] altered = JSON.writeValueAsBytes(root);
            Files.write(fixture.file, altered);
            var reopened = new FileSettlementSagaRepository(directory);
            assertThrows(FileSettlementSagaRepository.SagaStorageException.class, () -> reopened.load(SAGA));
            assertThrows(FileSettlementSagaRepository.SagaStorageException.class, () -> reopened.bindingMigration(SAGA));
            assertArrayEquals(altered, Files.readAllBytes(fixture.file));
        }
        Files.write(fixture.file, committed);
        assertTrue(fixture.repository.bindingMigration(SAGA).isPresent());
    }

    @Test void migrationClockRejectsOlderHistoryBeforePolicyAndCannotAdmitAnOlderReview(@TempDir Path directory) throws Exception {
        var fixture = new Fixture(directory);
        var pending = fixture.awaitReview();
        var first = fixture.repository.commitReview(review(pending, 1, 20, UNKNOWN, UNKNOWN, UNKNOWN));
        var request = fixture.request();
        assertThrows(IllegalArgumentException.class, () -> fixture.coordinator().migrate(request, 19));
        assertEquals(0, fixture.authorizations);
        fixture.coordinator().migrate(request, 30);
        byte[] committed = Files.readAllBytes(fixture.file);
        var tooEarly = review(first.after(), 2, 21, UNKNOWN, UNKNOWN, UNKNOWN);
        assertThrows(IllegalArgumentException.class, () -> fixture.repository.commitReview(tooEarly));
        assertArrayEquals(committed, Files.readAllBytes(fixture.file));
        assertNotNull(fixture.repository.commitReview(review(first.after(), 2, 30, UNKNOWN, UNKNOWN, UNKNOWN)));
    }

    @Test void legacyRepositoriesAndMalformedRequestsDoNotGainAnImplicitMigrationPath() {
        var old = new SettlementSagaRepository() {
            @Override public Optional<SettlementSaga> load(UUID id) { throw new AssertionError(); }
            @Override public SettlementSaga create(SettlementSaga initial) { throw new AssertionError(); }
            @Override public SettlementSaga replace(SettlementSaga updated, long revision) { throw new AssertionError(); }
        };
        var request = request(MIGRATION, REVIEWER, 0, "0".repeat(64), BINDING, "case");
        var coordinator = new SettlementBindingMigrationCoordinator((source, input, tick) -> { throw new AssertionError(); }, old);
        assertThrows(UnsupportedOperationException.class, () -> coordinator.migrate(request, 0));
        assertThrows(UnsupportedOperationException.class, () -> old.bindingMigration(SAGA));
        assertThrows(UnsupportedOperationException.class, () -> old.bindingMigrationSource(SAGA));
        assertThrows(IllegalArgumentException.class, () -> coordinator.migrate(request, -1));
        assertThrows(IllegalArgumentException.class, () -> request(MIGRATION, REVIEWER, -1, "0".repeat(64), BINDING, "case"));
        for (String invalid : List.of("", "A".repeat(64), "0".repeat(63), "0".repeat(65)))
            assertThrows(IllegalArgumentException.class, () -> request(MIGRATION, REVIEWER, 0, invalid, BINDING, "case"));
        assertThrows(IllegalArgumentException.class, () -> request(MIGRATION, REVIEWER, 0, "0".repeat(64), BINDING, "bad\ncase"));
        assertThrows(IllegalArgumentException.class, () -> new SettlementBindingMigrationSource(3, "0".repeat(64), initial(false), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new SettlementBindingMigrationSource(2, "0".repeat(64), initial(false), List.of()));
    }

    private static ObjectNode object(ObjectNode root, String... fields) {
        for (String field : fields) root = (ObjectNode) root.path(field);
        return root;
    }

    private static SettlementBindingMigrationRequest request(UUID migrationId, UUID reviewer, long revision, String hash,
                                                              SettlementAuthorityBinding binding, String reference) {
        return new SettlementBindingMigrationRequest(migrationId, SAGA, reviewer, revision, hash, binding, reference);
    }

    private static SettlementSaga initial(boolean large) {
        var request = new SettlementRequest(SAGA, BUYER, BUYER, SELLER, 25, "test:ore", 2, 100);
        String evidence = large ? "\u0002".repeat(1024) : "fixture:original";
        var permit = new SettlementPermit(evidence, evidence, BUYER, BUYER, SELLER, SettlementRequestCodec.hash(request), 0, 100);
        return new SettlementSaga(1, request, permit, SettlementSaga.State.PREPARED, 0, "");
    }

    private static SettlementSaga next(SettlementSaga before, SettlementSaga.State state, String reason) {
        return new SettlementSaga(1, before.request(), before.permit(), state, before.revision() + 1, reason);
    }

    private static SettlementAuthorityBinding binding(String suffix) {
        return new SettlementAuthorityBinding(new SettlementAuthorityBinding.AuthorityDomain("credits:" + suffix, "credits-history:" + suffix),
                new SettlementAuthorityBinding.AuthorityDomain("items:" + suffix, "item-history:" + suffix));
    }

    private static SettlementBindingMigrationAuthorizer.Authorization grant(String evidence) {
        return new SettlementBindingMigrationAuthorizer.Authorization("fixture:migration-policy", evidence);
    }

    private static SettlementReview review(SettlementSaga before, int serial, long tick,
                                            IdempotentSettlementPort.Observation payment, IdempotentSettlementPort.Observation delivery,
                                            IdempotentSettlementPort.Observation refund) {
        var observations = new EnumMap<SettlementOperation.Phase, IdempotentSettlementPort.Observation>(SettlementOperation.Phase.class);
        observations.put(PAYMENT, payment); observations.put(DELIVERY, delivery); observations.put(COMPENSATION, refund);
        var state = SettlementReview.resolution(observations, Set.of());
        var request = new SettlementReviewRequest(new UUID(1, serial), SAGA, REVIEWER, before.revision(), "case-" + serial);
        return new SettlementReview(1, request, new SettlementReviewAuthorizer.Authorization("fixture:review", "fixture:grant"),
                "fixture:provider", tick, before, Set.of(), observations, next(before, state, SettlementReview.reasonFor(state)));
    }

    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static final class Fixture implements SettlementBindingMigrationAuthorizer {
        final FileSettlementSagaRepository repository;
        final Path file;
        final SettlementSaga initial;
        Authorization grant = grant("fixture:migration-evidence");
        boolean allowed = true;
        int authorizations;
        Runnable beforeVerify = () -> {};

        Fixture(Path directory) throws Exception { this(directory, false); }
        Fixture(Path directory, boolean large) throws Exception {
            repository = new FileSettlementSagaRepository(directory);
            initial = initial(large);
            repository.create(initial);
            file = directory.resolve(SAGA + ".settlement.json");
        }
        SettlementBindingMigrationSource source() { return repository.bindingMigrationSource(SAGA).orElseThrow(); }
        SettlementBindingMigrationRequest request() {
            var source = source();
            return SettlementBindingMigrationTest.request(MIGRATION, REVIEWER, source.saga().revision(), source.sha256(), BINDING, "case");
        }
        SettlementSaga awaitReview() { return repository.replace(next(initial, SettlementSaga.State.MANUAL_REVIEW, "EXTERNAL_OUTCOME_UNKNOWN"), 0); }
        SettlementBindingMigrationCoordinator coordinator() { return new SettlementBindingMigrationCoordinator(this, repository); }
        @Override public Authorization authorize(SettlementBindingMigrationSource source, SettlementBindingMigrationRequest request, long tick) {
            authorizations++;
            request.requireMatches(source);
            assertEquals(BINDING, request.authorityBinding());
            if (!allowed) throw new SecurityException("fixture revoked");
            return grant;
        }
        @Override public boolean verify(SettlementBindingMigrationSource source, SettlementBindingMigrationRequest request, Authorization authorization, long tick) {
            beforeVerify.run();
            return allowed && grant.equals(authorization);
        }
    }
}
