package dev.stargenesis.paper;

import dev.stargenesis.integrations.SettlementCheckpoint;
import dev.stargenesis.integrations.SettlementSagaStore;
import dev.stargenesis.integrations.SettlementTransfer;
import net.kyori.adventure.text.Component;
import org.bukkit.command.CommandSender;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

final class SettlementJournalCommands {
    private static final int PAGE_SIZE = 20;
    private final SettlementSagaStore store;
    private final SettlementRecoveryAuditStore audit;
    private final int startupRecords;
    private final long startupUnresolved;

    SettlementJournalCommands(Path dataDirectory) {
        this(new SettlementStorage(dataDirectory));
    }

    private SettlementJournalCommands(SettlementStorage storage) {
        this(new SettlementSagaFileStore(storage), new SettlementRecoveryAuditStore(storage));
    }

    SettlementJournalCommands(SettlementSagaStore store) {
        this(store, null);
    }

    SettlementJournalCommands(SettlementSagaStore store, SettlementRecoveryAuditStore audit) {
        this.store = Objects.requireNonNull(store, "settlement saga store");
        this.audit = audit;
        try {
            int[] records = {0};
            long[] unresolved = {0};
            scan(checkpoint -> {
                records[0]++;
                if (switch (checkpoint.state()) {
                    case COMMITTED, ABORTED -> false;
                    default -> true;
                }) unresolved[0]++;
            });
            startupRecords = records[0];
            startupUnresolved = unresolved[0];
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot load the settlement saga journal", failure);
        }
    }

    String startupReport() {
        return startupReport(false);
    }

    String startupReport(boolean executionEnabled) {
        return "Settlement saga journal verified | records=" + startupRecords
                + " | unresolved=" + startupUnresolved + " | real-settlement="
                + (executionEnabled ? "enabled" : "disabled");
    }

    void execute(CommandSender sender, String[] args) {
        execute(text -> message(sender, text), args);
    }

    void execute(Consumer<String> reply, String[] args) {
        try {
            if (args.length == 1 || ((args.length == 2 || args.length == 3) && args[1].equalsIgnoreCase("list"))) {
                list(reply, args.length == 3 ? args[2] : "1");
            } else if (args.length == 3 && args[1].equalsIgnoreCase("inspect")) {
                inspect(reply, args[2]);
            } else if ((args.length == 3 || args.length == 4) && args[1].equalsIgnoreCase("reviews")) {
                reviews(reply, args[2], args.length == 4 ? args[3] : "1");
            } else {
                reply.accept("Usage: /genesis settlement list [page] | inspect <saga-uuid> | reviews <saga-uuid> [page]");
            }
        } catch (SettlementStorage.CommitUncertainException failure) {
            reply.accept(failure.getMessage());
        } catch (IOException failure) {
            reply.accept("Settlement journal could not be read; no record state is available.");
        }
    }

    private void reviews(Consumer<String> reply, String requestedId, String requestedPage) throws IOException {
        UUID id;
        try {
            id = UUID.fromString(requestedId);
            if (!id.toString().equalsIgnoreCase(requestedId)) throw new IllegalArgumentException("Non-canonical UUID");
        } catch (IllegalArgumentException failure) {
            reply.accept("Supply the complete settlement saga UUID.");
            return;
        }
        if (audit == null) throw new IOException("Recovery audit store is unavailable");
        int page = requestedPage.matches("[1-9][0-9]{0,2}") ? Integer.parseInt(requestedPage) : 0;
        int safePage = Math.max(1, Math.min(page, Math.ceilDiv(SettlementRecoveryAuditStore.MAX_RECORDS, PAGE_SIZE)));
        var result = audit.readPage(id, safePage);
        int pages = Math.max(1, Math.ceilDiv(result.total(), PAGE_SIZE));
        if (page < 1 || page > pages) {
            reply.accept("Settlement review page must be within 1.." + pages);
            return;
        }
        reply.accept("Settlement recovery decisions | records=" + result.total() + " | page=" + page + "/" + pages
                + " | decisions precede cursor writes; inspect the saga to confirm current state");
        for (var decision : result.decisions()) {
            reply.accept(decision.id() + " | reviewer=" + decision.reviewer() + " | extension=" + decision.extensionId()
                    + "@" + decision.pluginVersion() + " | artifact=" + decision.artifactSha256()
                    + " | from=" + decision.before().state() + ":" + decision.before().revision()
                    + " | to=" + decision.after().state() + ":" + decision.after().revision());
        }
    }

