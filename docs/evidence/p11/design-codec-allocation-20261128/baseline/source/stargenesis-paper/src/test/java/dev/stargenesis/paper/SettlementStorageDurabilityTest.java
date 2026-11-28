package dev.stargenesis.paper;

import dev.stargenesis.integrations.ExtensionGrant;
import dev.stargenesis.integrations.SettlementCheckpoint;
import dev.stargenesis.integrations.SettlementGateway;
import dev.stargenesis.integrations.SettlementPlan;
import dev.stargenesis.integrations.SettlementSagaCoordinator;
import dev.stargenesis.integrations.SettlementTransfer;
import net.kyori.adventure.text.TextComponent;
import org.bukkit.command.ConsoleCommandSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static dev.stargenesis.integrations.SettlementCheckpoint.State.*;
import static org.junit.jupiter.api.Assertions.*;

class SettlementStorageDurabilityTest {
    private static final UUID SAGA = new UUID(0, 91);
    private static final SettlementPlan PLAN = new SettlementPlan(SAGA, new UUID(0, 92), "fixture",
            List.of(new SettlementTransfer("buyer", "seller", "ore", 12)));
    private static final ExtensionGrant GRANT = new ExtensionGrant("extension.recovery", "Recovery", "1.0.0",
            "a".repeat(64), Set.of("settlement.observe"));
    @TempDir Path directory;

    enum Fault { BEFORE_MOVE, AFTER_MOVE, RUNTIME_AFTER_MOVE, BEFORE_DIRECTORY, AFTER_DIRECTORY, PRECOMMIT, UNSUPPORTED }
    record Scenario(boolean decision, Fault fault) { }

    static Stream<Scenario> uncertainWrites() {
        return Stream.of(false, true).flatMap(decision -> Stream.of(Fault.BEFORE_MOVE, Fault.AFTER_MOVE,
                Fault.RUNTIME_AFTER_MOVE, Fault.BEFORE_DIRECTORY, Fault.AFTER_DIRECTORY).map(fault -> new Scenario(decision, fault)));
    }

    @ParameterizedTest @MethodSource("uncertainWrites")
    void uncertainCommitPausesBothStoresCommandsAndProviderUntilRestart(Scenario scenario) throws Exception {
        Operations ops = new Operations();
        SettlementStorage storage = new SettlementStorage(directory, ops);
        var sagas = seedReview(storage);
        var audit = new SettlementRecoveryAuditStore(storage);
        var journal = new SettlementJournalCommands(sagas, audit);
        ops.arm(scenario.decision ? ".review" : ".saga", scenario.fault);
        var failure = assertThrows(SettlementStorage.CommitUncertainException.class, () -> {
            if (scenario.decision) audit.record("CONSOLE", GRANT, review(), after());
            else sagas.save(after());
        });
        ops.disarm();
        assertSame(failure, assertThrows(IOException.class, () -> sagas.find(SAGA)));
        assertSame(failure, assertThrows(IOException.class, sagas::loadAll));
        assertSame(failure, assertThrows(IOException.class, () -> sagas.save(after())));
        assertSame(failure, assertThrows(IOException.class, audit::requireCapacity));
        assertSame(failure, assertThrows(IOException.class, () -> audit.readPage(SAGA, 1)));
        assertSame(failure, assertThrows(IOException.class, () -> audit.record("CONSOLE", GRANT, review(), after())));
        assertSame(failure, assertThrows(IOException.class, () -> new SettlementSagaFileStore(storage).find(new UUID(0, 999))));
        assertSame(failure, assertThrows(IOException.class, () -> new SettlementRecoveryAuditStore(storage).readPage(SAGA, 1)));
        var console = new Console();
        journal.execute(console.sender, new String[]{"settlement", "list"});
        journal.execute(console.sender, new String[]{"settlement", "inspect", SAGA.toString()});
        journal.execute(console.sender, new String[]{"settlement", "reviews", SAGA.toString()});
        new SettlementRecoveryCommands(sagas, audit, id -> { fail("Paused storage looked up a provider"); return null; })
                .execute(console.sender, command());
        assertEquals(4, console.messages.size());
        assertTrue(console.messages.stream().allMatch(message -> message.equals(failure.getMessage())));
        var restored = new SettlementStorage(directory);
        assertEquals(!scenario.decision && scenario.fault != Fault.BEFORE_MOVE ? after() : review(),
                new SettlementSagaFileStore(restored).find(SAGA).orElseThrow());
        var decisions = new SettlementRecoveryAuditStore(restored).readPage(SAGA, 1);
        assertEquals(scenario.decision && scenario.fault != Fault.BEFORE_MOVE ? 1 : 0, decisions.total());
        if (!decisions.decisions().isEmpty()) {
            assertEquals(review(), decisions.decisions().getFirst().before());
            assertEquals(after(), decisions.decisions().getFirst().after());
        }
        assertNoTemporaryFiles();
    }

