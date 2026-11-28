package dev.stargenesis.integrations;

/**
 * Explicitly installed authority for a migration command host, with a durable audit time domain.
 * Implementations authenticate the exact legacy bytes, complete operations and both original asset
 * authorities/history domains. Player permission and the live provider's declaration cannot do this.
 * Methods run on a background worker; marshal world access to its owning region when needed.
 * currentTick must use the same restart-stable domain as persisted review/migration audit ticks.
 * authorize receives the audit start tick; verify receives fresh current time and must validate the
 * original grant against current policy. No default implementation or trust evidence is supplied.
 */
public interface SettlementBindingMigrationPolicy extends SettlementBindingMigrationAuthorizer {
    long currentTick();
}
