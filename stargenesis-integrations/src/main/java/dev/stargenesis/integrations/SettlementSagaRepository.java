package dev.stargenesis.integrations;

import java.util.Optional;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/** Durable implementations enforce initial state, immutable request/permit, legal transitions and atomic revisions. */
public interface SettlementSagaRepository {
    /**
     * Holds the saga's exclusive lock for lookup, external side effects and snapshot replacement together.
     * Durable implementations must coordinate all repository instances and processes that share storage.
     * Nested reads/writes of the same saga are permitted; nesting a different saga must reject rather than deadlock.
     * Older repositories fail closed until they implement this stronger contract.
     */
    default <T> T withExclusiveSaga(UUID sagaId, Supplier<T> action) {
        throw new UnsupportedOperationException("Repository does not support exclusive settlement execution");
    }

    Optional<SettlementSaga> load(UUID sagaId);

    SettlementSaga create(SettlementSaga initial);

    /**
     * Returns the original persisted binding; never infer one from the currently installed provider.
     * Supporting repositories use an empty result for absent or legacy unbound records.
     * Older implementations reject this stronger continuity contract.
     */
    default Optional<SettlementAuthorityBinding> authorityBinding(UUID sagaId) {
        throw new UnsupportedOperationException("Repository does not retain settlement authority bindings");
    }

    /**
     * Atomically creates the initial prepared saga and its immutable authority/history binding.
     * This must not fall back to an unbound create or adopt a binding for an existing legacy record.
     * Subsequent replacements and reviews must preserve the original binding.
     */
    default SettlementSaga createBound(SettlementSaga initial, SettlementAuthorityBinding authorityBinding) {
        throw new UnsupportedOperationException("Repository does not support atomic bound settlement creation");
    }

    /** Reads one validated unbound v1/v2 file and hashes those same bytes; bound records must reject. */
    default Optional<SettlementBindingMigrationSource> bindingMigrationSource(UUID sagaId) {
        throw new UnsupportedOperationException("Repository does not support legacy binding migration sources");
    }

    /** Returns the original migration audit, retained across all later transitions and reviews. */
    default Optional<SettlementBindingMigration> bindingMigration(UUID sagaId) {
        throw new UnsupportedOperationException("Repository does not retain binding migration evidence");
    }

    /**
     * Under the saga lock, compare exact original bytes AND complete snapshot/history, then atomically
     * publish the binding with its audit. Do not change saga state/revision, original permit or reviews.
     * An exact audit retry is idempotent; no rebinding of an already bound record is permitted.
     * As with commitReview, callers are trusted to have enforced their separate authorization policy.
     */
    default SettlementBindingMigration commitBindingMigration(SettlementBindingMigration migration) {
        throw new UnsupportedOperationException("Repository does not support atomic binding migration");
    }

    SettlementSaga replace(SettlementSaga updated, long expectedRevision);

    /** Older repositories reject reconciliation until they can retain its audit evidence atomically. */
    default List<SettlementReview> reviews(UUID sagaId) {
        throw new UnsupportedOperationException("Repository does not support settlement review evidence");
    }

    /** Compare the complete before snapshot, append evidence and publish after in one atomic commit. */
    default SettlementReview commitReview(SettlementReview review) {
        throw new UnsupportedOperationException("Repository does not support atomic settlement review");
    }
}
