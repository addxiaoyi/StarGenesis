package dev.stargenesis.integrations;

/**
 * Read-only, bounded provider receipt lookup. Implementations must honor their documented
 * owner-thread boundary. NOT_APPLIED proves that no previous attempt can complete later;
 * unavailable, missing or conflicting evidence is UNKNOWN. The provider identity is stable.
 */
public interface SettlementObserver {
    String providerId();

    SettlementGateway.Observation observe(String idempotencyKey, SettlementTransfer transfer,
                                          SettlementGateway.Operation operation) throws Exception;
}
