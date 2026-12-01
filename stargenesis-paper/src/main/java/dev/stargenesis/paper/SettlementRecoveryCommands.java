package dev.stargenesis.paper;

import dev.stargenesis.integrations.ExtensionGrant;
import dev.stargenesis.integrations.SettlementCheckpoint;
import dev.stargenesis.integrations.SettlementObserver;
import dev.stargenesis.integrations.SettlementReconciler;
import dev.stargenesis.integrations.SettlementSagaStore;
import net.kyori.adventure.text.Component;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

/** Permission-checked read-only reconciliation; storage and provider dispatch are supplied by the host. */
final class SettlementRecoveryCommands {
    static final String PERMISSION = "stargenesis.settlement.reconcile";
    record Provider(ExtensionGrant grant, SettlementObserver observer) {
        Provider {
            if (grant == null || observer == null || !grant.capabilities().contains("settlement.observe"))
                throw new IllegalArgumentException("An explicit settlement.observe grant is required");
        }
    }
    @FunctionalInterface interface CommitAction { void run() throws IOException; }
    @FunctionalInterface interface CommitGuard {
        void commit(Provider provider, String expectedProviderId, CommitAction action) throws IOException;
    }
    private final SettlementSagaStore store;
    private final SettlementRecoveryAuditStore audit;
    private final Function<String, Provider> providers;

    SettlementRecoveryCommands(SettlementSagaStore store, SettlementRecoveryAuditStore audit,
                               Function<String, Provider> providers) {
        this.store = store;
        this.audit = audit;
        this.providers = providers;
    }

    void execute(CommandSender sender, String[] args) {
        if (!sender.hasPermission(PERMISSION)) {
            message(sender, "StarGenesis: permission denied (" + PERMISSION + ")");
            return;
        }
        String reviewer;
        if (sender instanceof Player player) reviewer = player.getUniqueId().toString();
        else if (sender instanceof ConsoleCommandSender) reviewer = "CONSOLE";
        else {
            message(sender, "Settlement reconciliation requires a player or server console identity.");
            return;
        }
        executeAuthorized(reviewer, args, providers, directCommit(() -> sender.hasPermission(PERMISSION)),
                text -> message(sender, text));
    }

    static CommitGuard directCommit(BooleanSupplier authorized) {
        return (provider, expectedProviderId, action) -> {
            if (!authorized.getAsBoolean() || !expectedProviderId.equals(provider.observer().providerId())
                    || !authorized.getAsBoolean())
                throw new IllegalStateException("Settlement commit authorization ended");
            action.run();
        };
    }

    /** Host rechecks permission and provider identity at commit admission, then preserves decision-before-cursor ordering. */
    void executeAuthorized(String reviewer, String[] args, Function<String, Provider> selectedProviders,
                           CommitGuard commits, Consumer<String> reply) {
        if (args.length != 5 || !args[1].equalsIgnoreCase("reconcile")) {
            reply.accept("Usage: /genesis settlement reconcile <saga-uuid> <revision> <extension-id>");
            return;
        }
        UUID[] receipt = {null};
        try {
            UUID id = UUID.fromString(args[2]);
            if (!id.toString().equalsIgnoreCase(args[2]) || !args[3].matches("0|[1-9][0-9]{0,18}"))
                throw new IllegalArgumentException("Supply a complete saga UUID and a nonnegative revision");
            long revision = Long.parseLong(args[3]);
            SettlementCheckpoint before = store.find(id)
                    .orElseThrow(() -> new IllegalArgumentException("Unknown settlement saga"));
            if (before.revision() != revision)
                throw new IllegalArgumentException("Settlement revision changed; inspect the saga again");
            if (before.state() != SettlementCheckpoint.State.APPLY_REVIEW
                    && before.state() != SettlementCheckpoint.State.COMPENSATION_REVIEW) {
                reply.accept("Settlement is not awaiting provider review; no state changed.");
                return;
            }
            audit.requireCapacity();
            Provider provider = selectedProviders.apply(args[4]);
            if (provider == null || !provider.grant().id().equals(args[4]))
                throw new IllegalArgumentException("No verified settlement observer for that extension");
            SettlementSagaStore audited = new SettlementSagaStore() {
                @Override public Optional<SettlementCheckpoint> find(UUID saga) throws IOException { return store.find(saga); }
                @Override public List<SettlementCheckpoint> loadAll() throws IOException { return store.loadAll(); }
                @Override public void save(SettlementCheckpoint after) throws IOException {
                    commits.commit(provider, before.plan().providerId(), () -> {
                        receipt[0] = audit.record(reviewer, provider.grant(), before, after);
                        store.save(after);
                    });
                }
            };
            SettlementCheckpoint after = new SettlementReconciler(audited, provider.observer()).reconcile(id, revision);
            if (after.equals(before)) reply.accept("Provider evidence remains UNKNOWN; no state changed.");
            else reply.accept("Settlement reconciled | saga=" + id + " | state=" + after.state()
                    + " | revision=" + after.revision() + " | decision=" + receipt[0]
                    + (after.compensationAttempt() == 0 ? "" : " | compensation-attempt=" + after.compensationAttempt())
                    + " | external-transfers=0");
        } catch (IllegalArgumentException failure) {
            reply.accept(failure instanceof NumberFormatException ? "Invalid settlement revision or UUID." : failure.getMessage());
        } catch (SettlementStorage.CommitUncertainException failure) {
            reply.accept(failure.getMessage() + (receipt[0] == null ? "" : " Decision=" + receipt[0]));
        } catch (IOException | RuntimeException | LinkageError failure) {
            reply.accept("Settlement reconciliation could not complete; inspect the journal before retrying."
                    + (receipt[0] == null ? "" : " Decision=" + receipt[0]));
        }
    }

    private static void message(CommandSender sender, String text) { sender.sendMessage(Component.text(text)); }
}
