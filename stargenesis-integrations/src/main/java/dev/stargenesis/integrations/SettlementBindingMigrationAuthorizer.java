package dev.stargenesis.integrations;

/**
 * Trusted migration policy, separate from transaction permits and review permissions.
 * Implementations must authenticate external evidence tying these exact source bytes and complete
 * operations to BOTH original asset authorities and retained idempotency histories. The live provider's
 * declaration, an operator-supplied string or an ordinary review grant is not sufficient evidence.
 * No runtime policy or default permission mapping is supplied by this interface.
 */
@FunctionalInterface
public interface SettlementBindingMigrationAuthorizer {
    Authorization authorize(SettlementBindingMigrationSource source, SettlementBindingMigrationRequest request, long logicalTick);

    /** Verify the original grant against current policy. This is not an atomic storage/permission lease. */
    default boolean verify(SettlementBindingMigrationSource source, SettlementBindingMigrationRequest request,
                           Authorization authorization, long logicalTick) {
        return authorization != null && authorization.equals(authorize(source, request, logicalTick));
    }

    record Authorization(String policyId, String evidenceId) {
        public Authorization {
            policyId = SettlementReviewRequest.requireText(policyId, "migration policyId");
            evidenceId = SettlementReviewRequest.requireText(evidenceId, "migration evidenceId");
        }
    }
}
