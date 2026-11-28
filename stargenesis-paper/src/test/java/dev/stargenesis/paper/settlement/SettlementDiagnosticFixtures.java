package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.stargenesis.integrations.IdempotentSettlementPort.Observation.UNKNOWN;
import static dev.stargenesis.integrations.SettlementOperation.Phase.*;

final class SettlementDiagnosticFixtures {
    static final UUID ID = new UUID(0, 7901), BUYER = new UUID(0, 7902),
            SELLER = new UUID(0, 7903), REVIEWER = new UUID(0, 7904);
    static final SettlementAuthorityBinding BINDING = new SettlementAuthorityBinding(
            new SettlementAuthorityBinding.AuthorityDomain("fixture:credits", "fixture:credits-history"),
            new SettlementAuthorityBinding.AuthorityDomain("fixture:items", "fixture:items-history"));

    static SettlementSaga initial() {
        var request = new SettlementRequest(ID, BUYER, BUYER, SELLER, 25, "test:ore", 3, 100);
        var permit = new SettlementPermit("fixture-policy", "private-permit-evidence", BUYER, BUYER, SELLER,
                SettlementRequestCodec.hash(request), 1, 100);
        return new SettlementSaga(1, request, permit, SettlementSaga.State.PREPARED, 0, "");
    }

    static void seed(FileSettlementSagaRepository store, boolean bound, int count) {
        var initial = initial();
        if (bound) store.createBound(initial, BINDING);
        else store.create(initial);
        if (count == 0) return;
        var manual = new SettlementSaga(1, initial.request(), initial.permit(), SettlementSaga.State.MANUAL_REVIEW,
                1, "EXTERNAL_OUTCOME_UNKNOWN");
        store.replace(manual, 0);
        for (int i = 0; i < count; i++) store.commitReview(nextReview(store.load(ID).orElseThrow(), store.reviews(ID), i));
    }

    static SettlementReview nextReview(SettlementSaga before, List<SettlementReview> history, int index) {
        var after = new SettlementSaga(1, before.request(), before.permit(), SettlementSaga.State.MANUAL_REVIEW,
                before.revision() + 1, "REVIEW_UNRESOLVED");
        return new SettlementReview(1, new SettlementReviewRequest(new UUID(1, index), ID, REVIEWER,
                before.revision(), "case-" + index), new SettlementReviewAuthorizer.Authorization("fixture-policy", "fixture-review-" + index),
                "fixture-provider-evidence", 200 + index, before, SettlementReview.previouslyApplied(before, history),
                Map.of(PAYMENT, UNKNOWN, DELIVERY, UNKNOWN, COMPENSATION, UNKNOWN), after);
    }

    static SettlementBindingMigration migrate(FileSettlementSagaRepository store, String display) {
        var source = store.bindingMigrationSource(ID).orElseThrow();
        var request = new SettlementBindingMigrationRequest(new UUID(2, 0), ID, REVIEWER, source.saga().revision(),
                source.sha256(), BINDING, display);
        return new SettlementBindingMigrationCoordinator((observed, input, tick) ->
                new SettlementBindingMigrationAuthorizer.Authorization(display, display), store).migrate(request, 300);
    }
}
