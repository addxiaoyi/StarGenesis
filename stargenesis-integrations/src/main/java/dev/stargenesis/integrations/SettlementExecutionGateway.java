package dev.stargenesis.integrations;

import java.util.UUID;

/**
 * Identity-aware execution contract for an explicitly authorized production provider. Each first
 * effect atomically authorizes the saved initiator for its direction, applies the transfer and
 * records its complete request-bound receipt. Completed retries return that same durable result.
 * Provider business rules define compensation authorization after an initiator loses authority.
 * The provider also enforces the deployment's fixed execution authority at the actual write.
 * Legacy gateway entry points retain their caller-managed authorization contract.
 */
public interface SettlementExecutionGateway extends SettlementGateway {
    @Override Observation observe(UUID initiator, String idempotencyKey, SettlementTransfer transfer,
                                  Operation operation) throws Exception;

    @Override Result transfer(UUID initiator, String idempotencyKey, SettlementTransfer transfer) throws Exception;

    @Override Result compensate(UUID initiator, String idempotencyKey, SettlementTransfer transfer) throws Exception;
}
