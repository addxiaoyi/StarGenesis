package dev.stargenesis.integrations;

import java.io.IOException;
import java.util.Objects;
import java.util.UUID;

import static dev.stargenesis.integrations.SettlementCheckpoint.State;
import static dev.stargenesis.integrations.SettlementGateway.Observation;
import static dev.stargenesis.integrations.SettlementGateway.Operation;

/** Rechecks one exact review cursor without access to external mutation methods. */
public final class SettlementReconciler {
    private final SettlementSagaStore store;
    private final SettlementObserver observer;
    private final String providerId;

    public SettlementReconciler(SettlementSagaStore store, SettlementObserver observer) {
        this.store = Objects.requireNonNull(store, "store");
        this.observer = Objects.requireNonNull(observer, "observer");
        providerId = Objects.requireNonNull(observer.providerId(), "provider ID");
    }

    /**
     * The caller must authorize the operator before calling this method and serialize journal
     * ownership. A stale expected revision is rejected before contacting the provider. The store
     * must atomically reject an invalid successor revision; a provider query may outlive a cursor.
     */
    public synchronized SettlementCheckpoint reconcile(UUID id, long expectedRevision) throws IOException {
        SettlementCheckpoint before = require(id);
        if (expectedRevision < 0 || before.revision() != expectedRevision)
            throw new IllegalArgumentException("Settlement revision changed; inspect the saga again");
        if (!before.plan().providerId().equals(providerId))
            throw new IllegalArgumentException("Settlement plan belongs to another provider");
        if (before.state() != State.APPLY_REVIEW && before.state() != State.COMPENSATION_REVIEW)
            return before;
        if (!providerId.equals(observer.providerId()))
            throw new IllegalStateException("Settlement observer identity changed");

        boolean applying = before.state() == State.APPLY_REVIEW;
        int index = applying ? before.cursor() : before.cursor() - 1;
        String key = applying ? before.plan().applyKey(index)
                : before.plan().compensationKey(index, before.compensationAttempt());
        Observation observation;
        try {
            observation = Objects.requireNonNullElse(observer.observe(before.plan().initiator(), key,
                    before.plan().transfers().get(index), applying ? Operation.APPLY : Operation.COMPENSATE),
                    Observation.UNKNOWN);
        } catch (Exception | LinkageError failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            observation = Observation.UNKNOWN;
        }
        if (!before.equals(require(id)))
            throw new IllegalStateException("Settlement checkpoint changed during provider observation");
        if (!providerId.equals(observer.providerId()))
            throw new IllegalStateException("Settlement observer identity changed");
        if (observation == Observation.UNKNOWN) return before;

        State state;
        int cursor;
        int compensationAttempt = 0;
        if (observation == Observation.APPLIED) {
            cursor = applying ? before.cursor() + 1 : before.cursor() - 1;
            state = applying ? State.APPLYING : cursor == 0 ? State.ABORTED : State.COMPENSATING;
        } else {
            cursor = before.cursor();
            state = applying && cursor == 0 ? State.ABORTED : State.COMPENSATING;
            if (!applying) compensationAttempt = Math.addExact(before.compensationAttempt(), 1);
        }
        SettlementCheckpoint after = new SettlementCheckpoint(before.plan(), state, cursor,
                Math.addExact(before.revision(), 1), "", compensationAttempt);
        store.save(after);
        return after;
    }

    private SettlementCheckpoint require(UUID id) throws IOException {
        return store.find(Objects.requireNonNull(id, "saga ID"))
                .orElseThrow(() -> new IllegalArgumentException("Unknown settlement saga"));
    }
}
