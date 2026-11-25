package dev.stargenesis.paper;

import dev.stargenesis.integrations.ExtensionGrant;
import dev.stargenesis.integrations.SettlementCheckpoint;
import dev.stargenesis.integrations.SettlementGateway;
import dev.stargenesis.integrations.SettlementObserver;
import dev.stargenesis.integrations.SettlementPlan;
import dev.stargenesis.integrations.SettlementSagaStore;
import dev.stargenesis.integrations.SettlementTransfer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static dev.stargenesis.integrations.SettlementCheckpoint.State.*;
import static dev.stargenesis.integrations.SettlementGateway.Observation.*;
import static org.junit.jupiter.api.Assertions.*;

class SettlementRecoveryCommandsTest {
    private static final UUID SAGA = new UUID(0, 61);
    private static final UUID ACTOR = new UUID(0, 62);
    private static final ExtensionGrant GRANT = new ExtensionGrant("extension.recovery", "Recovery", "1.0.0",
            "a".repeat(64), Set.of("settlement.observe"));
    private static final SettlementPlan PLAN = new SettlementPlan(SAGA, ACTOR, "provider",
            List.of(new SettlementTransfer("buyer", "seller", "ore", 12)));

    @Test void successfulRecheckPersistsOperatorAndFullBeforeAfterBeforeSavingCursor(@TempDir Path directory) throws Exception {
        SettlementSagaFileStore store = seed(directory);
        SettlementRecoveryAuditStore audit = new SettlementRecoveryAuditStore(directory);
        int[] queries = {0};
        SettlementObserver observer = observer((key, transfer, operation) -> {
            queries[0]++;
            assertEquals(PLAN.applyKey(0), key);
            assertEquals(PLAN.transfers().getFirst(), transfer);
            assertEquals(SettlementGateway.Operation.APPLY, operation);
            return APPLIED;
        });
        CapturedSender sender = new CapturedSender(Player.class, true);
        new SettlementRecoveryCommands(store, audit, id -> new SettlementRecoveryCommands.Provider(GRANT, observer))
                .execute(sender.sender, command("2"));
        assertEquals(APPLYING, store.find(SAGA).orElseThrow().state());
        assertEquals(1, store.find(SAGA).orElseThrow().cursor());
        assertEquals(1, queries[0]);
        var decision = new SettlementRecoveryAuditStore(directory).readPage(SAGA, 1).decisions().getFirst();
        assertEquals(ACTOR.toString(), decision.reviewer());
        assertEquals(GRANT.id(), decision.extensionId());
        assertEquals(GRANT.artifactSha256(), decision.artifactSha256());
        assertEquals(review(), decision.before());
        assertEquals(store.find(SAGA).orElseThrow(), decision.after());
        assertTrue(sender.text().contains("external-transfers=0"));
        assertTrue(sender.text().contains(decision.id().toString()));
        sender.clear();
        new SettlementJournalCommands(directory).execute(sender.sender,
                new String[]{"settlement", "reviews", SAGA.toString()});
        assertTrue(sender.text().contains("decisions precede cursor writes"));
        assertTrue(sender.text().contains("reviewer=" + ACTOR));
        assertTrue(sender.text().contains("from=APPLY_REVIEW:2 | to=APPLYING:3"));
    }

    @Test void deniedUnauthenticatedMalformedAndStaleCommandsDoNotQuery(@TempDir Path directory) throws Exception {
        SettlementSagaFileStore store = seed(directory);
        var audit = new SettlementRecoveryAuditStore(directory);
        var commands = new SettlementRecoveryCommands(store, audit, id -> { throw new AssertionError("Provider lookup forbidden"); });
        CapturedSender denied = new CapturedSender(Player.class, false);
        commands.execute(denied.sender, command("2"));
        assertTrue(denied.text().contains("permission denied"));
        CapturedSender anonymous = new CapturedSender(CommandSender.class, true);
        commands.execute(anonymous.sender, command("2"));
        assertTrue(anonymous.text().contains("requires a player or server console identity"));
        CapturedSender operator = new CapturedSender(ConsoleCommandSender.class, true);
        for (String revision : List.of("1", "-1", "01", "9999999999999999999"))
            commands.execute(operator.sender, command(revision));
        commands.execute(operator.sender, new String[]{"settlement", "reconcile"});
        commands.execute(operator.sender, new String[]{"settlement", "reconcile", "1-1-1-1-1", "2", GRANT.id()});
        assertEquals(review(), store.find(SAGA).orElseThrow());
        assertTrue(audit.readPage(SAGA, 1).decisions().isEmpty());
    }

