package dev.stargenesis.paper;

import dev.stargenesis.integrations.ExtensionGrant;
import dev.stargenesis.integrations.SettlementCheckpoint;
import dev.stargenesis.integrations.SettlementGateway;
import dev.stargenesis.integrations.SettlementObserver;
import dev.stargenesis.integrations.SettlementPlan;
import dev.stargenesis.integrations.SettlementTransfer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import org.bukkit.command.ConsoleCommandSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.stargenesis.integrations.SettlementCheckpoint.State.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.*;

class SettlementStorageAccessTest {
    private static final UUID SAGA = new UUID(0, 41);
    private static final SettlementPlan PLAN = new SettlementPlan(SAGA, new UUID(0, 42), "provider",
            List.of(new SettlementTransfer("buyer", "seller", "ore", 12)));
    private static final ExtensionGrant GRANT = new ExtensionGrant("extension.recovery", "Recovery", "1.0.0",
            "a".repeat(64), Set.of("settlement.observe"));
    private static final String READ_FAILURE = "Settlement journal could not be read; no record state is available.";
    @TempDir Path directory;

    enum Fault { DATA_DIRECTORY, JOURNAL_DIRECTORY, RECORD }

    @ParameterizedTest
    @EnumSource(Fault.class)
    void lookupListingStartupAndSaveRejectInaccessibleRecords(Fault fault) throws Exception {
        SettlementSagaFileStore store = seed();
        byte[] original = Files.readAllBytes(record());
        SettlementCheckpoint next = new SettlementCheckpoint(PLAN, APPLYING, 1, 3, "");
        withFault(fault, () -> {
            assertThrows(IOException.class, () -> store.find(SAGA));
            assertThrows(IOException.class, store::loadAll);
            assertThrows(IllegalStateException.class, () -> new SettlementJournalCommands(directory));
            assertThrows(IOException.class, () -> store.save(next));
            assertThrows(IOException.class, () -> store.save(new SettlementCheckpoint(PLAN, PREPARED, 0, 0, "")));
        });
        assertArrayEquals(original, Files.readAllBytes(record()));
        assertEquals(review(), store.find(SAGA).orElseThrow());
        assertThrows(IOException.class, () -> store.save(new SettlementCheckpoint(PLAN, PREPARED, 0, 0, "")));
        store.save(next);
        assertEquals(next, new SettlementSagaFileStore(directory).find(SAGA).orElseThrow());
    }

    @ParameterizedTest
    @EnumSource(Fault.class)
    void commandsReportStorageFailureWithoutQueryingAndRepairCanReconcile(Fault fault) throws Exception {
        SettlementSagaFileStore store = seed();
        SettlementJournalCommands journal = new SettlementJournalCommands(directory);
        SettlementRecoveryAuditStore audit = new SettlementRecoveryAuditStore(directory);
        byte[] original = Files.readAllBytes(record());
        AtomicInteger lookups = new AtomicInteger(), queries = new AtomicInteger();
        SettlementObserver observer = new SettlementObserver() {
            @Override public String providerId() { return PLAN.providerId(); }
            @Override public SettlementGateway.Observation observe(String key, SettlementTransfer transfer,
                                                                   SettlementGateway.Operation operation) {
                queries.incrementAndGet();
                assertEquals(PLAN.applyKey(0), key);
                assertEquals(PLAN.transfers().getFirst(), transfer);
                assertEquals(SettlementGateway.Operation.APPLY, operation);
                return SettlementGateway.Observation.APPLIED;
            }
        };
        SettlementRecoveryCommands recovery = new SettlementRecoveryCommands(store, audit, id -> {
            lookups.incrementAndGet();
            return new SettlementRecoveryCommands.Provider(GRANT, observer);
        });
        CapturedConsole console = new CapturedConsole();
        String[] command = {"settlement", "reconcile", SAGA.toString(), "2", GRANT.id()};
        withFault(fault, () -> {
            journal.execute(console.sender, new String[] {"settlement", "list"});
            journal.execute(console.sender, new String[] {"settlement", "inspect", SAGA.toString()});
            assertEquals(List.of(READ_FAILURE, READ_FAILURE), console.messages);
            console.messages.clear();
            recovery.execute(console.sender, command);
            assertEquals(1, console.messages.size());
            assertTrue(console.messages.getFirst().contains("could not complete"));
            assertEquals(0, lookups.get());
            assertEquals(0, queries.get());
        });
        assertArrayEquals(original, Files.readAllBytes(record()));
        assertEquals(0, audit.readPage(SAGA, 1).total());
        console.messages.clear();
        recovery.execute(console.sender, command);
        SettlementCheckpoint after = store.find(SAGA).orElseThrow();
        assertEquals(new SettlementCheckpoint(PLAN, APPLYING, 1, 3, ""), after);
        assertEquals(1, lookups.get());
        assertEquals(1, queries.get());
        assertTrue(console.messages.getFirst().contains("external-transfers=0"));
        var decisions = audit.readPage(SAGA, 1);
        assertEquals(1, decisions.total());
        assertEquals(review(), decisions.decisions().getFirst().before());
        assertEquals(after, decisions.decisions().getFirst().after());
        recovery.execute(console.sender, command);
        assertEquals(1, queries.get(), "A stale repaired command must not query again");
        assertEquals(1, audit.readPage(SAGA, 1).total());
    }