    @ParameterizedTest @CsvSource({".review,BEFORE_MOVE", ".review,AFTER_MOVE", ".review,BEFORE_DIRECTORY",
            ".saga,BEFORE_MOVE", ".saga,AFTER_MOVE", ".saga,BEFORE_DIRECTORY"})
    void reconciliationStopsAtEachBoundaryAndRestartInspectsBeforeRequery(String suffix, Fault fault) throws Exception {
        Operations ops = new Operations();
        var storage = new SettlementStorage(directory, ops);
        var sagas = seedReview(storage);
        var audit = new SettlementRecoveryAuditStore(storage);
        Gateway gateway = new Gateway(); gateway.applied.add(PLAN.applyKey(0));
        var provider = new SettlementRecoveryCommands.Provider(GRANT, gateway);
        var console = new Console();
        var commands = new SettlementRecoveryCommands(sagas, audit, id -> provider);
        ops.arm(suffix, fault);
        commands.execute(console.sender, command());
        assertTrue(console.messages.getFirst().startsWith("Settlement storage is paused;"));
        assertEquals(suffix.equals(".saga"), console.messages.getFirst().contains(" Decision="));
        assertEquals(1, gateway.queries); assertEquals(0, gateway.effects);
        if (suffix.equals(".review")) assertFalse(ops.events.contains("move .saga"));
        else {
            int decision = ops.events.indexOf("move .review");
            assertTrue(decision >= 0);
            assertEquals("sync settlement-recovery", ops.events.get(decision + 1));
            assertTrue(ops.events.indexOf("move .saga") > decision + 1);
        }
        commands.execute(console.sender, command());
        assertEquals(1, gateway.queries);
        ops.disarm();
        var restarted = new SettlementStorage(directory);
        var restoredSagas = new SettlementSagaFileStore(restarted);
        var restoredAudit = new SettlementRecoveryAuditStore(restarted);
        boolean cursorWritten = suffix.equals(".saga") && fault != Fault.BEFORE_MOVE;
        assertEquals(cursorWritten ? after() : review(), restoredSagas.find(SAGA).orElseThrow());
        int expectedDecisions = suffix.equals(".saga") || fault != Fault.BEFORE_MOVE ? 1 : 0;
        assertEquals(expectedDecisions, restoredAudit.readPage(SAGA, 1).total());
        new SettlementRecoveryCommands(restoredSagas, restoredAudit, id -> provider).execute(console.sender, command());
        assertEquals(cursorWritten ? 1 : 2, gateway.queries);
        assertEquals(0, gateway.effects);
        assertEquals(after(), restoredSagas.find(SAGA).orElseThrow());
        assertEquals(expectedDecisions + (cursorWritten ? 0 : 1), restoredAudit.readPage(SAGA, 1).total());
        assertNoTemporaryFiles();
    }

