package dev.stargenesis.integrations;

/** Trusted operator-policy adapter. There is no default authorization or player permission mapping. */
@FunctionalInterface
public interface SettlementReviewAuthorizer {
    /** Reject unauthorized requests; returned evidence must bind this operator, case, saga and revision. */
    Authorization authorize(SettlementSaga saga, SettlementReviewRequest request, long logicalTick);

    /**
     * Revalidate this exact grant against current operator policy; never trust its presence alone.
     * The default requires stable authorization evidence for identical inputs. Adapters issuing
     * one-time receipts must override this method to verify the original receipt without issuing another.
     * This boundary check is not an atomic permission lease over provider calls or storage commits.
     */
    default boolean verify(SettlementSaga saga, SettlementReviewRequest request, Authorization authorization, long logicalTick) {
        return authorization != null && authorization.equals(authorize(saga, request, logicalTick));
    }

    record Authorization(String policyId, String evidenceId) {
        public Authorization {
            policyId = SettlementReviewRequest.requireText(policyId, "review policyId");
            evidenceId = SettlementReviewRequest.requireText(evidenceId, "review authorization evidenceId");
        }
    }
}
