package dev.stargenesis.paper;

import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.sim.ArenaMatchWorld.Action;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class ArenaStorageDurabilityTest {
    private static final UUID HOST = new UUID(0, 1), MEMBER = new UUID(0, 2), BLUE = new UUID(0, 3), PEER = new UUID(0, 4);
    private static final UUID GUEST = new UUID(0, 5), ROOM = new UUID(0, 100), OTHER = new UUID(0, 101);
    @TempDir Path directory;
    enum Fault { BEFORE, AFTER, DIRECTORY }
    enum Change { CREATE, JOIN, LEAVE, KICK, START, ACTION, TURN, TIMEOUT, STOP, HOST_LEAVE }

    @ParameterizedTest @MethodSource("changesAndFaults")
    void uncertainCommitsFenceCommandsCachedViewsPeersAndTimeoutsUntilRestart(Change change, Fault fault) throws Exception {
        ArenaRuleset rules = starter();
        PublishedDesignStore releases = new PublishedDesignStore(directory.resolve("published"), new DesignCodec());
        releases.seedBundled(rules);
        ArenaRoom original = room(change, rules);
        ArenaRoom other = new ArenaRoom(OTHER, new UUID(0, 90), rules);
        ArenaRoomStore initial = new ArenaRoomStore(directory);
        initial.save(original.checkpoint()); initial.save(other.checkpoint());
        var before = snapshot();
        FaultOperations operations = new FaultOperations(change == Change.STOP || change == Change.HOST_LEAVE, fault);
        ArenaRoomStore store = new ArenaRoomStore(directory, operations);
        LinkedBlockingQueue<Runnable> queue = new LinkedBlockingQueue<>();
        AtomicReference<Runnable> maintenance = new AtomicReference<>();
        AtomicLong clock = new AtomicLong(1);
        List<String> messages = new ArrayList<>(), notifications = new ArrayList<>(), warnings = new ArrayList<>();
        Logger logger = Logger.getAnonymousLogger(); logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override public void publish(LogRecord record) { warnings.add(record.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        });
        var environment = new ArenaMatchService.Environment(queue::add, maintenance::set,
                (player, message) -> notifications.add(message), logger, clock::get);
        ArenaMatchService service = new ArenaMatchService(releases, store,
                new ArenaNetworkPolicy("local", ""), null, environment);
        service.start();
        drain(service, queue);
        service.setRemoteNotifications((player, message) -> notifications.add(message));
        operations.armed = true;
        long commitTime = change == Change.TIMEOUT ? 31_000_000_000L : 2_000_000_000L;
        clock.set(commitTime);
        switch (change) {
            case CREATE -> service.createRoom(GUEST, original.release(), messages::add);
            case JOIN -> service.join(ROOM, PEER, "blue:2", messages::add);
            case LEAVE -> service.leave(ROOM, MEMBER, messages::add);
            case KICK -> service.kick(ROOM, HOST, MEMBER, messages::add);
            case START -> service.startRoom(ROOM, HOST, messages::add);
            case ACTION -> service.act(ROOM, HOST, 0, Action.WAIT, messages::add);
            case TURN -> service.act(ROOM, PEER, 0, Action.WAIT, messages::add);
            case TIMEOUT -> maintenance.get().run();
            case STOP -> service.stop(ROOM, HOST, messages::add);
            case HOST_LEAVE -> service.leave(ROOM, HOST, messages::add);
        }
        drain(service, queue);
        assertTrue(operations.triggered, messages.toString());
        if (change != Change.TIMEOUT) {
            assertTrue(messages.getLast().contains("结果待确认"));
            assertFalse(messages.getLast().contains("旧状态仍有效"));
        }
        assertTrue(warnings.stream().anyMatch(message -> message.contains("storage paused")));
        assertTrue(notifications.isEmpty(), "Uncertain commits must not notify participants of success");
        var visible = snapshot();
        if (fault == Fault.BEFORE) assertEquals(before, visible); else assertNotEquals(before, visible);
        var failure = assertThrows(ArenaRoomStore.CommitUncertainException.class, store::requireAvailable);
        operations.armed = false;
        for (Operation operation : List.<Operation>of(store::loadAll, () -> store.save(original.checkpoint()),
                () -> store.save(other.checkpoint()), () -> store.delete(OTHER), () -> store.delete(UUID.randomUUID())))
            assertSame(failure, assertThrows(ArenaRoomStore.CommitUncertainException.class, operation::run));
        for (Runnable action : List.<Runnable>of(
                () -> service.status(ROOM, HOST, messages::add),
                () -> service.listRooms(HOST, 1, messages::add),
                () -> service.roster(ROOM, HOST, 1, messages::add),
                () -> service.spectate(ROOM, HOST, messages::add),
                () -> service.createRoom(GUEST, original.release(), messages::add),
                () -> service.act(ROOM, HOST, 0, Action.WAIT, messages::add),
                () -> service.stop(OTHER, new UUID(0, 90), messages::add))) {
            clock.addAndGet(1_000_000_000L); messages.clear(); action.run(); drain(service, queue);
            assertEquals(1, messages.size()); assertTrue(messages.getFirst().contains("存储已暂停"));
        }
        clock.addAndGet(1_000_000_000L); messages.clear();
        service.executeRelayed(HOST, ArenaRelayCommand.parse(List.of("match", ROOM.toString())),
                System.currentTimeMillis() + 30_000, messages::add);
        drain(service, queue);
        assertEquals(1, messages.size()); assertNull(messages.getFirst(), "The source retains its unacknowledged request");
        int calls = operations.calls;
        clock.addAndGet(100_000_000_000L);
        maintenance.get().run(); maintenance.get().run();
        service.closeAll();
        assertEquals(calls, operations.calls, "Paused maintenance must not attempt another commit");
        assertEquals(visible, snapshot()); assertTrue(notifications.isEmpty());

        List<ArenaRoom.Data> recovered = new ArenaRoomStore(directory).loadAll();
        assertEquals(other.checkpoint(), recovered.stream().filter(data -> data.id().equals(OTHER)).findFirst().orElseThrow());
        if (fault == Fault.BEFORE) {
            assertEquals(original.checkpoint(), recovered.stream().filter(data -> data.id().equals(ROOM)).findFirst().orElseThrow());
            assertEquals(2, recovered.size());
        } else if (change == Change.STOP || change == Change.HOST_LEAVE) {
            assertEquals(List.of(other.checkpoint()), recovered);
        } else if (change == Change.CREATE) {
            assertEquals(3, recovered.size());
            var created = recovered.stream().filter(data -> !List.of(ROOM, OTHER).contains(data.id())).findFirst().orElseThrow();
            assertEquals(GUEST, created.host()); assertFalse(created.started()); assertEquals(original.release(), created.release());
        } else {
            ArenaRoom expected = original.copy();
            switch (change) {
                case JOIN -> expected.join(PEER, "blue:2");
                case LEAVE -> expected.leave(MEMBER);
                case KICK -> expected.kick(HOST, MEMBER);
                case START -> expected.start(HOST, commitTime);
                case ACTION -> expected.submit(HOST, 0, Action.WAIT, commitTime);
                case TURN -> expected.submit(PEER, 0, Action.WAIT, commitTime);
                case TIMEOUT -> expected.expire(commitTime);
                default -> throw new AssertionError();
            }
            ArenaRoom.Data data = recovered.stream().filter(value -> value.id().equals(ROOM)).findFirst().orElseThrow();
            assertEquals(expected.checkpoint(), data);
            ArenaRoom restored = ArenaRoom.restore(data, rules, clock.get());
            assertEquals(expected.snapshot(), restored.snapshot());
            if (change == Change.TURN || change == Change.TIMEOUT)
                assertThrows(IllegalStateException.class, () -> restored.submit(HOST, 0, Action.WAIT, clock.get()));
        }
        assertEquals(visible, snapshot(), "Recovery must not rewrite records or resurrect deleted rooms");
    }

    @Test
    void eachWriteAndDeleteCompletesDirectorySyncBeforeReturning() throws IOException {
        List<String> commits = new ArrayList<>();
        ArenaRoomStore store = new ArenaRoomStore(directory, new ArenaRoomStore.FileOperations() {
            String pending;
            @Override void move(Path temporary, Path target) throws IOException {
                assertNull(pending); super.move(temporary, target); pending = "save";
            }
            @Override void remove(Path target) throws IOException {
                assertNull(pending); super.remove(target); pending = "delete";
            }
            @Override void forceDirectory(Path path) throws IOException {
                super.forceDirectory(path);
                if (pending != null) {
                    assertEquals(directory.resolve("arena-matches"), path);
                    commits.add(pending); pending = null;
                }
            }
        });
        ArenaRoom room = room(Change.START, starter());
        store.save(room.checkpoint()); assertEquals(List.of("save"), commits);
        room.start(HOST, 1); store.save(room.checkpoint()); assertEquals(List.of("save", "save"), commits);
        store.delete(ROOM); assertEquals(List.of("save", "save", "delete"), commits);
        store.delete(ROOM); assertEquals(List.of("save", "save", "delete"), commits);
        assertTrue(store.loadAll().isEmpty());
    }

    @Test
    void unsupportedAtomicMoveKeepsOldRecordAndCanRetryWithoutFallback() throws IOException {
        ArenaRoom room = room(Change.START, starter());
        new ArenaRoomStore(directory).save(room.checkpoint());
        var before = snapshot();
        AtomicBoolean fail = new AtomicBoolean(true);
        ArenaRoomStore store = new ArenaRoomStore(directory, new ArenaRoomStore.FileOperations() {
            @Override void move(Path temporary, Path target) throws IOException {
                if (fail.getAndSet(false)) throw new AtomicMoveNotSupportedException(temporary.toString(), target.toString(), "fixture");
                super.move(temporary, target);
            }
        });
        room.start(HOST, 1);
        IOException failure = assertThrows(IOException.class, () -> store.save(room.checkpoint()));
        assertFalse(failure instanceof ArenaRoomStore.CommitUncertainException);
        store.requireAvailable(); assertEquals(before, snapshot());
        store.save(room.checkpoint()); assertEquals(List.of(room.checkpoint()), store.loadAll());
    }

    @ParameterizedTest @ValueSource(strings = {"load", "save", "delete"})
    void precommitAndRecoverySyncFailuresLeaveRecordsIntactAndRetryable(String operation) throws IOException {
        ArenaRoom room = room(Change.START, starter());
        new ArenaRoomStore(directory).save(room.checkpoint());
        AtomicBoolean fail = new AtomicBoolean(true);
        ArenaRoomStore store = new ArenaRoomStore(directory, new ArenaRoomStore.FileOperations() {
            @Override void forceDirectory(Path path) throws IOException {
                if (fail.getAndSet(false)) throw new IOException("precommit sync failure");
                super.forceDirectory(path);
            }
        });
        room.start(HOST, 1);
        Operation action = switch (operation) {
            case "load" -> store::loadAll;
            case "save" -> () -> store.save(room.checkpoint());
            case "delete" -> () -> store.delete(ROOM);
            default -> throw new AssertionError();
        };
        var before = snapshot();
        IOException failure = assertThrows(IOException.class, action::run);
        assertFalse(failure instanceof ArenaRoomStore.CommitUncertainException);
        store.requireAvailable(); assertEquals(before, snapshot()); action.run();
        if (operation.equals("load")) assertEquals(before, snapshot()); else assertNotEquals(before, snapshot());
    }

    @Test
    void failedParentSyncIsRetriedBeforeCreatingTheNextChild() throws IOException {
        Path data = directory.resolve("new/parent/plugin");
        AtomicBoolean fail = new AtomicBoolean(true), retried = new AtomicBoolean();
        ArenaRoomStore store = new ArenaRoomStore(data, new ArenaRoomStore.FileOperations() {
            @Override void forceDirectory(Path path) throws IOException {
                if (path.equals(directory)) {
                    if (fail.getAndSet(false)) throw new IOException("parent sync failed");
                    retried.set(true);
                }
                super.forceDirectory(path);
            }
        });
        ArenaRoom room = room(Change.START, starter());
        assertThrows(IOException.class, () -> store.save(room.checkpoint()));
        assertTrue(Files.isDirectory(directory.resolve("new")));
        assertFalse(Files.exists(directory.resolve("new/parent")));
        store.requireAvailable(); store.save(room.checkpoint()); assertTrue(retried.get());
        assertEquals(List.of(room.checkpoint()), new ArenaRoomStore(data).loadAll());
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void pluginDirectoryLinksCannotReadSaveOrDeleteRooms(boolean dangling) throws IOException {
        Path data = directory.resolve("plugin"), backup = directory.resolve("backup");
        ArenaRoom room = room(Change.START, starter());
        ArenaRoomStore store = new ArenaRoomStore(data); store.save(room.checkpoint());
        Files.move(data, backup); Files.createSymbolicLink(data, dangling ? directory.resolve("missing") : backup);
        assertThrows(IOException.class, store::loadAll);
        assertThrows(IOException.class, () -> store.save(room.checkpoint()));
        assertThrows(IOException.class, () -> store.delete(ROOM));
        store.requireAvailable(); Files.delete(data); Files.move(backup, data);
        assertEquals(List.of(room.checkpoint()), store.loadAll());
    }

    private static ArenaRoom room(Change change, ArenaRuleset rules) {
        ArenaRoom room = new ArenaRoom(ROOM, HOST, rules);
        room.join(HOST, "red:1"); room.join(MEMBER, "red:2"); room.join(BLUE, "blue:1");
        if (change != Change.JOIN) room.join(PEER, "blue:2");
        if (List.of(Change.ACTION, Change.TURN, Change.TIMEOUT).contains(change)) room.start(HOST, 1);
        if (change == Change.TURN) {
            room.submit(HOST, 0, Action.WAIT, 1); room.submit(MEMBER, 0, Action.WAIT, 1); room.submit(BLUE, 0, Action.WAIT, 1);
        }
        return room;
    }

    private static ArenaRuleset starter() throws IOException {
        try (var input = ArenaStorageDurabilityTest.class.getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            assertNotNull(input);
            return (ArenaRuleset) new DesignCodec().load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static void drain(ArenaMatchService service, LinkedBlockingQueue<Runnable> queue) throws InterruptedException {
        AtomicBoolean completed = new AtomicBoolean();
        service.status(ROOM, new UUID(0, 999), ignored -> completed.set(true));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!completed.get()) {
            Runnable action = queue.poll(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            assertNotNull(action, "Arena worker did not complete its preceding requests");
            action.run();
        }
    }

    private Map<String, String> snapshot() throws IOException {
        Map<String, String> values = new TreeMap<>();
        try (var files = Files.walk(directory)) {
            for (Path path : files.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".match")).toList())
                values.put(directory.relativize(path).toString(), java.util.HexFormat.of().formatHex(Files.readAllBytes(path)));
        }
        return values;
    }

    private static Stream<Arguments> changesAndFaults() {
        return Stream.of(Change.values()).flatMap(change -> Stream.of(Fault.values()).map(fault -> Arguments.of(change, fault)));
    }

    private static final class FaultOperations extends ArenaRoomStore.FileOperations {
        final boolean deletion;
        final Fault fault;
        boolean armed, triggered;
        Path pending;
        int calls;
        FaultOperations(boolean deletion, Fault fault) { this.deletion = deletion; this.fault = fault; }
        @Override void move(Path temporary, Path target) throws IOException {
            calls++;
            if (armed && !deletion && fault == Fault.BEFORE) failNow();
            super.move(temporary, target);
            if (armed && !deletion && fault == Fault.AFTER) failNow();
            if (armed && !deletion && fault == Fault.DIRECTORY) pending = target.getParent();
        }
        @Override void remove(Path target) throws IOException {
            calls++;
            if (armed && deletion && fault == Fault.BEFORE) failNow();
            super.remove(target);
            if (armed && deletion && fault == Fault.AFTER) failNow();
            if (armed && deletion && fault == Fault.DIRECTORY) pending = target.getParent();
        }
        @Override void forceDirectory(Path path) throws IOException {
            calls++;
            if (path.equals(pending)) failNow();
            super.forceDirectory(path);
        }
        private void failNow() throws IOException { triggered = true; throw new IOException("injected " + fault); }
    }

    @FunctionalInterface private interface Operation { void run() throws IOException; }
}
