package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import static dev.stargenesis.paper.settlement.SettlementDiagnosticFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class SettlementReviewAuthorizationLifecycleTest {
    @TempDir Path directory;

    @Test void revocationDuringEachQueryStopsFurtherReadsAndPreservesTheFile() throws Exception {
        for (int query = 1; query <= 3; query++) {
            var fixture = new Fixture(directory.resolve("query-" + query));
            int revokeAfter = query;
            fixture.port.afterQuery = () -> {
                if (fixture.port.queries.size() == revokeAfter) fixture.authorizer.mode = Mode.DENIED;
            };
            assertThrows(SecurityException.class, () -> fixture.review().reconcile(fixture.request, 200));
            assertEquals(query, fixture.port.queries.size());
            fixture.assertUnchanged();
        }
    }

    @Test void policyOrEvidenceReplacementDuringQueryCannotMixAuthorizations() throws Exception {
        for (boolean policy : List.of(false, true)) {
            var fixture = new Fixture(directory.resolve("replacement-" + policy));
            fixture.port.afterQuery = () -> fixture.authorizer.evidence = new SettlementReviewAuthorizer.Authorization(
                    policy ? "new-policy" : "fixture-policy", policy ? "fixture-evidence" : "new-evidence");
            assertThrows(SecurityException.class, () -> fixture.review().reconcile(fixture.request, 200));
            assertEquals(1, fixture.port.queries.size());
            fixture.assertUnchanged();
        }
    }

    @Test void nullExceptionAndUnloadedAuthorizerAfterQueryCannotPublish() throws Exception {
        for (var mode : List.of(Mode.NULL, Mode.EXCEPTION, Mode.LINKAGE)) {
            var fixture = new Fixture(directory.resolve(mode.name()));
            fixture.port.afterQuery = () -> fixture.authorizer.mode = mode;
            assertThrows(SecurityException.class, () -> fixture.review().reconcile(fixture.request, 200));
            assertEquals(1, fixture.port.queries.size());
            fixture.assertUnchanged();
        }
    }

    @Test void withdrawalDuringFinalBindingReadCannotCommitTheReview() throws Exception {
        var fixture = new Fixture(directory);
        var repository = new ForwardingRepository(fixture.store) {
            @Override public Optional<SettlementAuthorityBinding> authorityBinding(UUID id) {
                if (fixture.port.queries.size() == 3) fixture.authorizer.mode = Mode.DENIED;
                return super.authorityBinding(id);
            }
        };
        var coordinator = new SettlementReviewCoordinator(fixture.authorizer, fixture.port, repository);
        assertThrows(SecurityException.class, () -> coordinator.reconcile(fixture.request, 200));
        assertEquals(3, fixture.port.queries.size());
        fixture.assertUnchanged();
    }

    @Test void restoredAuthorizationRetriesTheSameIdWithFreshObservationsAndOneCommit() throws Exception {
        var fixture = new Fixture(directory);
        fixture.port.afterQuery = () -> fixture.authorizer.mode = Mode.DENIED;
        assertThrows(SecurityException.class, () -> fixture.review().reconcile(fixture.request, 200));
        fixture.assertUnchanged();
        fixture.authorizer.mode = Mode.ALLOWED;
        fixture.authorizer.evidence = new SettlementReviewAuthorizer.Authorization("restored-policy", "restored-evidence");
        fixture.port.afterQuery = () -> { };
        var reopened = new FileSettlementSagaRepository(directory);
        var review = new SettlementReviewCoordinator(fixture.authorizer, fixture.port, reopened).reconcile(fixture.request, 201);
        assertEquals(SettlementSaga.State.FAILED, review.after().state());
        assertEquals(fixture.authorizer.evidence, review.authorization());
        assertEquals(List.of(review), reopened.reviews(ID));
        assertEquals(4, fixture.port.queries.size());
        byte[] committed = Files.readAllBytes(fixture.file());
        fixture.port.available = false;
        assertEquals(review, fixture.review().reconcile(fixture.request, 202));
        assertArrayEquals(committed, Files.readAllBytes(fixture.file()));
        assertEquals(4, fixture.port.queries.size());
    }

    @Test void cachedReviewRetryChecksCurrentGrantWithoutRewritingRecordedEvidence() throws Exception {
        var fixture = new Fixture(directory);
        var review = fixture.review().reconcile(fixture.request, 200);
        byte[] committed = Files.readAllBytes(fixture.file());
        fixture.authorizer.afterAuthorization = () -> fixture.authorizer.mode = Mode.DENIED;
        assertThrows(SecurityException.class, () -> fixture.review().reconcile(fixture.request, 201));
        assertArrayEquals(committed, Files.readAllBytes(fixture.file()));
        fixture.authorizer.afterAuthorization = () -> { };
        fixture.authorizer.mode = Mode.ALLOWED;
        fixture.authorizer.evidence = new SettlementReviewAuthorizer.Authorization("current-policy", "current-evidence");
        assertEquals(review, fixture.review().reconcile(fixture.request, 202));
        assertNotEquals(fixture.authorizer.evidence, review.authorization());
        assertArrayEquals(committed, Files.readAllBytes(fixture.file()));
        assertEquals(3, fixture.port.queries.size());
    }

    @Test void failedProviderResponseCannotHideAnAuthorizationRevocation() throws Exception {
        for (var mode : List.of(Mode.NULL, Mode.EXCEPTION, Mode.LINKAGE)) {
            var fixture = new Fixture(directory.resolve(mode.name()));
            fixture.port.failure = mode;
            fixture.port.afterQuery = () -> fixture.authorizer.mode = Mode.DENIED;
            assertThrows(SecurityException.class, () -> fixture.review().reconcile(fixture.request, 200));
            assertEquals(1, fixture.port.queries.size());
            fixture.assertUnchanged();
        }
    }

    @Test void staleGrantReturnedByInitialAuthorizationCannotStartProviderQueries() throws Exception {
        var fixture = new Fixture(directory);
        fixture.authorizer.afterAuthorization = () -> fixture.authorizer.mode = Mode.DENIED;
        assertThrows(SecurityException.class, () -> fixture.review().reconcile(fixture.request, 200));
        assertTrue(fixture.port.queries.isEmpty());
        fixture.assertUnchanged();
    }

    @Test void successfulReviewRetainsTheOriginalGrantAndAllThreeResults() throws Exception {
        var fixture = new Fixture(directory);
        var review = fixture.review().reconcile(fixture.request, 200);
        assertEquals(fixture.authorizer.evidence, review.authorization());
        assertEquals(List.of(SettlementOperation.Phase.values()), fixture.port.queries);
        assertEquals(SettlementSaga.State.FAILED, review.after().state());
        assertEquals(List.of(review), new FileSettlementSagaRepository(directory).reviews(ID));
        assertEquals(Optional.of(BINDING), fixture.store.authorityBinding(ID));
    }

    @Test void capabilityCallbackRevocationIsCheckedBeforeTheFirstAssetQuery() throws Exception {
        var fixture = new Fixture(directory);
        boolean[] authorized = {false};
        fixture.authorizer.afterAuthorization = () -> authorized[0] = true;
        var repository = new ForwardingRepository(fixture.store) {
            @Override public Optional<SettlementAuthorityBinding> authorityBinding(UUID id) {
                var binding = super.authorityBinding(id);
                if (authorized[0]) fixture.port.onDescriptor = () -> fixture.authorizer.mode = Mode.DENIED;
                return binding;
            }
        };
        var coordinator = new SettlementReviewCoordinator(fixture.authorizer, fixture.port, repository);
        assertThrows(SecurityException.class, () -> coordinator.reconcile(fixture.request, 200));
        assertTrue(fixture.port.queries.isEmpty(), "Capability callbacks cannot leave the next asset query using an old grant");
        fixture.assertUnchanged();
    }

    @Test void explicitReceiptVerifierDoesNotMintAdditionalAuthorizations() throws Exception {
        var fixture = new Fixture(directory);
        var issued = new java.util.concurrent.atomic.AtomicInteger();
        var checked = new java.util.concurrent.atomic.AtomicInteger();
        var authorizer = new SettlementReviewAuthorizer() {
            @Override public Authorization authorize(SettlementSaga saga, SettlementReviewRequest request, long tick) {
                return new Authorization("receipt-policy", "receipt-" + issued.incrementAndGet());
            }
            @Override public boolean verify(SettlementSaga saga, SettlementReviewRequest request, Authorization evidence, long tick) {
                checked.incrementAndGet();
                return evidence.equals(new Authorization("receipt-policy", "receipt-" + issued.get()));
            }
        };
        var coordinator = new SettlementReviewCoordinator(authorizer, fixture.port, fixture.store);
        var review = coordinator.reconcile(fixture.request, 200);
        assertEquals(1, issued.get());
        assertTrue(checked.get() >= 2, "The original grant must be checked during the operation");
        assertEquals("receipt-1", review.authorization().evidenceId());
        assertEquals(review, coordinator.reconcile(fixture.request, 201));
        assertEquals(2, issued.get());
        assertEquals(List.of(review), fixture.store.reviews(ID));
        assertEquals(3, fixture.port.queries.size());
    }

    @Test void explicitVerifierDenialPreventsQueriesAndCommit() throws Exception {
        var fixture = new Fixture(directory);
        var authorizer = new SettlementReviewAuthorizer() {
            @Override public Authorization authorize(SettlementSaga saga, SettlementReviewRequest request, long tick) {
                return fixture.authorizer.authorize(saga, request, tick);
            }
            @Override public boolean verify(SettlementSaga saga, SettlementReviewRequest request, Authorization evidence, long tick) { return false; }
        };
        assertThrows(SecurityException.class, () -> new SettlementReviewCoordinator(authorizer, fixture.port, fixture.store)
                .reconcile(fixture.request, 200));
        assertTrue(fixture.port.queries.isEmpty());
        fixture.assertUnchanged();
    }

    @Test void verifierExceptionsCannotBecomeUnresolvedReviewRecords() throws Exception {
        for (boolean linkage : List.of(false, true)) {
            var fixture = new Fixture(directory.resolve("verifier-" + linkage));
            var authorizer = new SettlementReviewAuthorizer() {
                @Override public Authorization authorize(SettlementSaga saga, SettlementReviewRequest request, long tick) {
                    return fixture.authorizer.authorize(saga, request, tick);
                }
                @Override public boolean verify(SettlementSaga saga, SettlementReviewRequest request, Authorization evidence, long tick) {
                    if (linkage) throw new NoClassDefFoundError("Verifier unloaded");
                    throw new IllegalStateException("Verifier unavailable");
                }
            };
            assertThrows(SecurityException.class, () -> new SettlementReviewCoordinator(authorizer, fixture.port, fixture.store)
                    .reconcile(fixture.request, 200));
            assertTrue(fixture.port.queries.isEmpty());
            fixture.assertUnchanged();
        }
    }

    private enum Mode { ALLOWED, DENIED, NULL, EXCEPTION, LINKAGE }

    private static final class Authorizer implements SettlementReviewAuthorizer {
        private Mode mode = Mode.ALLOWED;
        private Authorization evidence = new Authorization("fixture-policy", "fixture-evidence");
        private Runnable afterAuthorization = () -> { };
        @Override public Authorization authorize(SettlementSaga saga, SettlementReviewRequest request, long tick) {
            assertEquals(REVIEWER, request.reviewer());
            assertEquals(request.expectedRevision(), saga.revision());
            var result = switch (mode) {
                case ALLOWED -> evidence;
                case DENIED -> throw new SecurityException("Revoked");
                case NULL -> null;
                case EXCEPTION -> throw new IllegalStateException("Policy unavailable");
                case LINKAGE -> throw new NoClassDefFoundError("Policy unloaded");
            };
            afterAuthorization.run();
            return result;
        }
    }

    private static final class Port implements IdempotentSettlementPort {
        private final List<SettlementOperation.Phase> queries = new ArrayList<>();
        private Runnable afterQuery = () -> { };
        private Runnable onDescriptor = () -> { };
        private boolean available = true;
        private Mode failure = Mode.ALLOWED;
        @Override public Capability capability() { return new Capability(available, available, "fixture-provider"); }
        @Override public RecoveryDescriptor recoveryDescriptor() {
            onDescriptor.run();
            return new RecoveryDescriptor(capability(), BINDING);
        }
        @Override public Observation inspect(SettlementOperation operation) {
            var phase = java.util.Arrays.stream(SettlementOperation.Phase.values())
                    .filter(value -> SettlementOperation.forPhase(initial().request(), value).equals(operation)).findFirst().orElseThrow();
            queries.add(phase);
            afterQuery.run();
            return switch (failure) {
                case NULL -> null;
                case EXCEPTION -> throw new IllegalStateException("Query failed");
                case LINKAGE -> throw new NoClassDefFoundError("Provider unloaded");
                default -> Observation.NOT_APPLIED;
            };
        }
        @Override public Outcome apply(SettlementOperation operation) { throw new AssertionError("Review must never apply assets"); }
    }

    private static final class Fixture {
        private final Path directory;
        private final FileSettlementSagaRepository store;
        private final Authorizer authorizer = new Authorizer();
        private final Port port = new Port();
        private final SettlementSaga before;
        private final SettlementReviewRequest request;
        private final byte[] original;
        private Fixture(Path directory) throws Exception {
            this.directory = directory;
            store = new FileSettlementSagaRepository(directory);
            var initial = initial();
            store.createBound(initial, BINDING);
            before = new SettlementSaga(1, initial.request(), initial.permit(), SettlementSaga.State.MANUAL_REVIEW, 1, "EXTERNAL_OUTCOME_UNKNOWN");
            store.replace(before, 0);
            request = new SettlementReviewRequest(new UUID(0, 9901), ID, REVIEWER, 1, "case-authorization");
            original = Files.readAllBytes(file());
        }
        private Path file() { return directory.resolve(ID + ".settlement.json"); }
        private SettlementReviewCoordinator review() { return new SettlementReviewCoordinator(authorizer, port, store); }
        private void assertUnchanged() throws Exception {
            assertArrayEquals(original, Files.readAllBytes(file()));
            var reopened = new FileSettlementSagaRepository(directory);
            assertEquals(before, reopened.load(ID).orElseThrow());
            assertTrue(reopened.reviews(ID).isEmpty());
            assertEquals(Optional.of(BINDING), reopened.authorityBinding(ID));
        }
    }

    private static class ForwardingRepository implements SettlementSagaRepository {
        private final SettlementSagaRepository delegate;
        private ForwardingRepository(SettlementSagaRepository delegate) { this.delegate = delegate; }
        @Override public <T> T withExclusiveSaga(UUID id, Supplier<T> action) { return delegate.withExclusiveSaga(id, action); }
        @Override public Optional<SettlementSaga> load(UUID id) { return delegate.load(id); }
        @Override public SettlementSaga create(SettlementSaga saga) { return delegate.create(saga); }
        @Override public Optional<SettlementAuthorityBinding> authorityBinding(UUID id) { return delegate.authorityBinding(id); }
        @Override public SettlementSaga replace(SettlementSaga saga, long revision) { return delegate.replace(saga, revision); }
        @Override public List<SettlementReview> reviews(UUID id) { return delegate.reviews(id); }
        @Override public SettlementReview commitReview(SettlementReview review) { return delegate.commitReview(review); }
    }
}
