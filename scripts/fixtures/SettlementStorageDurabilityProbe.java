package dev.stargenesis.paper;

import dev.stargenesis.integrations.ExtensionGrant;
import dev.stargenesis.integrations.SettlementCheckpoint;
import dev.stargenesis.integrations.SettlementGateway;
import dev.stargenesis.integrations.SettlementPlan;
import dev.stargenesis.integrations.SettlementReconciler;
import dev.stargenesis.integrations.SettlementSagaCoordinator;
import dev.stargenesis.integrations.SettlementSagaStore;
import dev.stargenesis.integrations.SettlementTransfer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static dev.stargenesis.integrations.SettlementCheckpoint.State.*;

/** Packaged production saga/audit stores; synthetic exact receipts, no real economic provider. */
public final class SettlementStorageDurabilityProbe {
    private static final UUID APPLY = new UUID(0, 101), COMPENSATE = new UUID(0, 102), REVIEW = new UUID(0, 103), BEGIN = new UUID(0, 104);
    private static final ExtensionGrant GRANT = new ExtensionGrant("extension.recovery", "Recovery", "1.0.0",
            "a".repeat(64), Set.of("settlement.observe"));
    private final SettlementSagaFileStore sagas;
    private final SettlementRecoveryAuditStore audit;
    private final Gateway gateway;
    private final SettlementSagaCoordinator coordinator;

    private SettlementStorageDurabilityProbe(Path data) {
        var storage = new SettlementStorage(data);
        sagas = new SettlementSagaFileStore(storage);
        audit = new SettlementRecoveryAuditStore(storage);
        gateway = new Gateway(data.resolve("provider"));
        coordinator = new SettlementSagaCoordinator(sagas, gateway);
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("MODE OPERATION DATA_DIRECTORY STAGE");
        String mode = args[0], operation = args[1], stage = args[3];
        var probe = new SettlementStorageDurabilityProbe(Path.of(args[2]));
        switch (mode) {
            case "seed" -> probe.seed();
            case "run" -> probe.apply(operation);
            case "retry" -> {
                IOException first = failure(() -> probe.apply(operation));
                check(!(first instanceof SettlementStorage.CommitUncertainException), "Precommit failure paused storage");
                probe.apply(operation);
                check(probe.gateway.effects <= 1, "A provider effect was repeated after precommit failure");
            }
            case "fence" -> {
                IOException first = failure(() -> probe.apply(operation));
                check(first instanceof SettlementStorage.CommitUncertainException, "Uncertain commit did not pause storage");
                check(first.getMessage().contains("paused") && first.getMessage().contains("uncertain"), "Missing uncertainty feedback");
                int queries = probe.gateway.queries, effects = probe.gateway.effects;
                List<Action> calls = List.of(() -> probe.sagas.find(APPLY), probe.sagas::loadAll,
                        () -> probe.sagas.save(checkpoint(BEGIN, PREPARED, 0, 0)), probe.audit::requireCapacity,
                        () -> probe.audit.readPage(REVIEW, 1),
                        () -> probe.audit.record("CONSOLE", GRANT, beforeReview(), afterReview()),
                        () -> probe.coordinator.begin(plan(BEGIN)), () -> probe.coordinator.advance(APPLY),
                        () -> probe.coordinator.advance(COMPENSATE), () -> probe.coordinator.reconcile(REVIEW),
                        () -> probe.apply(operation));
                for (Action action : calls) check(failure(action) == first, "Call bypassed shared settlement pause");
                check(queries == probe.gateway.queries && effects == probe.gateway.effects, "Paused call reached provider");
                check(effects == (List.of("apply", "compensate").contains(operation) ? 1 : 0), "Wrong initial external effects");
            }
            case "inspect" -> probe.inspect(operation, stage);
            case "recover" -> { probe.finish(operation); probe.inspect(operation, "complete"); }
            default -> throw new IllegalArgumentException("Unknown mode");
        }
        System.out.println("PASS " + mode + " " + operation);
    }

