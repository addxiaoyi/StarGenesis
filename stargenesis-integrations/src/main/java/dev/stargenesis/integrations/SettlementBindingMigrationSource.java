package dev.stargenesis.integrations;

import java.util.List;
import java.util.Objects;

/** One validated legacy envelope and the SHA-256 of its exact original bytes, including whitespace. */
public record SettlementBindingMigrationSource(int schemaVersion, String sha256, SettlementSaga saga,
                                               List<SettlementReview> reviews) {
    public SettlementBindingMigrationSource {
        Objects.requireNonNull(saga, "saga");
        reviews = List.copyOf(reviews);
        if (sha256 == null || !sha256.matches("[0-9a-f]{64}") || reviews.size() > SettlementReview.MAX_REVIEWS
                || schemaVersion != 1 && schemaVersion != 2 || (schemaVersion == 1) != reviews.isEmpty())
            throw new IllegalArgumentException("Invalid legacy settlement migration source");
    }
}
