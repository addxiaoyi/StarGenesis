package dev.stargenesis.integrations;

/**
 * Explicitly installed transaction authority for a live execution host. Player command permission
 * does not grant seller consent, land access or inventory ownership. No implementation is supplied.
 * All methods run on the settlement worker: marshal any world access to its owning region yourself.
 * Verification must validate the original permit, complete request, both participants and current
 * deployment policy. The time domain must survive restarts and match persisted permit/request ticks;
 * neither a player-supplied value nor a server-uptime counter is a suitable clock.
 */
public interface SettlementExecutionPolicy extends SettlementAuthorizer {
    long currentTick();
}
