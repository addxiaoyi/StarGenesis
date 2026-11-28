package dev.stargenesis.integrations;

import java.util.Objects;
import java.util.UUID;

/** Explicit adoption of a legacy file's original authorities, never the current provider's defaults. */
public record SettlementBindingMigrationRequest(UUID migrationId, UUID sagaId, UUID reviewer,
                                                long expectedRevision, String sourceSha256,
                                                SettlementAuthorityBinding authorityBinding, String caseReference) {
    public SettlementBindingMigrationRequest {
        Objects.requireNonNull(migrationId, "migrationId");
        Objects.requireNonNull(sagaId, "sagaId");
        Objects.requireNonNull(reviewer, "reviewer");
        Objects.requireNonNull(authorityBinding, "authorityBinding");
        caseReference = SettlementReviewRequest.requireText(caseReference, "migration caseReference");
        if (expectedRevision < 0 || sourceSha256 == null || !sourceSha256.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("Invalid settlement migration revision or source hash");
    }

    public void requireMatches(SettlementBindingMigrationSource source) {
        var trade = source.saga().request();
        if (!sagaId.equals(trade.sagaId()) || expectedRevision != source.saga().revision()
                || !sourceSha256.equals(source.sha256()))
            throw new IllegalArgumentException("Settlement migration source changed");
        if (reviewer.equals(trade.actor()) || reviewer.equals(trade.buyer()) || reviewer.equals(trade.seller()))
            throw new SecurityException("Settlement migration reviewer must be independent of the trade participants");
    }
}
