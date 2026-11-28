package dev.stargenesis.paper;

import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.sim.ArenaMatchWorld.Action;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.*;

class ArenaStorageAccessTest {
    private static final UUID ROOM = new UUID(0, 61), HOST = new UUID(0, 62);
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"", "arena-matches"})
    void inaccessibleDirectoriesNeverRestoreAsEmptyAndPreserveRoom(String parent) throws Exception {
        Fixture fixture = new Fixture();
        byte[] original = Files.readAllBytes(record());
        withDeniedSearch(directory.resolve(parent), () -> {
            assertUnreadable(fixture.store);
            assertThrows(IOException.class, () -> fixture.store.save(fixture.room.checkpoint()));
            assertThrows(IOException.class, () -> fixture.store.delete(ROOM));
        });
        fixture.assertRestored(original);
    }

    @Test
    void unreadableRoomDoesNotDisappearFromRecovery() throws Exception {
        Fixture fixture = new Fixture();
        byte[] original = Files.readAllBytes(record());
        assumeTrue(Files.getFileStore(record()).supportsFileAttributeView("posix"));
        var mode = Files.getPosixFilePermissions(record());
        try {
            Files.setPosixFilePermissions(record(), PosixFilePermissions.fromString("---------"));
            assumeFalse(Files.isReadable(record()), "Requires a user subject to POSIX permissions");
            assertUnreadable(fixture.store);
        } finally { Files.setPosixFilePermissions(record(), mode); }
        fixture.assertRestored(original);
    }

    @Test
    void unreadableLocalRoomsCannotSatisfyTheGatewayMigrationGuard() throws Exception {
        Fixture fixture = new Fixture();
        ArenaNetworkPolicy gateway = new ArenaNetworkPolicy("hub_a", "hub_b");
        assertThrows(IllegalStateException.class, () -> gateway.requireStoredRoomsAllowed(fixture.store.loadAll().size()));
        byte[] original = Files.readAllBytes(record());
        withDeniedSearch(directory, () -> assertThrows(AccessDeniedException.class,
                () -> gateway.requireStoredRoomsAllowed(fixture.store.loadAll().size())));
        assertThrows(IllegalStateException.class, () -> gateway.requireStoredRoomsAllowed(fixture.store.loadAll().size()));
        fixture.assertRestored(original);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void recordSymlinksRejectRecoverySaveAndDelete(boolean dangling) throws Exception {
        Fixture fixture = new Fixture();
        byte[] original = Files.readAllBytes(record());
        Path saved = directory.resolve("original.match");
        Files.move(record(), saved);
        try {
            Files.createSymbolicLink(record(), dangling ? directory.resolve("missing.match") : saved);
            assertUnreadable(fixture.store);
            assertThrows(IOException.class, () -> fixture.store.save(fixture.room.checkpoint()));
            assertThrows(IOException.class, () -> fixture.store.delete(ROOM));
            assertTrue(Files.isSymbolicLink(record()));
            assertArrayEquals(original, Files.readAllBytes(saved));
        } finally {
            Files.deleteIfExists(record());
            Files.move(saved, record());
        }
        fixture.assertRestored(original);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void directorySymlinksCannotDeleteTheirTargetOrReportMissingRoomSuccess(boolean dangling) throws Exception {
        Fixture fixture = new Fixture();
        Path rooms = record().getParent(), saved = directory.resolve("saved-rooms");
        byte[] original = Files.readAllBytes(record());
        Files.move(rooms, saved);
        try {
            Files.createSymbolicLink(rooms, dangling ? directory.resolve("missing-rooms") : saved);
            assertThrows(IOException.class, () -> fixture.store.delete(ROOM));
            assertThrows(IOException.class, () -> fixture.store.delete(new UUID(0, 99)));
            assertTrue(Files.isSymbolicLink(rooms));
            assertArrayEquals(original, Files.readAllBytes(saved.resolve(record().getFileName())));
        } finally {
            Files.delete(rooms); Files.move(saved, rooms);
        }
        fixture.assertRestored(original);
        fixture.store.delete(ROOM);
        assertTrue(fixture.store.loadAll().isEmpty());
    }

    @Test
    void regularFileInPlaceOfRoomDirectoryRejectsDeletion() throws Exception {
        Fixture fixture = new Fixture(); Path rooms = record().getParent(), saved = directory.resolve("saved-rooms");
        byte[] original = Files.readAllBytes(record()); Files.move(rooms, saved);
        try {
            Files.writeString(rooms, "not a room directory");
            assertThrows(IOException.class, () -> fixture.store.delete(ROOM));
            assertEquals("not a room directory", Files.readString(rooms));
        } finally { Files.delete(rooms); Files.move(saved, rooms); }
        fixture.assertRestored(original);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 127, 32769})
    void invalidFileSizesRejectTheEntireRoomLoad(int size) throws Exception {
        Fixture fixture = new Fixture();
        Files.write(record(), new byte[size]);
        assertUnreadable(fixture.store);
        assertEquals(size, Files.size(record()));
    }

    @Test
    void directoryAtRecordPathIsNeverReadReplacedOrDeleted() throws Exception {
        Fixture fixture = new Fixture();
        Files.delete(record()); Files.createDirectory(record());
        assertUnreadable(fixture.store);
        assertThrows(IOException.class, () -> fixture.store.save(fixture.room.checkpoint()));
        assertThrows(IOException.class, () -> fixture.store.delete(ROOM));
        assertTrue(Files.isDirectory(record()));
    }

    @Test
    void genuinelyMissingDirectoryStillAllowsFirstCreationAndDeletion() throws Exception {
        ArenaRoomStore store = new ArenaRoomStore(directory.resolve("new-data"));
        assertTrue(store.loadAll().isEmpty());
        new ArenaNetworkPolicy("hub_a", "hub_b").requireStoredRoomsAllowed(store.loadAll().size());
        ArenaRoom room = new ArenaRoom(ROOM, HOST, starter());
        store.save(room.checkpoint());
        assertEquals(List.of(room.checkpoint()), store.loadAll());
        store.delete(ROOM); store.delete(ROOM);
        assertTrue(store.loadAll().isEmpty());
    }

    @Test
    void fileIdentityMismatchRejectsLoadWithoutChangingTheCheckpoint() throws Exception {
        Fixture fixture = new Fixture();
        Path renamed = record().resolveSibling(new UUID(0, 99) + ".match");
        byte[] original = Files.readAllBytes(record());
        Files.move(record(), renamed);
        assertUnreadable(fixture.store);
        assertArrayEquals(original, Files.readAllBytes(renamed));
    }

    private void withDeniedSearch(Path blocked, Runnable assertions) throws IOException {
        assumeTrue(Files.getFileStore(blocked).supportsFileAttributeView("posix"));
        var mode = Files.getPosixFilePermissions(blocked);
        try {
            Files.setPosixFilePermissions(blocked, PosixFilePermissions.fromString("rw-------"));
            assumeFalse(Files.isReadable(record()), "Requires a user subject to POSIX permissions");
            assertions.run();
        } finally { Files.setPosixFilePermissions(blocked, mode); }
    }

    private static void assertUnreadable(ArenaRoomStore store) {
        Exception failure = assertThrows(Exception.class, store::loadAll);
        if (failure instanceof IllegalStateException) assertInstanceOf(IOException.class, failure.getCause());
        else assertInstanceOf(IOException.class, failure);
    }

    private Path record() { return directory.resolve("arena-matches").resolve(ROOM + ".match"); }

    private static ArenaRuleset starter() throws IOException {
        try (var input = ArenaStorageAccessTest.class.getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            assertNotNull(input);
            return (ArenaRuleset) new DesignCodec().load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private final class Fixture {
        final ArenaRoomStore store = new ArenaRoomStore(directory);
        final ArenaRuleset rules = starter();
        final ArenaRoom room = new ArenaRoom(ROOM, HOST, rules);
        Fixture() throws IOException {
            room.join(HOST, "red:1");
            room.join(new UUID(0, 63), "red:2");
            room.join(new UUID(0, 64), "blue:1");
            room.join(new UUID(0, 65), "blue:2");
            room.start(HOST, 10);
            room.submit(HOST, 0, Action.WAIT, 10);
            store.save(room.checkpoint());
        }
        void assertRestored(byte[] original) throws IOException {
            assertArrayEquals(original, Files.readAllBytes(record()));
            ArenaRoom.Data loaded = new ArenaRoomStore(directory).loadAll().getFirst();
            assertEquals(room.checkpoint(), loaded);
            ArenaRoom restored = ArenaMatchService.restoreRooms(
                    List.of(new ArenaMatchService.PendingRoom(loaded, rules)), 20).get(ROOM);
            assertEquals(room.snapshot(), restored.snapshot());
            assertEquals(1, restored.submittedCount());
        }
    }
}
