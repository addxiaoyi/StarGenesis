package dev.stargenesis.integrations;

/**
 * Optional read-only recovery facet of an IntegrationExtension service. Requires the explicit
 * settlement.observe capability grant and successful adapter verification. The observer runs
 * on the Paper/Folia global scheduler and must perform bounded local receipt queries only.
 * It must not submit, retry, cancel or compensate an external transfer during observation.
 */
public interface SettlementRecoveryExtension extends IntegrationExtension {
    SettlementObserver settlementObserver();
}
