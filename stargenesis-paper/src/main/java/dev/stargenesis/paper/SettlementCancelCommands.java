package dev.stargenesis.paper;

import dev.stargenesis.integrations.SettlementCheckpoint;
import dev.stargenesis.integrations.SettlementSagaStore;

import java.io.IOException;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Lets the original initiating player withdraw a plan while its external execution is still unstarted. */
final class SettlementCancelCommands {
    static final String PERMISSION = "stargenesis.settlement.cancel";
    static final String USAGE = "Usage: /genesis settlement cancel <saga-uuid> <revision>";

    @FunctionalInterface interface CommitGuard {
        void commit(SettlementRecoveryCommands.CommitAction action) throws IOException;
    }

    private final SettlementSagaStore store;

    SettlementCancelCommands(SettlementSagaStore store) { this.store = store; }

    void executeAuthorized(UUID initiator, String[] args, BooleanSupplier authority,
                           CommitGuard commits, Consumer<String> reply) {
        if (!authority.getAsBoolean()) {
            reply.accept("Settlement cancellation belongs to the configured authority server.");
            return;
        }
        if (args.length != 4 || !args[1].equalsIgnoreCase("cancel")) {
            reply.accept(USAGE);
            return;
        }
        try {
            UUID id = UUID.fromString(args[2]);
            if (!id.toString().equalsIgnoreCase(args[2]) || !args[3].matches("0|[1-9][0-9]{0,18}"))
                throw new IllegalArgumentException("Supply a complete saga UUID and a nonnegative revision");
            long revision = Long.parseLong(args[3]);
            SettlementCheckpoint before = store.find(id)
                    .orElseThrow(() -> new IllegalArgumentException("Inspect the settlement journal for a known saga UUID"));
            if (!before.plan().initiator().equals(initiator))
                throw new IllegalArgumentException("Cancellation requires the original initiating player");
            if (before.revision() != revision)
                throw new IllegalArgumentException("Settlement revision changed; inspect the saga again");
            if (before.state() != SettlementCheckpoint.State.PREPARED) {
                reply.accept("Cancellation applies to PREPARED plans | state=" + before.state()
                        + " | revision=" + before.revision());
                return;
            }
            SettlementCheckpoint after = new SettlementCheckpoint(before.plan(), SettlementCheckpoint.State.ABORTED,
                    0, Math.addExact(before.revision(), 1), "Cancelled before execution by " + initiator);
            commits.commit(() -> store.save(after));
            reply.accept("Settlement plan cancelled | saga=" + id + " | state=" + after.state()
                    + " | revision=" + after.revision());
        } catch (IllegalArgumentException failure) {
            reply.accept(failure instanceof NumberFormatException ? "Supply a complete saga UUID and a nonnegative revision."
                    : failure.getMessage());
        } catch (SettlementStorage.CommitUncertainException failure) {
            reply.accept(failure.getMessage());
        } catch (IOException | RuntimeException | LinkageError failure) {
            reply.accept("Settlement cancellation requires journal inspection before retrying the same saga UUID.");
        }
    }
}