    private void seed() throws IOException {
        for (UUID id : List.of(APPLY, COMPENSATE, REVIEW)) {
            sagas.save(checkpoint(id, PREPARED, 0, 0)); sagas.save(checkpoint(id, APPLYING, 0, 1));
        }
        sagas.save(checkpoint(COMPENSATE, APPLYING, 1, 2)); sagas.save(checkpoint(COMPENSATE, COMPENSATING, 1, 3));
        sagas.save(beforeReview());
        // An earlier proposal without a cursor save is valid historical evidence, not an applied cursor.
        audit.record("CONSOLE", GRANT, beforeReview(), afterReview());
        gateway.persist(plan(REVIEW).applyKey(0), plan(REVIEW).transfers().getFirst(), SettlementGateway.Operation.APPLY);
    }

    private void apply(String operation) throws IOException {
        switch (operation) {
            case "begin" -> coordinator.begin(plan(BEGIN));
            case "apply" -> coordinator.advance(APPLY);
            case "compensate" -> coordinator.advance(COMPENSATE);
            case "reconcile" -> {
                SettlementCheckpoint before = sagas.find(REVIEW).orElseThrow();
                if (before.equals(afterReview())) return;
                check(before.equals(beforeReview()), "Wrong initial review cursor");
                audit.requireCapacity();
                SettlementSagaStore audited = new SettlementSagaStore() {
                    @Override public Optional<SettlementCheckpoint> find(UUID id) throws IOException { return sagas.find(id); }
                    @Override public List<SettlementCheckpoint> loadAll() throws IOException { return sagas.loadAll(); }
                    @Override public void save(SettlementCheckpoint after) throws IOException {
                        audit.record("CONSOLE", GRANT, before, after); sagas.save(after);
                    }
                };
                new SettlementReconciler(audited, gateway).reconcile(REVIEW, 2);
            }
            case "read" -> { sagas.loadAll(); audit.readPage(REVIEW, 1); }
            default -> throw new IllegalArgumentException("Unknown operation");
        }
    }

    private void finish(String operation) throws IOException {
        UUID selected = operation.equals("apply") ? APPLY : operation.equals("compensate") ? COMPENSATE : null;
        if (selected == null || !sagas.find(selected).orElseThrow().equals(completed(selected))) apply(operation);
        check(gateway.effects == 0, "Restart repeated a synthetic external effect");
    }

    private void inspect(String operation, String stage) throws IOException {
        boolean complete = stage.equals("complete"), applied = stage.endsWith(":applied");
        String boundary = stage.split(":")[0];
        boolean cursor = complete || boundary.equals("cursor") && applied;
        check(sagas.find(BEGIN).isPresent() == (operation.equals("begin") && cursor), "Wrong new saga presence");
        if (sagas.find(BEGIN).isPresent()) check(sagas.find(BEGIN).orElseThrow().equals(checkpoint(BEGIN, PREPARED, 0, 0)), "Wrong new saga");
        for (UUID id : List.of(APPLY, COMPENSATE, REVIEW)) {
            boolean changed = cursor && operation.equals(id.equals(APPLY) ? "apply" : id.equals(COMPENSATE) ? "compensate" : "reconcile");
            SettlementCheckpoint original = id.equals(REVIEW) ? beforeReview()
                    : id.equals(APPLY) ? checkpoint(id, APPLYING, 0, 1) : checkpoint(id, COMPENSATING, 1, 3);
            check(sagas.find(id).orElseThrow().equals(changed ? completed(id) : original), "Wrong recovered saga " + id);
        }
        check(sagas.loadAll().size() == (operation.equals("begin") && cursor ? 4 : 3), "Wrong saga count");
        var decisions = audit.readPage(REVIEW, 1);
        int expectedMinimum = 1 + (operation.equals("reconcile") && (complete || boundary.equals("cursor") || applied) ? 1 : 0);
        check(decisions.total() >= expectedMinimum && decisions.total() <= 3, "Wrong recovery decision count");
        for (var decision : decisions.decisions()) {
            check(decision.before().equals(beforeReview()) && decision.after().equals(afterReview())
                    && decision.reviewer().equals("CONSOLE") && decision.extensionId().equals(GRANT.id())
                    && decision.pluginVersion().equals(GRANT.providerVersion()) && decision.artifactSha256().equals(GRANT.artifactSha256()),
                    "Wrong immutable recovery proposal");
        }
        gateway.verifyReceipts(operation);
    }

