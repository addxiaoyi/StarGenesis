package dev.stargenesis.integrations;

import java.util.Objects;
import java.util.UUID;

/** External settlement contract. Implementations must preserve each key across retries and queries. */
public interface SettlementGateway extends SettlementObserver {
    String providerId();

    /**
     * Checks immutable provider-specific terms before preparing a plan or starting its execution.
     * Implementations report invalid input with IllegalArgumentException and keep this check pure;
     * current business authorization and ledger state belong to the actual atomic operation.
     * The default accepts the existing generic plan contract.
     */
    default void validatePlan(SettlementPlan plan) { }

    /**
     * Observes the exact expected effect, including its direction. A receipt for another
     * request under the same key is UNKNOWN, never proof that this step completed.
     * This legacy entry point relies on caller-managed business authorization.
     */
    Observation observe(String idempotencyKey, SettlementTransfer transfer, Operation operation) throws Exception;

    /** Legacy caller-authorized transfer. REJECTED guarantees no transfer occurred; ambiguous results use UNKNOWN. */
    Result transfer(String idempotencyKey, SettlementTransfer transfer) throws Exception;

    /** Legacy caller-authorized inverse of the transfer under its own stable idempotency key. */
    Result compensate(String idempotencyKey, SettlementTransfer transfer) throws Exception;

    /**
     * Identity-aware providers atomically authorize the initiator for APPLY with the transfer
     * and durable receipt, binding the full request to the key. This compatibility default
     * delegates to the legacy transfer and retains its caller-managed authorization contract.
     */
    default Result transfer(UUID initiator, String idempotencyKey, SettlementTransfer transfer) throws Exception {
        Objects.requireNonNull(initiator, "initiator");
        return transfer(idempotencyKey, transfer);
    }

    /**
     * Identity-aware providers atomically authorize the initiator for COMPENSATE with the exact
     * inverse and durable receipt according to their business rules. This compatibility default
     * delegates to the legacy inverse and retains its caller-managed authorization contract.
     */
    default Result compensate(UUID initiator, String idempotencyKey, SettlementTransfer transfer) throws Exception {
        Objects.requireNonNull(initiator, "initiator");
        return compensate(idempotencyKey, transfer);
    }

    /** NOT_APPLIED guarantees that the observed attempt cannot complete later. */
    enum Observation { APPLIED, NOT_APPLIED, UNKNOWN }

    enum Operation { APPLY, COMPENSATE }

    /** RETRY guarantees no completed effect; UNKNOWN may already have changed external state. */
    enum Result { APPLIED, RETRY, REJECTED, UNKNOWN }
}
