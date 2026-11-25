package dev.stargenesis.integrations;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static dev.stargenesis.integrations.SettlementCheckpoint.State.*;
import static dev.stargenesis.integrations.SettlementGateway.Observation.*;
import static org.junit.jupiter.api.Assertions.*;

class SettlementReconcilerTest {
    private static final SettlementPlan PLAN = new SettlementPlan(new UUID(0, 51), new UUID(0, 52), "provider",
            List.of(new SettlementTransfer("buyer", "escrow", "ore", 12),
                    new SettlementTransfer("escrow", "seller", "ore", 12)));

    @Test void allKnownReviewOutcomesUseTheExactPersistedKeyAndDirection() throws Exception {
        for (boolean applying : List.of(true, false)) {
            for (int index : List.of(0, 1)) {
                for (var observation : List.of(APPLIED, NOT_APPLIED)) {
                    var state = applying ? APPLY_REVIEW : COMPENSATION_REVIEW;
                    int cursor = applying ? index : index + 1;
                    Store store = new Store(new SettlementCheckpoint(PLAN, state, cursor, 10, "pending"));
                    int[] calls = {0};
                    SettlementObserver observer = observer((key, transfer, operation) -> {
                        assertEquals(applying ? PLAN.applyKey(index) : PLAN.compensationKey(index), key);
                        assertEquals(PLAN.transfers().get(index), transfer);
                        assertEquals(applying ? SettlementGateway.Operation.APPLY : SettlementGateway.Operation.COMPENSATE, operation);
                        calls[0]++;
                        return observation;
                    });
                    SettlementCheckpoint result = new SettlementReconciler(store, observer).reconcile(PLAN.id(), 10);
                    int expectedCursor = observation == APPLIED ? (applying ? cursor + 1 : cursor - 1) : cursor;
                    var expectedState = applying && observation == APPLIED ? APPLYING
                            : expectedCursor == 0 ? ABORTED : COMPENSATING;
                    assertEquals(new SettlementCheckpoint(PLAN, expectedState, expectedCursor, 11, ""), result);
                    assertEquals(1, calls[0]);
                    assertEquals(1, store.saves);
                }
            }
        }
    }

    @Test void unknownNullAndFailedQueriesPreserveTheReviewByteForByte() throws Exception {
        for (int mode = 0; mode < 4; mode++) {
            Store store = new Store(review());
            int queryMode = mode;
            SettlementObserver observer = observer((key, transfer, operation) -> {
                if (queryMode == 2) throw new IOException("unavailable");
                if (queryMode == 3) throw new NoClassDefFoundError("removed provider");
                return queryMode == 0 ? UNKNOWN : null;
            });
            assertEquals(review(), new SettlementReconciler(store, observer).reconcile(PLAN.id(), 2));
            assertEquals(0, store.saves);
        }
    }

    @Test void staleRevisionWrongProviderAndUnknownSagaNeverContactTheProvider() {
        Store store = new Store(review());
        var reconciler = new SettlementReconciler(store, observer((key, transfer, operation) -> {
            throw new AssertionError("Unexpected provider query");
        }));
        assertThrows(IllegalArgumentException.class, () -> reconciler.reconcile(PLAN.id(), 1));
        assertThrows(IllegalArgumentException.class, () -> reconciler.reconcile(PLAN.id(), -1));
        assertThrows(IllegalArgumentException.class, () -> reconciler.reconcile(new UUID(0, 99), 2));
        store.value = new SettlementCheckpoint(new SettlementPlan(PLAN.id(), PLAN.initiator(), "other", PLAN.transfers()),
                APPLY_REVIEW, 0, 2, "pending");
        assertThrows(IllegalArgumentException.class, () -> reconciler.reconcile(PLAN.id(), 2));
        assertEquals(0, store.saves);
    }

    @Test void providerIdentityDriftBeforeOrDuringQueryNeverUpdatesTheJournal() {
        for (boolean during : List.of(false, true)) {
            Store store = new Store(review());
            String[] provider = {"provider"};
            SettlementObserver observer = new SettlementObserver() {
                @Override public String providerId() { return provider[0]; }
                @Override public SettlementGateway.Observation observe(String key, SettlementTransfer transfer,
                                                                         SettlementGateway.Operation operation) {
                    assertTrue(during);
                    provider[0] = "other";
                    return APPLIED;
                }
            };
            var reconciler = new SettlementReconciler(store, observer);
            if (!during) provider[0] = "other";
            assertThrows(IllegalStateException.class, () -> reconciler.reconcile(PLAN.id(), 2));
            assertEquals(0, store.saves);
        }
    }