    private void list(Consumer<String> reply, String requestedPage) throws IOException {
        int page = requestedPage.matches("[1-9][0-9]{0,2}") ? Integer.parseInt(requestedPage) : 0;
        int first = (page - 1) * PAGE_SIZE;
        int[] total = {0};
        List<SettlementCheckpoint> checkpoints = new ArrayList<>(PAGE_SIZE);
        scan(checkpoint -> {
            int index = total[0]++;
            if (index >= first && index < first + PAGE_SIZE) checkpoints.add(checkpoint);
        });
        int pages = Math.max(1, Math.ceilDiv(total[0], PAGE_SIZE));
        if (page < 1 || page > pages) {
            reply.accept("Settlement journal page must be within 1.." + pages);
            return;
        }
        reply.accept("Settlement journal | records=" + total[0] + " | page=" + page + "/" + pages);
        for (SettlementCheckpoint checkpoint : checkpoints) reply.accept(summary(checkpoint));
    }

    private void inspect(Consumer<String> reply, String requestedId) throws IOException {
        UUID id;
        try {
            id = UUID.fromString(requestedId);
            if (!id.toString().equalsIgnoreCase(requestedId)) throw new IllegalArgumentException("Non-canonical UUID");
        } catch (IllegalArgumentException failure) {
            reply.accept("Supply the complete settlement saga UUID.");
            return;
        }
        SettlementCheckpoint[] match = {null};
        scan(checkpoint -> {
            if (match[0] == null && checkpoint.plan().id().equals(id)) match[0] = checkpoint;
        });
        if (match[0] == null) {
            reply.accept("Unknown settlement saga.");
            return;
        }
        SettlementCheckpoint checkpoint = match[0];
        reply.accept(summary(checkpoint) + " | initiator=" + checkpoint.plan().initiator());
        if (!checkpoint.diagnostic().isEmpty()) reply.accept(checkpoint.diagnostic());
        int cursor = checkpoint.cursor();
        boolean compensation = switch (checkpoint.state()) {
            case COMPENSATING, COMPENSATION_REVIEW -> true;
            default -> false;
        };
        int index = switch (checkpoint.state()) {
            case PREPARED, APPLYING, APPLY_REVIEW -> cursor < checkpoint.plan().transfers().size() ? cursor : -1;
            case COMPENSATING, COMPENSATION_REVIEW -> cursor > 0 ? cursor - 1 : -1;
            case COMMITTED, ABORTED -> -1;
        };
        if (index < 0) {
            reply.accept("No external effect pending.");
            return;
        }
        SettlementTransfer transfer = checkpoint.plan().transfers().get(index);
        String source = compensation ? transfer.targetAccount() : transfer.sourceAccount();
        String target = compensation ? transfer.sourceAccount() : transfer.targetAccount();
        reply.accept("Expected effect | step=" + (index + 1) + "/" + checkpoint.plan().transfers().size()
                + " | operation=" + (compensation ? "COMPENSATE" : "APPLY")
                + " | source=" + source + " | target=" + target
                + " | asset=" + transfer.assetId() + " | amount=" + transfer.amount());
        String key = compensation ? checkpoint.plan().compensationKey(index, checkpoint.compensationAttempt())
                : checkpoint.plan().applyKey(index);
        boolean review = checkpoint.state() == SettlementCheckpoint.State.APPLY_REVIEW
                || checkpoint.state() == SettlementCheckpoint.State.COMPENSATION_REVIEW;
        reply.accept((review ? "Provider review key=" : "Expected idempotency key=") + key);
    }

    private void scan(Consumer<SettlementCheckpoint> consumer) throws IOException {
        if (store instanceof SettlementSagaFileStore files) files.scan(consumer);
        else store.loadAll().forEach(consumer);
    }

    private static void message(CommandSender sender, String text) { sender.sendMessage(Component.text(text)); }

    private static String summary(SettlementCheckpoint checkpoint) {
        return checkpoint.plan().id() + " | " + checkpoint.state() + " | provider=" + checkpoint.plan().providerId()
                + " | cursor=" + checkpoint.cursor() + "/" + checkpoint.plan().transfers().size()
                + " | revision=" + checkpoint.revision()
                + (checkpoint.compensationAttempt() == 0 ? "" : " | compensation-attempt=" + checkpoint.compensationAttempt());
    }
}
