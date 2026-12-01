package dev.stargenesis.integrations;

/**
 * Optional execution facet requiring an explicit settlement.execute grant and successful adapter
 * verification. Calls run on the Paper/Folia global scheduler and complete bounded local ledger
 * work synchronously. A returned result describes the completed invocation; provider withdrawal
 * prevents later invocations while an admitted invocation and its cursor write finish together.
 * The deployment uses one fixed execution authority and serializes ownership of its local journal.
 * Read-only operator recovery independently requires the settlement.observe capability.
 */
public interface SettlementExecutionExtension extends SettlementRecoveryExtension {
    SettlementExecutionGateway settlementGateway();

    @Override default SettlementObserver settlementObserver() { return settlementGateway(); }
}
