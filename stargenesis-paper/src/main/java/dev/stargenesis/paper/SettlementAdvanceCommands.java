package dev.stargenesis.paper;

import dev.stargenesis.integrations.ExtensionGrant;
import dev.stargenesis.integrations.SettlementCheckpoint;
import dev.stargenesis.integrations.SettlementExecutionGateway;
import dev.stargenesis.integrations.SettlementSagaCoordinator;
import dev.stargenesis.integrations.SettlementSagaStore;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

/** Manual execution of one existing persisted plan step on the fixed settlement authority. */
final class SettlementAdvanceCommands {
    static final String PERMISSION = "stargenesis.settlement.advance";

    record Provider(ExtensionGrant grant, SettlementExecutionGateway gateway) {
        Provider {
            if (grant == null || gateway == null || !grant.capabilities().contains("settlement.execute"))
                throw new IllegalArgumentException("An explicit settlement.execute grant is required");
        }
    }

    @FunctionalInterface interface CommitGuard {
        void commit(Provider provider, String expectedProviderId, SettlementRecoveryCommands.CommitAction action)
                throws IOException;
    }

    private final SettlementSagaStore store;

    SettlementAdvanceCommands(SettlementSagaStore store) { this.store = store; }

    void executeAuthorized(String[] args, BooleanSupplier enabled, BooleanSupplier authority,
                           Function<String, Provider> providers, CommitGuard commits, Consumer<String> reply) {
        if (!enabled.getAsBoolean()) {
            reply.accept("Real settlement execution is disabled.");
            return;
        }
        if (!authority.getAsBoolean()) {
            reply.accept("Settlement execution belongs to the configured authority server.");
            return;
        }
        if (args.length != 5 || !args[1].equalsIgnoreCase("advance")) {
            reply.accept("Usage: /genesis settlement advance <saga-uuid> <revision> <extension-id>");
            return;
        }
        try {
            UUID id = UUID.fromString(args[2]);
            if (!id.toString().equalsIgnoreCase(args[2]) || !args[3].matches("0|[1-9][0-9]{0,18}"))
                throw new IllegalArgumentException("Supply a complete saga UUID and a nonnegative revision");
            long revision = Long.parseLong(args[3]);
            SettlementCheckpoint before = store.find(id)
                    .orElseThrow(() -> new IllegalArgumentException("Unknown settlement saga"));
            if (before.revision() != revision)
                throw new IllegalArgumentException("Settlement revision changed; inspect the saga again");
            if (before.state() == SettlementCheckpoint.State.COMMITTED
                    || before.state() == SettlementCheckpoint.State.ABORTED) {
                reply.accept("Settlement is complete; no state changed.");
                return;
            }
            if (before.state() == SettlementCheckpoint.State.APPLY_REVIEW
                    || before.state() == SettlementCheckpoint.State.COMPENSATION_REVIEW) {
                reply.accept("Settlement requires read-only reconciliation before advancing.");
                return;
            }
            Provider provider = providers.apply(args[4]);
            if (provider == null || !provider.grant().id().equals(args[4]))
                throw new IllegalArgumentException("No verified settlement execution provider for that extension");
            SettlementSagaStore guarded = new SettlementSagaStore() {
                @Override public Optional<SettlementCheckpoint> find(UUID saga) throws IOException { return store.find(saga); }
                @Override public List<SettlementCheckpoint> loadAll() throws IOException { return store.loadAll(); }
                @Override public void save(SettlementCheckpoint after) throws IOException {
                    commits.commit(provider, before.plan().providerId(), () -> store.save(after));
                }
            };
            SettlementCheckpoint after = new SettlementSagaCoordinator(guarded, provider.gateway()).advance(id, revision);
            reply.accept("Settlement step finished | saga=" + id + " | state=" + after.state()
                    + " | revision=" + after.revision()
                    + (after.equals(before) ? " | cursor unchanged" : ""));
        } catch (IllegalArgumentException failure) {
            reply.accept(failure instanceof NumberFormatException ? "Invalid settlement revision or UUID." : failure.getMessage());
        } catch (SettlementStorage.CommitUncertainException failure) {
            reply.accept(failure.getMessage());
        } catch (IOException | RuntimeException | LinkageError failure) {
            reply.accept("Settlement advance could not complete; inspect the journal before retrying.");
        }
    }
}
