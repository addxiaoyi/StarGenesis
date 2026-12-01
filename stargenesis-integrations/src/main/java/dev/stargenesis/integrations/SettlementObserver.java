package dev.stargenesis.integrations;

import java.util.Objects;
import java.util.UUID;

/**
 * Read-only, bounded provider receipt lookup. Implementations must honor their documented
 * owner-thread boundary. NOT_APPLIED proves that no previous attempt can complete later;
 * unavailable, missing or conflicting evidence is UNKNOWN. The provider identity is stable.
 */
public interface SettlementObserver {
    String providerId();

    /** Legacy lookup contract: the caller supplies the required business authorization. */
    SettlementGateway.Observation observe(String idempotencyKey, SettlementTransfer transfer,
                                          SettlementGateway.Operation operation) throws Exception;

    /**
     * Looks up the expected initiator and operation as well as the transfer. Identity-aware
     * implementations bind all of these fields to the receipt. This compatibility default
     * delegates to the legacy lookup and retains its caller-managed authorization contract.
     */
    default SettlementGateway.Observation observe(UUID initiator, String idempotencyKey,
                                                  SettlementTransfer transfer,
                                                  SettlementGateway.Operation operation) throws Exception {
        Objects.requireNonNull(initiator, "initiator");
        Objects.requireNonNull(operation, "operation");
        return observe(idempotencyKey, transfer, operation);
    }
}
