package dev.stargenesis.paper;

import dev.stargenesis.sim.EcologyWorld;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class EcologyStorageDurabilityTest {
    private static final UUID OWNER = new UUID(0, 1), MEMBER = new UUID(0, 2), GUEST = new UUID(0, 3);
    private static final UUID GROUP = new UUID(0, 100), OTHER = new UUID(0, 101);
    @TempDir Path directory;
    enum Fault { BEFORE, AFTER, DIRECTORY }
    enum Change { CREATE, STEP, ADD, REMOVE, LEAVE, DISBAND }

    @ParameterizedTest @MethodSource("changesAndFaults")
    void uncertaintyBlocksAllGroupsCommandsMenusAndStaleWritesUntilRestart(Change change, Fault fault) throws IOException {
        EcologyGroupRecord original = group(GROUP);
        EcologyGroupStore initial = new EcologyGroupStore(directory);
        initial.save(original); initial.save(group(OTHER));
        Map<String, String> before = snapshot();
        FaultOperations operations = new FaultOperations(change == Change.DISBAND, fault);
        EcologyGroupStore store = new EcologyGroupStore(directory, operations);
        SharedEcologyCommands commands = new SharedEcologyCommands(store);
        List<String> replies = new ArrayList<>(), warnings = new ArrayList<>();
        SharedEcologyService service = new SharedEcologyService(store, Runnable::run, Runnable::run,
                () -> { fail("Paused menu inspected online players"); return List.of(); }, warnings::add, new PlayerRequestGate());
        operations.armed = true;
        service.execute(change == Change.LEAVE ? MEMBER : OWNER, arguments(change), replies::add);
        assertTrue(operations.triggered);
        assertTrue(replies.getLast().contains("结果待确认"));
        assertFalse(replies.getLast().contains("旧状态仍有效"));
        Map<String, String> visible = snapshot();
        if (fault == Fault.BEFORE) assertEquals(before, visible);
        else assertNotEquals(before, visible);
        var failure = assertThrows(EcologyGroupStore.CommitUncertainException.class, service::requireAvailable);
        for (Operation action : List.<Operation>of(store::loadAll, () -> store.load(OTHER), () -> store.load(GROUP),
                () -> store.save(original), () -> store.delete(OTHER),
                () -> commands.execute(OWNER, new String[] {"list"}),
                () -> commands.execute(OWNER, new String[] {"create"}),
                () -> commands.execute(OWNER, new String[] {"add", OTHER.toString(), MEMBER.toString()}),
                () -> commands.groupsFor(OWNER)))
            assertSame(failure, assertThrows(EcologyGroupStore.CommitUncertainException.class, action::run));
        service.execute(OWNER, new String[] {"status", OTHER.toString()}, replies::add);
        assertTrue(replies.getLast().contains("已暂停"));
        service.inspect(MEMBER, ignored -> fail("Returned stale roster"), replies::add);
        assertTrue(replies.getLast().contains("已暂停"));
        assertTrue(warnings.stream().anyMatch(message -> message.contains("storage paused")));
        assertEquals(visible, snapshot());
        service.close();

        EcologyGroupStore restarted = new EcologyGroupStore(directory);
        SharedEcologyCommands restored = new SharedEcologyCommands(restarted);
        List<EcologyGroupRecord> recovered = restored.groupsFor(OWNER);
        assertEquals(change == Change.CREATE && fault != Fault.BEFORE ? 3
                : change == Change.DISBAND && fault != Fault.BEFORE ? 1 : 2, recovered.size());
        assertEquals(group(OTHER), restarted.load(OTHER).orElseThrow());
        if (change != Change.DISBAND || fault == Fault.BEFORE) {
            EcologyGroupRecord value = restarted.load(GROUP).orElseThrow();
            EcologyGroupRecord expected = original;
            if (fault != Fault.BEFORE) expected = switch (change) {
                case STEP -> advanced(original);
                case ADD -> original.addMember(OWNER, GUEST);
                case REMOVE, LEAVE -> original.removeMember(OWNER, MEMBER);
                default -> original;
            };
            assertEquals(expected, value);
            if (change == Change.STEP && fault != Fault.BEFORE)
                assertThrows(IllegalArgumentException.class, () -> restored.execute(OWNER, arguments(change)));
        } else assertTrue(restarted.load(GROUP).isEmpty());
        assertEquals(visible, snapshot(), "Restart reads must not resurrect deleted groups or rewrite commits");
    }

    @Test
    void eachSaveAndDeleteFlushesItsDirectoryBeforeReturning() throws IOException {
        List<String> commits = new ArrayList<>();
        EcologyGroupStore store = new EcologyGroupStore(directory, new EcologyGroupStore.FileOperations() {
            String pending;
            @Override void move(Path temporary, Path target) throws IOException {
                assertNull(pending); assertTrue(Files.size(temporary) > 73);
                super.move(temporary, target); pending = "save";
            }
            @Override void remove(Path target) throws IOException {
                assertNull(pending); super.remove(target); pending = "delete";
            }
            @Override void forceDirectory(Path path) throws IOException {
                super.forceDirectory(path);
                if (pending != null) {
                    assertEquals(directory.resolve("ecology-groups"), path);
                    commits.add(pending); pending = null;
                }
            }
        });
        store.save(group(GROUP)); assertEquals(List.of("save"), commits);
        store.save(advanced(group(GROUP))); assertEquals(List.of("save", "save"), commits);
        store.delete(GROUP); assertEquals(List.of("save", "save", "delete"), commits);
        store.delete(GROUP); assertEquals(List.of("save", "save", "delete"), commits);
    }

    @Test
    void unsupportedAtomicMoveRetainsOldStateAndCanRetryWithoutFallback() throws IOException {
        new EcologyGroupStore(directory).save(group(GROUP));
        AtomicBoolean fail = new AtomicBoolean(true);
        EcologyGroupStore store = new EcologyGroupStore(directory, new EcologyGroupStore.FileOperations() {
            @Override void move(Path temporary, Path target) throws IOException {
                if (fail.getAndSet(false)) throw new AtomicMoveNotSupportedException(temporary.toString(), target.toString(), "fixture");
                super.move(temporary, target);
            }
        });
        Map<String, String> before = snapshot();
        IOException failure = assertThrows(IOException.class, () -> store.save(advanced(group(GROUP))));
        assertFalse(failure instanceof EcologyGroupStore.CommitUncertainException);
        assertEquals(before, snapshot()); assertEquals(group(GROUP), store.load(GROUP).orElseThrow());
        store.save(advanced(group(GROUP)));
        assertEquals(advanced(group(GROUP)), store.load(GROUP).orElseThrow());
    }

    @ParameterizedTest @ValueSource(strings = {"load", "list", "save", "delete"})
    void failedPrecommitOrRecoveryBarrierDoesNotMutateRecordsAndAllowsRetry(String operation) throws IOException {
        new EcologyGroupStore(directory).save(group(GROUP));
        AtomicBoolean fail = new AtomicBoolean(true);
        EcologyGroupStore store = new EcologyGroupStore(directory, new EcologyGroupStore.FileOperations() {
            @Override void forceDirectory(Path path) throws IOException {
                if (fail.getAndSet(false)) throw new IOException("precommit failure");
                super.forceDirectory(path);
            }
        });
        Operation action = switch (operation) {
            case "load" -> () -> store.load(GROUP);
            case "list" -> store::loadAll;
            case "save" -> () -> store.save(advanced(group(GROUP)));
            case "delete" -> () -> store.delete(GROUP);
            default -> throw new AssertionError();
        };
        Map<String, String> before = snapshot();
        IOException failure = assertThrows(IOException.class, action::run);
        assertFalse(failure instanceof EcologyGroupStore.CommitUncertainException);
        store.requireAvailable(); assertEquals(before, snapshot());
        action.run();
        if (operation.equals("load") || operation.equals("list")) assertEquals(before, snapshot());
        else assertNotEquals(before, snapshot());
    }

    @Test
    void failedNewParentSyncIsRetriedBeforeCreatingTheNextChild() throws IOException {
        Path data = directory.resolve("new/parent/plugin");
        AtomicBoolean fail = new AtomicBoolean(true), retried = new AtomicBoolean();
        EcologyGroupStore store = new EcologyGroupStore(data, new EcologyGroupStore.FileOperations() {
            @Override void forceDirectory(Path path) throws IOException {
                if (path.equals(directory)) {
                    if (fail.getAndSet(false)) throw new IOException("parent sync failed");
                    retried.set(true);
                }
                super.forceDirectory(path);
            }
        });
        assertThrows(IOException.class, () -> store.save(group(GROUP)));
        assertTrue(Files.isDirectory(directory.resolve("new")));
        assertFalse(Files.exists(directory.resolve("new/parent")));
        store.requireAvailable(); store.save(group(GROUP)); assertTrue(retried.get());
        assertEquals(group(GROUP), new EcologyGroupStore(data).load(GROUP).orElseThrow());
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void pluginDirectoryLinksCannotReadSaveOrDeleteGroups(boolean dangling) throws IOException {
        Path data = directory.resolve("plugin"), backup = directory.resolve("backup");
        EcologyGroupStore store = new EcologyGroupStore(data); store.save(group(GROUP));
        Files.move(data, backup);
        Files.createSymbolicLink(data, dangling ? directory.resolve("missing") : backup);
        assertThrows(IOException.class, store::loadAll);
        assertThrows(IOException.class, () -> store.load(GROUP));
        assertThrows(IOException.class, () -> store.save(advanced(group(GROUP))));
        assertThrows(IOException.class, () -> store.delete(GROUP));
        store.requireAvailable(); Files.delete(data); Files.move(backup, data);
        assertEquals(group(GROUP), store.load(GROUP).orElseThrow());
    }

    private static String[] arguments(Change change) {
        return switch (change) {
            case CREATE -> new String[] {"create"};
            case STEP -> new String[] {"step", GROUP.toString(), "0"};
            case ADD -> new String[] {"add", GROUP.toString(), GUEST.toString()};
            case REMOVE -> new String[] {"remove", GROUP.toString(), MEMBER.toString()};
            case LEAVE -> new String[] {"leave", GROUP.toString()};
            case DISBAND -> new String[] {"disband", GROUP.toString()};
        };
    }

    private static EcologyGroupRecord group(UUID id) {
        try (var world = new EcologyWorld(EcologySession.sharedSettings(id))) {
            return new EcologyGroupRecord(id, OWNER, List.of(OWNER, MEMBER), world.checkpoint());
        }
    }

    private static EcologyGroupRecord advanced(EcologyGroupRecord group) {
        try (var world = EcologyWorld.restore(group.checkpoint())) {
            world.step(); return group.withCheckpoint(world.checkpoint());
        }
    }

    private Map<String, String> snapshot() throws IOException {
        Map<String, String> values = new TreeMap<>();
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.filter(Files::isRegularFile).toList())
                values.put(directory.relativize(path).toString(), java.util.HexFormat.of().formatHex(Files.readAllBytes(path)));
        }
        return values;
    }

    private static Stream<Arguments> changesAndFaults() {
        return Stream.of(Change.values()).flatMap(change -> Stream.of(Fault.values()).map(fault -> Arguments.of(change, fault)));
    }

    private static final class FaultOperations extends EcologyGroupStore.FileOperations {
        final boolean deletion;
        final Fault fault;
        boolean armed, triggered;
        Path pending;
        FaultOperations(boolean deletion, Fault fault) { this.deletion = deletion; this.fault = fault; }
        @Override void move(Path temporary, Path target) throws IOException {
            if (armed && !deletion && fault == Fault.BEFORE) failNow();
            super.move(temporary, target);
            if (armed && !deletion && fault == Fault.AFTER) failNow();
            if (armed && !deletion && fault == Fault.DIRECTORY) pending = target.getParent();
        }
        @Override void remove(Path target) throws IOException {
            if (armed && deletion && fault == Fault.BEFORE) failNow();
            super.remove(target);
            if (armed && deletion && fault == Fault.AFTER) failNow();
            if (armed && deletion && fault == Fault.DIRECTORY) pending = target.getParent();
        }
        @Override void forceDirectory(Path path) throws IOException {
            if (path.equals(pending)) failNow();
            super.forceDirectory(path);
        }
        private void failNow() throws IOException { triggered = true; throw new IOException("injected " + fault); }
    }

    @FunctionalInterface private interface Operation { void run() throws IOException; }
}