    private static SettlementPlan plan(UUID id) { return new SettlementPlan(id, new UUID(0, 92), "fixture",
            List.of(new SettlementTransfer("buyer", "seller", "ore", 12))); }
    private static SettlementCheckpoint checkpoint(UUID id, SettlementCheckpoint.State state, int cursor, long revision) {
        return new SettlementCheckpoint(plan(id), state, cursor, revision, "");
    }
    private static SettlementCheckpoint beforeReview() { return checkpoint(REVIEW, APPLY_REVIEW, 0, 2); }
    private static SettlementCheckpoint afterReview() { return checkpoint(REVIEW, APPLYING, 1, 3); }
    private static SettlementCheckpoint completed(UUID id) { return id.equals(REVIEW) ? afterReview()
            : id.equals(APPLY) ? checkpoint(id, APPLYING, 1, 2) : checkpoint(id, ABORTED, 0, 4); }

    private static final class Gateway implements SettlementGateway {
        private final Path directory;
        int queries, effects;
        Gateway(Path directory) { this.directory = directory; }
        @Override public String providerId() { return "fixture"; }
        @Override public Observation observe(String key, SettlementTransfer transfer, Operation operation) throws IOException {
            queries++;
            Path path = file(key);
            if (!Files.exists(path)) return Observation.NOT_APPLIED;
            check(Files.readString(path).equals(receipt(key, transfer, operation)), "Conflicting synthetic receipt");
            return Observation.APPLIED;
        }
        @Override public Result transfer(String key, SettlementTransfer transfer) throws IOException { return effect(key, transfer, Operation.APPLY); }
        @Override public Result compensate(String key, SettlementTransfer transfer) throws IOException { return effect(key, transfer, Operation.COMPENSATE); }
        private Result effect(String key, SettlementTransfer transfer, Operation operation) throws IOException {
            check(!Files.exists(file(key)), "Synthetic effect repeated"); effects++;
            persist(key, transfer, operation); return Result.APPLIED;
        }
        void persist(String key, SettlementTransfer transfer, Operation operation) throws IOException {
            Files.createDirectories(directory); Files.writeString(file(key), receipt(key, transfer, operation));
        }
        void verifyReceipts(String operation) throws IOException {
            int count = 0;
            for (UUID id : List.of(APPLY, COMPENSATE, REVIEW)) {
                boolean present = id.equals(REVIEW) || operation.equals(id.equals(APPLY) ? "apply" : "compensate");
                Operation direction = id.equals(COMPENSATE) ? Operation.COMPENSATE : Operation.APPLY;
                String key = direction == Operation.APPLY ? plan(id).applyKey(0) : plan(id).compensationKey(0);
                check(Files.exists(file(key)) == present, "Wrong synthetic receipt presence");
                if (present) { check(Files.readString(file(key)).equals(receipt(key, plan(id).transfers().getFirst(), direction)), "Wrong receipt"); count++; }
            }
            try (var files = Files.list(directory)) { check(files.count() == count, "Unexpected provider records"); }
        }
        private Path file(String key) { return directory.resolve(key.replace(':', '_') + ".receipt"); }
        private static String receipt(String key, SettlementTransfer transfer, Operation operation) {
            return operation + "\n" + key + "\n" + transfer.sourceAccount() + "\n" + transfer.targetAccount()
                    + "\n" + transfer.assetId() + "\n" + transfer.amount() + "\n";
        }
    }
    private static IOException failure(Action action) throws IOException {
        try { action.run(); } catch (IOException expected) { return expected; }
        throw new AssertionError("Expected I/O failure");
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    @FunctionalInterface private interface Action { void run() throws IOException; }
}