    @Test
    void missingDirectoryAndMissingIdentityStillAllowFirstSave() throws Exception {
        Path fresh = directory.resolve("not-created");
        SettlementSagaFileStore store = new SettlementSagaFileStore(fresh);
        assertTrue(store.find(SAGA).isEmpty());
        assertTrue(store.loadAll().isEmpty());
        assertTrue(new SettlementJournalCommands(fresh).startupReport().contains("records=0"));
        SettlementCheckpoint prepared = new SettlementCheckpoint(PLAN, PREPARED, 0, 0, "");
        store.save(prepared);
        assertEquals(prepared, store.find(SAGA).orElseThrow());
        assertTrue(store.find(new UUID(0, 999)).isEmpty());
    }

    @Test
    void readableAndDanglingRecordSymlinksAreNeverTreatedAsNewSagas() throws Exception {
        SettlementSagaFileStore store = seed();
        assumeTrue(Files.getFileStore(directory).supportsFileAttributeView("posix"));
        Path saved = directory.resolve("saved.saga");
        byte[] original = Files.readAllBytes(record());
        Files.move(record(), saved);
        try {
            for (Path target : List.of(saved, directory.resolve("missing.saga"))) {
                Files.createSymbolicLink(record(), target);
                assertThrows(IOException.class, () -> store.find(SAGA));
                assertThrows(IOException.class, store::loadAll);
                assertThrows(IOException.class, () -> store.save(new SettlementCheckpoint(PLAN, PREPARED, 0, 0, "")));
                assertTrue(Files.isSymbolicLink(record()));
                Files.delete(record());
            }
        } finally {
            Files.deleteIfExists(record());
            Files.move(saved, record());
        }
        assertArrayEquals(original, Files.readAllBytes(record()));
    }

    @Test
    void danglingJournalDirectoryIsNotAnEmptyJournal() throws Exception {
        assumeTrue(Files.getFileStore(directory).supportsFileAttributeView("posix"));
        Files.createSymbolicLink(directory.resolve("settlement-sagas"), directory.resolve("missing-journal"));
        SettlementSagaFileStore store = new SettlementSagaFileStore(directory);
        assertThrows(IOException.class, () -> store.find(SAGA));
        assertThrows(IOException.class, store::loadAll);
        assertThrows(IllegalStateException.class, () -> new SettlementJournalCommands(directory));
    }

    private SettlementSagaFileStore seed() throws IOException {
        SettlementSagaFileStore store = new SettlementSagaFileStore(directory);
        store.save(new SettlementCheckpoint(PLAN, PREPARED, 0, 0, ""));
        store.save(new SettlementCheckpoint(PLAN, APPLYING, 0, 1, ""));
        store.save(review());
        return store;
    }

    private static SettlementCheckpoint review() { return new SettlementCheckpoint(PLAN, APPLY_REVIEW, 0, 2, ""); }
    private Path record() { return directory.resolve("settlement-sagas").resolve(SAGA + ".saga"); }

    private void withFault(Fault fault, Runnable assertion) throws IOException {
        Path path = switch (fault) {
            case DATA_DIRECTORY -> directory;
            case JOURNAL_DIRECTORY -> directory.resolve("settlement-sagas");
            case RECORD -> record();
        };
        assumeTrue(Files.getFileStore(path).supportsFileAttributeView("posix"));
        var permissions = Files.getPosixFilePermissions(path);
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(fault == Fault.RECORD ? "---------" : "rw-------"));
            assumeFalse(Files.isReadable(record()), "Requires a user subject to POSIX permissions");
            assertion.run();
        } finally {
            Files.setPosixFilePermissions(path, permissions);
        }
    }

    private static final class CapturedConsole {
        private final List<String> messages = new ArrayList<>();
        private final ConsoleCommandSender sender = (ConsoleCommandSender) Proxy.newProxyInstance(
                ConsoleCommandSender.class.getClassLoader(), new Class<?>[] {ConsoleCommandSender.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "hasPermission" -> true;
                    case "sendMessage" -> {
                        assertNotNull(arguments);
                        assertEquals(1, arguments.length);
                        assertInstanceOf(Component.class, arguments[0]);
                        messages.add(((TextComponent) arguments[0]).content());
                        yield null;
                    }
                    case "toString" -> "StorageFaultConsole";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == arguments[0];
                    default -> throw new AssertionError("Unexpected console method: " + method);
                });
    }
}