    @ParameterizedTest @CsvSource({"false,PRECOMMIT", "false,BEFORE_MOVE", "false,AFTER_DIRECTORY",
            "true,PRECOMMIT", "true,BEFORE_MOVE", "true,AFTER_DIRECTORY"})
    void externalEffectIsObservedAfterCursorFailureAndNeverRepeated(boolean compensation, Fault fault) throws Exception {
        Operations ops = new Operations();
        var storage = new SettlementStorage(directory, ops);
        var sagas = new SettlementSagaFileStore(storage);
        sagas.save(checkpoint(PREPARED, 0, 0)); sagas.save(checkpoint(APPLYING, 0, 1));
        if (compensation) {
            sagas.save(checkpoint(APPLYING, 1, 2)); sagas.save(checkpoint(COMPENSATING, 1, 3));
        }
        var gateway = new Gateway();
        var coordinator = new SettlementSagaCoordinator(sagas, gateway);
        // Arm only after the provider effect, so a precommit failure occurs while saving its cursor.
        gateway.afterEffect = () -> ops.arm(".saga", fault);
        assertThrows(IOException.class, () -> coordinator.advance(SAGA));
        assertEquals(1, gateway.effects); assertEquals(1, gateway.queries);
        if (fault != Fault.PRECOMMIT) {
            assertThrows(SettlementStorage.CommitUncertainException.class, () -> coordinator.advance(SAGA));
            assertThrows(SettlementStorage.CommitUncertainException.class, () -> coordinator.reconcile(SAGA));
            assertThrows(SettlementStorage.CommitUncertainException.class, () -> coordinator.begin(PLAN));
            assertEquals(1, gateway.effects); assertEquals(1, gateway.queries);
        }
        ops.disarm(); gateway.afterEffect = () -> {};
        var restored = new SettlementSagaFileStore(directory);
        var recovered = new SettlementSagaCoordinator(restored, gateway).advance(SAGA);
        assertEquals(compensation ? ABORTED : fault == Fault.AFTER_DIRECTORY ? COMMITTED : APPLYING, recovered.state());
        assertEquals(compensation ? 0 : 1, recovered.cursor());
        assertEquals(1, gateway.effects, "The persisted provider receipt must prevent repeating an effect");
        assertEquals(fault == Fault.AFTER_DIRECTORY ? 1 : 2, gateway.queries);
        assertNoTemporaryFiles();
    }

    @ParameterizedTest @CsvSource({".saga,PRECOMMIT", ".saga,UNSUPPORTED", ".review,PRECOMMIT", ".review,UNSUPPORTED"})
    void knownPrecommitFailureAllowsRepairAndRetry(String suffix, Fault fault) throws Exception {
        Operations ops = new Operations();
        var storage = new SettlementStorage(directory, ops);
        var sagas = seedReview(storage);
        var audit = new SettlementRecoveryAuditStore(storage);
        ops.arm(suffix, fault);
        IOException failure = assertThrows(IOException.class, () -> {
            if (suffix.equals(".saga")) sagas.save(after());
            else audit.record("CONSOLE", GRANT, review(), after());
        });
        assertFalse(failure instanceof SettlementStorage.CommitUncertainException);
        ops.disarm();
        assertEquals(review(), sagas.find(SAGA).orElseThrow());
        assertEquals(0, audit.readPage(SAGA, 1).total());
        if (suffix.equals(".saga")) {
            sagas.save(after()); assertEquals(after(), sagas.find(SAGA).orElseThrow());
        } else {
            audit.record("CONSOLE", GRANT, review(), after()); assertEquals(1, audit.readPage(SAGA, 1).total());
        }
        assertNoTemporaryFiles();
    }