    @Test void absentMismatchedAndUnknownProviderEvidenceKeepsTheExactReview(@TempDir Path directory) throws Exception {
        SettlementSagaFileStore store = seed(directory);
        var audit = new SettlementRecoveryAuditStore(directory);
        CapturedSender sender = new CapturedSender(ConsoleCommandSender.class, true);
        new SettlementRecoveryCommands(store, audit, id -> null).execute(sender.sender, command("2"));
        assertTrue(sender.text().contains("No verified settlement observer"));
        SettlementObserver mismatched = new SettlementObserver() {
            @Override public String providerId() { return "wrong"; }
            @Override public SettlementGateway.Observation observe(String key, SettlementTransfer transfer,
                    SettlementGateway.Operation operation) { throw new AssertionError("wrong provider was queried"); }
        };
        new SettlementRecoveryCommands(store, audit, id -> new SettlementRecoveryCommands.Provider(GRANT, mismatched))
                .execute(sender.sender, command("2"));
        assertTrue(sender.text().contains("another provider"));
        new SettlementRecoveryCommands(store, audit, id -> new SettlementRecoveryCommands.Provider(GRANT,
                observer((key, transfer, operation) -> UNKNOWN))).execute(sender.sender, command("2"));
        assertTrue(sender.text().contains("evidence remains UNKNOWN"));
        assertEquals(review(), store.find(SAGA).orElseThrow());
        assertTrue(audit.readPage(SAGA, 1).decisions().isEmpty());
    }

    @Test void failedAuditWriteNeverAdvancesAndRepairAllowsFreshRecheck(@TempDir Path directory) throws Exception {
        SettlementSagaFileStore store = seed(directory);
        var audit = new SettlementRecoveryAuditStore(directory);
        Path blocker = directory.resolve("settlement-recovery");
        Files.writeString(blocker, "blocked");
        CapturedSender sender = new CapturedSender(ConsoleCommandSender.class, true);
        var commands = new SettlementRecoveryCommands(store, audit,
                id -> new SettlementRecoveryCommands.Provider(GRANT, observer((key, transfer, operation) -> APPLIED)));
        commands.execute(sender.sender, command("2"));
        assertTrue(sender.text().contains("could not complete"));
        assertEquals(review(), store.find(SAGA).orElseThrow());
        Files.delete(blocker);
        commands.execute(sender.sender, command("2"));
        assertEquals(3, store.find(SAGA).orElseThrow().revision());
        assertEquals("CONSOLE", audit.readPage(SAGA, 1).decisions().getFirst().reviewer());
    }

    @Test void failedCursorSaveRetainsDecisionAndRetryRequeriesBeforeAdvancing(@TempDir Path directory) throws Exception {
        SettlementSagaFileStore disk = seed(directory);
        var audit = new SettlementRecoveryAuditStore(directory);
        SettlementSagaStore failing = new SettlementSagaStore() {
            @Override public Optional<SettlementCheckpoint> find(UUID id) throws IOException { return disk.find(id); }
            @Override public List<SettlementCheckpoint> loadAll() throws IOException { return disk.loadAll(); }
            @Override public void save(SettlementCheckpoint checkpoint) throws IOException {
                assertEquals(checkpoint, audit.readPage(SAGA, 1).decisions().getFirst().after(), "Audit must be persisted before cursor write");
                throw new IOException("Injected cursor write failure");
            }
        };
        int[] queries = {0};
        var provider = new SettlementRecoveryCommands.Provider(GRANT, observer((key, transfer, operation) -> {
            queries[0]++; return APPLIED;
        }));
        CapturedSender sender = new CapturedSender(ConsoleCommandSender.class, true);
        new SettlementRecoveryCommands(failing, audit, id -> provider).execute(sender.sender, command("2"));
        assertTrue(sender.text().contains("Decision="));
        assertEquals(review(), disk.find(SAGA).orElseThrow());
        assertEquals(1, audit.readPage(SAGA, 1).total());
        new SettlementRecoveryCommands(new SettlementSagaFileStore(directory), new SettlementRecoveryAuditStore(directory),
                id -> provider).execute(sender.sender, command("2"));
        assertEquals(2, queries[0]);
        assertEquals(2, audit.readPage(SAGA, 1).total());
        assertEquals(3, disk.find(SAGA).orElseThrow().revision());
        new SettlementRecoveryCommands(disk, audit, id -> { throw new AssertionError("Stale request queried provider"); })
                .execute(sender.sender, command("2"));
        assertEquals(2, audit.readPage(SAGA, 1).total());
    }

    @Test void corruptAuditAndSymbolicLinksFailClosed(@TempDir Path directory) throws Exception {
        var audit = new SettlementRecoveryAuditStore(directory);
        var after = new SettlementCheckpoint(PLAN, APPLYING, 1, 3, "");
        UUID id = audit.record("CONSOLE", GRANT, review(), after);
        Path path = directory.resolve("settlement-recovery").resolve(id + ".review");
        byte[] bytes = Files.readAllBytes(path);
        bytes[bytes.length - 1] ^= 1;
        Files.write(path, bytes);
        assertThrows(IOException.class, () -> audit.readPage(SAGA, 1));
        assertThrows(IOException.class, () -> audit.record("CONSOLE", GRANT, review(), after));
        CapturedSender sender = new CapturedSender(ConsoleCommandSender.class, true);
        new SettlementJournalCommands(new SettlementSagaFileStore(directory), audit).execute(sender.sender,
                new String[]{"settlement", "reviews", SAGA.toString()});
        assertTrue(sender.text().contains("could not be read"));
        if (directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.delete(path);
            Path outside = directory.resolve("outside");
            Files.write(outside, bytes);
            Files.createSymbolicLink(path, outside);
            assertThrows(IOException.class, () -> audit.readPage(SAGA, 1));
        }
    }

