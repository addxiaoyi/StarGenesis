package dev.stargenesis.paper;

import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.sim.FactoryWorld;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** Packaged factory stores with real syscalls; the driver supplies Linux I/O faults. */
public final class FactoryStorageDurabilityProbe {
    private static final List<UUID> MEMBERS = List.of(1, 2, 3, 4).stream().map(i -> new UUID(0, i)).toList();
    private static final UUID REQUEST = new UUID(0, 20), PREVIOUS = new UUID(0, 21);
    private static final String DIGEST = "a".repeat(64);
    private static final FactorySession BEFORE = readyForCollection();
    private static final FactorySession.CommandResult COLLECTED = BEFORE.command(MEMBERS.getFirst(),
            new String[] {"station", "collect", "2", "2"});
    private static final FactoryOrganization ROSTER = new FactoryOrganization("team", MEMBERS.getFirst(), MEMBERS);
    private static final FactoryOrganization UPDATED_ROSTER = new FactoryOrganization("updated", MEMBERS.getFirst(), MEMBERS);

    public static void main(String[] args) throws IOException {
        if (args.length != 4) throw new IllegalArgumentException("MODE OPERATION DATA_DIRECTORY EXPECT_UPDATED");
        String mode = args[0], operation = args[1];
        Path data = Path.of(args[2]);
        Family family = new Family(data);
        switch (mode) {
            case "seed" -> {
                family.ledger.save(BEFORE.checkpoint());
                family.roster.save(ROSTER);
                family.receipts.begin(PREVIOUS, DIGEST);
                family.receipts.complete(PREVIOUS, DIGEST, "previous response");
            }
            case "run" -> family.apply(operation);
            case "retry" -> {
                IOException failure = failure(() -> family.apply(operation));
                check(!(failure instanceof FactoryStorage.CommitUncertainException), "Precommit failure fenced");
                family.storage.requireAvailable();
                family.apply(operation);
            }
            case "fence" -> {
                IOException failure = failure(() -> family.apply(operation));
                check(failure instanceof FactoryStorage.CommitUncertainException, "Missing uncertain commit error");
                String message = FactoryStorage.failureMessage(failure);
                check(message.contains("已暂停") && message.contains("待确认") && !message.contains("请稍后重试"),
                        "Misleading uncertainty feedback");
                Map<String, String> visible = snapshot(data);
                for (Action action : List.<Action>of(family.storage::requireAvailable,
                        family.ledger::load, family.roster::load,
                        () -> family.receipts.find(PREVIOUS), family.receipts::size,
                        () -> family.ledger.save(BEFORE.checkpoint()), () -> family.roster.save(ROSTER),
                        () -> family.receipts.begin(PREVIOUS, DIGEST),
                        () -> family.receipts.complete(PREVIOUS, DIGEST, "previous response"),
                        family::prepare, family::recover))
                    check(failure(action) == failure, "A different store bypassed the shared pause");
                check(visible.equals(snapshot(data)), "Paused operations altered visible records");
            }
            case "restart" -> {
                if (operation.equals("transaction")) {
                    if (!Files.exists(data.resolve("factory-relay/transaction-v1.checkpoint"))
                            && family.receipts.find(REQUEST).isEmpty()) family.prepare();
                    family.recover();
                }
                family.verify(operation, Boolean.parseBoolean(args[3]));
                Map<String, String> recovered = snapshot(data);
                family.recover();
                if (operation.equals("transaction"))
                    family.receipts.complete(REQUEST, DIGEST, COLLECTED.message());
                check(recovered.equals(snapshot(data)), "Recovery or exact receipt retry rewrote records");
            }
            default -> throw new IllegalArgumentException("Unknown mode");
        }
        System.out.println("PASS " + mode + " " + operation);
    }

    private static final class Family {
        final FactoryStorage storage;
        final FactoryCheckpointStore ledger;
        final FactoryOrganizationStore roster;
        final FactoryRelayReceiptStore receipts;
        final FactoryRelayTransactionStore journal;
        Family(Path data) throws IOException {
            storage = new FactoryStorage(data);
            ledger = new FactoryCheckpointStore(storage);
            roster = new FactoryOrganizationStore(storage);
            receipts = new FactoryRelayReceiptStore(storage);
            journal = new FactoryRelayTransactionStore(storage);
        }
        void prepare() throws IOException {
            journal.prepare(BEFORE.checkpoint(), COLLECTED.session().checkpoint(), REQUEST, DIGEST, COLLECTED.message());
        }
        void recover() throws IOException { journal.recover(ledger, receipts); }
        void apply(String operation) throws IOException {
            switch (operation) {
                case "transaction" -> { prepare(); recover(); }
                case "ledger" -> ledger.save(COLLECTED.session().checkpoint());
                case "roster" -> roster.save(UPDATED_ROSTER);
                default -> throw new IllegalArgumentException("Unknown operation");
            }
        }
        void verify(String operation, boolean updated) throws IOException {
            boolean collected = operation.equals("transaction") || operation.equals("ledger") && updated;
            check(ledger.load().orElseThrow().equals(collected ? COLLECTED.session().checkpoint() : BEFORE.checkpoint()),
                    "Wrong recovered ledger");
            check(roster.load().orElseThrow().equals(operation.equals("roster") && updated ? UPDATED_ROSTER : ROSTER),
                    "Wrong recovered roster");
            check(receipts.find(PREVIOUS).orElseThrow().response().equals("previous response"), "Lost cached receipt");
            check(receipts.size() == (operation.equals("transaction") ? 2 : 1), "Wrong receipt count");
            if (operation.equals("transaction")) {
                var receipt = receipts.find(REQUEST).orElseThrow();
                check(receipt.state() == FactoryRelayReceiptStore.State.DONE
                        && receipt.digest().equals(DIGEST) && receipt.response().equals(COLLECTED.message()),
                        "Wrong terminal receipt");
            }
            check(!Files.exists(storage.dataDirectory().resolve("factory-relay/transaction-v1.checkpoint")), "Journal survived recovery");
            try (FactoryWorld world = FactoryWorld.restore(ledger.load().orElseThrow())) {
                check(world.balance(FactoryWorld.playerAccount(new AgentId(MEMBERS.getFirst())),
                        FactoryWorld.COMPONENT_RESOURCE) == (collected ? 26 : 24), "Collection repeated or lost");
            }
        }
    }

    private static Map<String, String> snapshot(Path data) throws IOException {
        Map<String, String> records = new TreeMap<>();
        try (var paths = Files.walk(data)) {
            for (Path path : paths.filter(Files::isRegularFile).toList())
                records.put(data.relativize(path).toString(), HexFormat.of().formatHex(Files.readAllBytes(path)));
        }
        return records;
    }

    private static FactorySession readyForCollection() {
        FactorySession session = FactorySession.start(MEMBERS);
        session = session.command(MEMBERS.getFirst(), new String[] {"station", "queue", "factory:frame", "1", "1"}).session();
        return session.command(MEMBERS.getFirst(), new String[] {"advance", "0", "2"}).session();
    }

    private static IOException failure(Action action) {
        try { action.run(); }
        catch (IOException expected) { return expected; }
        throw new AssertionError("Expected injected I/O failure");
    }

    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    @FunctionalInterface private interface Action { void run() throws IOException; }
}