    @ParameterizedTest @CsvSource({"settlement-sagas", "settlement-recovery"})
    void failedRecoveryBarrierRejectsReadsAndProviderBeforeAnyNewDecision(String area) throws Exception {
        Operations ops = new Operations();
        var storage = new SettlementStorage(directory, ops);
        var sagas = seedReview(storage);
        var audit = new SettlementRecoveryAuditStore(storage);
        audit.record("CONSOLE", GRANT, review(), after());
        var journal = new SettlementJournalCommands(sagas, audit);
        ops.arm(area.equals("settlement-sagas") ? ".saga" : ".review", Fault.PRECOMMIT);
        var console = new Console();
        if (area.equals("settlement-sagas")) {
            assertThrows(IOException.class, () -> sagas.find(SAGA));
            assertThrows(IOException.class, sagas::loadAll);
            journal.execute(console.sender, new String[]{"settlement", "list"});
        } else {
            assertThrows(IOException.class, () -> audit.readPage(SAGA, 1));
            assertThrows(IOException.class, audit::requireCapacity);
            journal.execute(console.sender, new String[]{"settlement", "reviews", SAGA.toString()});
        }
        assertEquals(List.of("Settlement journal could not be read; no record state is available."), console.messages);
        new SettlementRecoveryCommands(sagas, audit, id -> { fail("Provider invoked before a recovery barrier"); return null; })
                .execute(console.sender, command());
        assertTrue(console.messages.getLast().contains("could not complete"));
        ops.disarm();
        assertEquals(review(), sagas.find(SAGA).orElseThrow());
        assertEquals(1, audit.readPage(SAGA, 1).total());
    }

    @Test void nestedCreationAndMissingReadsPersistDirectoryEntriesWithoutCreatingOnRead() throws Exception {
        Operations ops = new Operations();
        Path nested = directory.resolve("new/parent/plugin");
        var storage = new SettlementStorage(nested, ops);
        var sagas = new SettlementSagaFileStore(storage);
        var audit = new SettlementRecoveryAuditStore(storage);
        assertTrue(sagas.find(SAGA).isEmpty()); assertTrue(sagas.loadAll().isEmpty());
        assertEquals(0, audit.readPage(SAGA, 1).total()); assertFalse(Files.exists(nested));
        seedReview(storage); audit.record("CONSOLE", GRANT, review(), after());
        assertTrue(ops.synced.containsAll(List.of(directory, nested.getParent(), nested,
                nested.resolve("settlement-sagas"), nested.resolve("settlement-recovery"))));
        int cursor = ops.events.indexOf("move .saga"), decision = ops.events.indexOf("move .review");
        assertEquals("sync settlement-sagas", ops.events.get(cursor + 1));
        assertEquals("sync settlement-recovery", ops.events.get(decision + 1));
    }

    @ParameterizedTest @CsvSource({"plugin", "settlement-sagas", "settlement-recovery"})
    void linkedStorageDirectoriesCannotAuthorizeReadsOrWrites(String area) throws Exception {
        Path outside = Files.createDirectory(directory.resolve("outside"));
        Path root = directory.resolve("plugin");
        if (area.equals("plugin")) Files.createSymbolicLink(root, outside);
        else { Files.createDirectory(root); Files.createSymbolicLink(root.resolve(area), outside); }
        var storage = new SettlementStorage(root);
        var sagas = new SettlementSagaFileStore(storage);
        var audit = new SettlementRecoveryAuditStore(storage);
        if (!area.equals("settlement-recovery")) {
            assertThrows(IOException.class, () -> sagas.find(SAGA));
            assertThrows(IOException.class, () -> sagas.save(checkpoint(PREPARED, 0, 0)));
        }
        if (!area.equals("settlement-sagas")) {
            assertThrows(IOException.class, () -> audit.readPage(SAGA, 1));
            assertThrows(IOException.class, () -> audit.record("CONSOLE", GRANT, review(), after()));
        }
        try (var paths = Files.list(outside)) { assertEquals(0, paths.count()); }
    }