    @Test void maximumValidPlanFitsAuditBudgetAndReviewPagingIsBounded(@TempDir Path directory) throws Exception {
        var maximum = new SettlementPlan(SAGA, ACTOR, "p".repeat(64), java.util.Collections.nCopies(16,
                new SettlementTransfer("一".repeat(128), "丁".repeat(128), "丂".repeat(128), 1_000_000_000_000L)));
        var before = new SettlementCheckpoint(maximum, APPLY_REVIEW, 15, 90, "七".repeat(240));
        var after = new SettlementCheckpoint(maximum, APPLYING, 16, 91, "");
        var audit = new SettlementRecoveryAuditStore(directory);
        for (int index = 0; index < 21; index++) audit.record(ACTOR.toString(), GRANT, before, after);
        assertEquals(21, audit.readPage(SAGA, 1).total());
        assertEquals(20, audit.readPage(SAGA, 1).decisions().size());
        assertEquals(1, audit.readPage(SAGA, 2).decisions().size());
        assertTrue(audit.readPage(new UUID(0, 999), 1).decisions().isEmpty());
        assertEquals(before, audit.readPage(SAGA, 1).decisions().getFirst().before());
        CapturedSender sender = new CapturedSender(ConsoleCommandSender.class, true);
        var commands = new SettlementJournalCommands(new SettlementSagaFileStore(directory), audit);
        commands.execute(sender.sender, new String[]{"settlement", "reviews", SAGA.toString(), "1"});
        assertEquals(21, sender.messages.size());
        assertTrue(sender.text().contains("page=1/2"));
        sender.clear();
        commands.execute(sender.sender, new String[]{"settlement", "reviews", SAGA.toString(), "2"});
        assertEquals(2, sender.messages.size());
        sender.clear();
        commands.execute(sender.sender, new String[]{"settlement", "reviews", SAGA.toString(), "3"});
        assertEquals(1, sender.messages.size());
        assertTrue(sender.text().contains("within 1..2"));
    }

    @Test void aCorruptRecordOutsideTheRequestedPageStillBlocksReadAndWrite(@TempDir Path directory) throws Exception {
        var audit = new SettlementRecoveryAuditStore(directory);
        var after = new SettlementCheckpoint(PLAN, APPLYING, 1, 3, "");
        for (int index = 0; index < 21; index++) audit.record("CONSOLE", GRANT, review(), after);
        var last = audit.readPage(SAGA, 2).decisions().getFirst();
        Path path = directory.resolve("settlement-recovery").resolve(last.id() + ".review");
        byte[] corrupt = Files.readAllBytes(path); corrupt[corrupt.length - 1] ^= 1; Files.write(path, corrupt);
        assertThrows(IOException.class, () -> audit.readPage(SAGA, 1));
        assertThrows(IOException.class, audit::requireCapacity);
    }

    private static SettlementSagaFileStore seed(Path directory) throws IOException {
        var store = new SettlementSagaFileStore(directory);
        store.save(new SettlementCheckpoint(PLAN, PREPARED, 0, 0, ""));
        store.save(new SettlementCheckpoint(PLAN, APPLYING, 0, 1, ""));
        store.save(review());
        return store;
    }
    private static SettlementCheckpoint review() { return new SettlementCheckpoint(PLAN, APPLY_REVIEW, 0, 2, "pending"); }
    private static String[] command(String revision) { return new String[]{"settlement", "reconcile", SAGA.toString(), revision, GRANT.id()}; }
    @FunctionalInterface private interface Query {
        SettlementGateway.Observation query(String key, SettlementTransfer transfer, SettlementGateway.Operation operation) throws Exception;
    }
    private static SettlementObserver observer(Query query) {
        return new SettlementObserver() {
            @Override public String providerId() { return "provider"; }
            @Override public SettlementGateway.Observation observe(String key, SettlementTransfer transfer,
                    SettlementGateway.Operation operation) throws Exception { return query.query(key, transfer, operation); }
        };
    }
    private static final class CapturedSender {
        private final List<Component> messages = new ArrayList<>();
        private final CommandSender sender;
        private CapturedSender(Class<?> type, boolean permission) {
            sender = (CommandSender) Proxy.newProxyInstance(CommandSender.class.getClassLoader(), new Class<?>[]{type},
                    (proxy, method, args) -> {
                        if (method.getName().equals("hasPermission")) return permission;
                        if (method.getName().equals("getUniqueId")) return ACTOR;
                        if (method.getName().equals("sendMessage") && args[0] instanceof Component component) {
                            messages.add(component); return null;
                        }
                        if (method.getName().equals("toString")) return "SettlementReviewer";
                        throw new AssertionError("Unexpected sender operation: " + method);
                    });
        }
        private String text() { return String.join("\n", messages.stream().map(value -> ((TextComponent) value).content()).toList()); }
        private void clear() { messages.clear(); }
    }
}
