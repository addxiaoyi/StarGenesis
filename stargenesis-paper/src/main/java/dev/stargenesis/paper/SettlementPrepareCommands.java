package dev.stargenesis.paper;

import dev.stargenesis.integrations.SettlementCheckpoint;
import dev.stargenesis.integrations.SettlementPlan;
import dev.stargenesis.integrations.SettlementSagaCoordinator;
import dev.stargenesis.integrations.SettlementSagaStore;
import dev.stargenesis.integrations.SettlementTransfer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

/** Persists a player's own finite settlement plan before any external effect is admitted. */
final class SettlementPrepareCommands {
    static final String PERMISSION = "stargenesis.settlement.prepare";
    static final String USAGE = "Usage: /genesis settlement prepare <saga-uuid> <extension-id>"
            + " <source-account> <target-account> <asset-id> <amount> [<source-account> <target-account> <asset-id> <amount> ...]";

    private final SettlementSagaStore store;

    SettlementPrepareCommands(SettlementSagaStore store) { this.store = store; }

    void executeAuthorized(UUID initiator, String[] args, BooleanSupplier enabled, BooleanSupplier authority,
                           Function<String, SettlementAdvanceCommands.Provider> providers,
                           SettlementAdvanceCommands.CommitGuard commits, Consumer<String> reply) {
        if (!enabled.getAsBoolean()) {
            reply.accept("Real settlement execution is disabled.");
            return;
        }
        if (!authority.getAsBoolean()) {
            reply.accept("Settlement preparation belongs to the configured authority server.");
            return;
        }
        if (args.length < 8 || args.length > 4 + 4 * SettlementPlan.MAX_TRANSFERS
                || (args.length - 4) % 4 != 0 || !args[1].equalsIgnoreCase("prepare")) {
            reply.accept(USAGE);
            return;
        }
        try {
            UUID id = UUID.fromString(args[2]);
            if (!id.toString().equalsIgnoreCase(args[2]))
                throw new IllegalArgumentException("Supply a complete saga UUID");
            List<SettlementTransfer> transfers = new ArrayList<>((args.length - 4) / 4);
            for (int index = 4; index < args.length; index += 4)
                transfers.add(new SettlementTransfer(args[index], args[index + 1], args[index + 2],
                        Long.parseLong(args[index + 3])));
            SettlementAdvanceCommands.Provider provider = providers.apply(args[3]);
            if (provider == null || !provider.grant().id().equals(args[3]))
                throw new IllegalArgumentException("Select a verified settlement execution provider for that extension");
            SettlementPlan plan = new SettlementPlan(id, initiator, provider.gateway().providerId(), transfers);
            SettlementSagaStore guarded = new SettlementSagaStore() {
                @Override public Optional<SettlementCheckpoint> find(UUID saga) throws IOException { return store.find(saga); }
                @Override public List<SettlementCheckpoint> loadAll() throws IOException { return store.loadAll(); }
                @Override public void save(SettlementCheckpoint checkpoint) throws IOException {
                    commits.commit(provider, plan.providerId(), () -> store.save(checkpoint));
                }
            };
            SettlementCheckpoint checkpoint = new SettlementSagaCoordinator(guarded, provider.gateway()).begin(plan);
            reply.accept("Settlement plan ready | saga=" + id + " | initiator=" + initiator
                    + " | transfers=" + plan.transfers().size() + " | state=" + checkpoint.state()
                    + " | revision=" + checkpoint.revision());
        } catch (NumberFormatException failure) {
            reply.accept("Supply a whole-number amount within 1.." + SettlementTransfer.MAX_AMOUNT + ".");
        } catch (IllegalArgumentException failure) {
            reply.accept(failure.getMessage());
        } catch (SettlementStorage.CommitUncertainException failure) {
            reply.accept(failure.getMessage());
        } catch (IOException | RuntimeException | LinkageError failure) {
            reply.accept("Settlement preparation requires journal inspection before retrying the same saga UUID.");
        }
    }
}