    private static SettlementSagaFileStore seedReview(SettlementStorage storage) throws IOException {
        var sagas = new SettlementSagaFileStore(storage);
        sagas.save(checkpoint(PREPARED, 0, 0)); sagas.save(checkpoint(APPLYING, 0, 1)); sagas.save(review());
        return sagas;
    }
    private static SettlementCheckpoint checkpoint(SettlementCheckpoint.State state, int cursor, long revision) {
        return new SettlementCheckpoint(PLAN, state, cursor, revision, "");
    }
    private static SettlementCheckpoint review() { return checkpoint(APPLY_REVIEW, 0, 2); }
    private static SettlementCheckpoint after() { return checkpoint(APPLYING, 1, 3); }
    private static String[] command() { return new String[]{"settlement", "reconcile", SAGA.toString(), "2", GRANT.id()}; }
    private void assertNoTemporaryFiles() throws IOException {
        try (var paths = Files.walk(directory)) { assertFalse(paths.anyMatch(path -> path.toString().endsWith(".tmp"))); }
    }

    private static final class Operations extends SettlementStorage.FileOperations {
        final List<String> events = new ArrayList<>();
        final Set<Path> synced = new HashSet<>();
        String suffix;
        Fault fault;
        boolean moved;
        void arm(String suffix, Fault fault) { this.suffix = suffix; this.fault = fault; moved = false; events.clear(); }
        void disarm() { suffix = null; fault = null; moved = false; }
        @Override void forceDirectory(Path path) throws IOException {
            boolean match = suffix != null && path.getFileName().toString().equals(suffix.equals(".saga") ? "settlement-sagas" : "settlement-recovery");
            events.add("sync " + path.getFileName());
            if (match && ((!moved && fault == Fault.PRECOMMIT) || (moved && fault == Fault.BEFORE_DIRECTORY)))
                throw new IOException("injected directory failure");
            super.forceDirectory(path); synced.add(path);
            if (match && moved && fault == Fault.AFTER_DIRECTORY) throw new IOException("injected after directory sync");
        }
        @Override void move(Path temporary, Path target, boolean replace) throws IOException {
            events.add("move " + (target.toString().endsWith(".saga") ? ".saga" : ".review"));
            boolean match = suffix != null && target.toString().endsWith(suffix);
            if (match && fault == Fault.UNSUPPORTED)
                throw new AtomicMoveNotSupportedException(temporary.toString(), target.toString(), "injected");
            if (match && fault == Fault.BEFORE_MOVE) throw new IOException("injected move failure");
            super.move(temporary, target, replace);
            if (match) {
                moved = true;
                if (fault == Fault.AFTER_MOVE) throw new IOException("injected after move");
                if (fault == Fault.RUNTIME_AFTER_MOVE) throw new IllegalStateException("injected runtime after move");
            }
        }
    }

    private static final class Gateway implements SettlementGateway {
        final Set<String> applied = new HashSet<>();
        int effects, queries;
        Runnable afterEffect = () -> {};
        @Override public String providerId() { return PLAN.providerId(); }
        @Override public Observation observe(String key, SettlementTransfer transfer, Operation operation) {
            assertEquals(PLAN.transfers().getFirst(), transfer);
            assertEquals(operation == Operation.APPLY ? PLAN.applyKey(0) : PLAN.compensationKey(0), key);
            queries++;
            return applied.contains(key) ? Observation.APPLIED : Observation.NOT_APPLIED;
        }
        @Override public Result transfer(String key, SettlementTransfer transfer) { return effect(key); }
        @Override public Result compensate(String key, SettlementTransfer transfer) { return effect(key); }
        private Result effect(String key) { assertTrue(applied.add(key)); effects++; afterEffect.run(); return Result.APPLIED; }
    }

    private static final class Console {
        final List<String> messages = new ArrayList<>();
        final ConsoleCommandSender sender = (ConsoleCommandSender) Proxy.newProxyInstance(ConsoleCommandSender.class.getClassLoader(),
                new Class<?>[]{ConsoleCommandSender.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "hasPermission" -> true;
                    case "sendMessage" -> { messages.add(((TextComponent) args[0]).content()); yield null; }
                    case "toString" -> "DurabilityConsole";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new AssertionError(method);
                });
    }
}