    @Test void checkpointChangeDuringObservationRejectsEvenAnAppliedReceipt() {
        Store store = new Store(review());
        SettlementObserver observer = observer((key, transfer, operation) -> {
            store.value = new SettlementCheckpoint(PLAN, APPLY_REVIEW, 0, 3, "changed");
            return APPLIED;
        });
        assertThrows(IllegalStateException.class,
                () -> new SettlementReconciler(store, observer).reconcile(PLAN.id(), 2));
        assertEquals(3, store.value.revision());
        assertEquals(0, store.saves);
    }

    @Test void checkpointWriteFailureCanBeRetriedAfterReconstruction() throws Exception {
        Store store = new Store(review());
        SettlementObserver observer = observer((key, transfer, operation) -> APPLIED);
        store.failSave = true;
        assertThrows(IOException.class, () -> new SettlementReconciler(store, observer).reconcile(PLAN.id(), 2));
        assertEquals(review(), store.value);
        store.failSave = false;
        assertEquals(1, new SettlementReconciler(store, observer).reconcile(PLAN.id(), 2).cursor());
        assertThrows(IllegalArgumentException.class, () -> new SettlementReconciler(store, observer).reconcile(PLAN.id(), 2));
    }

    @Test void nonReviewStatesDoNotQueryOrAdvance() throws Exception {
        for (var checkpoint : List.of(new SettlementCheckpoint(PLAN, PREPARED, 0, 0, ""),
                new SettlementCheckpoint(PLAN, APPLYING, 0, 1, ""),
                new SettlementCheckpoint(PLAN, COMPENSATING, 1, 4, ""),
                new SettlementCheckpoint(PLAN, COMMITTED, 2, 4, ""),
                new SettlementCheckpoint(PLAN, ABORTED, 0, 6, ""))) {
            Store store = new Store(checkpoint);
            var reconciler = new SettlementReconciler(store, observer((key, transfer, operation) -> {
                throw new AssertionError("Unexpected provider query");
            }));
            assertEquals(checkpoint, reconciler.reconcile(PLAN.id(), checkpoint.revision()));
            assertEquals(0, store.saves);
        }
    }

    @Test void interruptedQueriesPreserveTheInterruptAndReviewState() throws Exception {
        Store store = new Store(review());
        try {
            var reconciler = new SettlementReconciler(store, observer((key, transfer, operation) -> {
                throw new InterruptedException("shutdown");
            }));
            assertEquals(review(), reconciler.reconcile(PLAN.id(), 2));
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(0, store.saves);
        } finally { Thread.interrupted(); }
    }

    private static SettlementCheckpoint review() { return new SettlementCheckpoint(PLAN, APPLY_REVIEW, 0, 2, "pending"); }

    @FunctionalInterface private interface Query {
        SettlementGateway.Observation query(String key, SettlementTransfer transfer, SettlementGateway.Operation operation) throws Exception;
    }
    private static SettlementObserver observer(Query query) {
        return new SettlementObserver() {
            @Override public String providerId() { return "provider"; }
            @Override public SettlementGateway.Observation observe(String key, SettlementTransfer transfer,
                    SettlementGateway.Operation operation) throws Exception { return query.query(key, transfer, operation); }
        };
    }
    private static final class Store implements SettlementSagaStore {
        private SettlementCheckpoint value;
        private int saves;
        private boolean failSave;
        private Store(SettlementCheckpoint value) { this.value = value; }
        @Override public Optional<SettlementCheckpoint> find(UUID id) {
            return value.plan().id().equals(id) ? Optional.of(value) : Optional.empty();
        }
        @Override public List<SettlementCheckpoint> loadAll() { return List.of(value); }
        @Override public void save(SettlementCheckpoint value) throws IOException {
            if (failSave) throw new IOException("injected write failure");
            this.value = value;
            saves++;
        }
    }
}
