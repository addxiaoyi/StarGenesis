package dev.stargenesis.paper;

import dev.stargenesis.sim.EcologyWorld;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.*;

class EcologyStorageAccessTest {
    @TempDir Path directory;
    private static final UUID GROUP = UUID.fromString("00000000-0000-0000-0000-000000000710");
    private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-000000000711");
    private static final UUID MEMBER = UUID.fromString("00000000-0000-0000-0000-000000000712");
    private static final UUID GUEST = UUID.fromString("00000000-0000-0000-0000-000000000713");

    @ParameterizedTest
    @ValueSource(strings = {"", "ecology-groups"})
    void inaccessibleDirectoryRejectsReadsWritesAndDeletion(String parent) throws Exception {
        Fixture f = new Fixture();
        withMode(directory.resolve(parent), "rw-------", f.path, f::assertAllOperationsFail);
        f.assertRestored();
    }

    @Test
    void unreadableRecordCannotRestoreAnEmptyOrPartialGroupSet() throws Exception {
        Fixture f = new Fixture();
        withMode(f.path, "---------", f.path, () -> {
            assertThrows(IOException.class, () -> f.store.load(GROUP));
            assertThrows(IOException.class, f.store::loadAll);
            assertThrows(IOException.class, () -> new SharedEcologyCommands(directory));
        });
        f.assertRestored();
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void directoryAndRecordLinksRejectReadSaveAndDelete(boolean root, boolean dangling) throws Exception {
        Fixture f = new Fixture();
        withLink(f, root, dangling, f::assertAllOperationsFail);
        f.assertRestored();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void wrongPathTypeCannotBeReadSavedOrDeleted(boolean root) throws Exception {
        Fixture f = new Fixture(); Path target = root ? f.path.getParent() : f.path;
        Path saved = directory.resolve("wrong-type-backup"); Files.move(target, saved);
        try {
            if (root) Files.writeString(target, "not a directory");
            else Files.createDirectory(target);
            f.assertAllOperationsFail();
            assertEquals(root, Files.isRegularFile(target));
        } finally { Files.delete(target); Files.move(saved, target); }
        f.assertRestored();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void emptyAndOversizeRecordsHaveCheckedReadFailures(boolean oversized) throws Exception {
        Fixture f = new Fixture();
        Files.write(f.path, new byte[oversized ? EcologyGroupCodec.MAX_ENCODED_BYTES + 1 : 0]);
        assertThrows(IOException.class, () -> f.store.load(GROUP));
        assertThrows(IOException.class, f.store::loadAll);
    }

    @Test
    void corruptCheckpointRejectsStartupWithCheckedFailure() throws Exception {
        Fixture f = new Fixture(); byte[] damaged = f.encoded.clone(); damaged[damaged.length - 1] ^= 1;
        Files.write(f.path, damaged);
        assertThrows(IOException.class, () -> f.store.load(GROUP));
        assertThrows(IOException.class, () -> new SharedEcologyCommands(directory));
        assertArrayEquals(damaged, Files.readAllBytes(f.path));
    }

    @Test
    void recordIdentityMustMatchItsFilename() throws Exception {
        Fixture f = new Fixture(); UUID wrong = UUID.fromString("00000000-0000-0000-0000-000000000799");
        Path renamed = f.path.resolveSibling(wrong + ".eco"); Files.move(f.path, renamed);
        assertThrows(IOException.class, () -> f.store.load(wrong));
        assertThrows(IOException.class, f.store::loadAll);
        assertArrayEquals(f.encoded, Files.readAllBytes(renamed));
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void linkFaultCannotAdvanceCachedWorldChangeRosterOrDisband(boolean root, boolean dangling) throws Exception {
        Fixture f = new Fixture(); SharedEcologyCommands commands = new SharedEcologyCommands(directory);
        withLink(f, root, dangling, () -> {
            assertThrows(IOException.class, () -> commands.execute(OWNER, new String[]{"step", GROUP.toString(), "0"}));
            assertThrows(IOException.class, () -> commands.execute(OWNER, new String[]{"add", GROUP.toString(), GUEST.toString()}));
            assertThrows(IOException.class, () -> commands.execute(OWNER, new String[]{"remove", GROUP.toString(), MEMBER.toString()}));
            assertThrows(IOException.class, () -> commands.execute(MEMBER, new String[]{"leave", GROUP.toString()}));
            assertThrows(IOException.class, () -> commands.execute(OWNER, new String[]{"disband", GROUP.toString()}));
            assertEquals(List.of(f.initial), commands.groupsFor(OWNER));
            assertEquals(List.of(f.initial), commands.groupsFor(MEMBER));
            assertTrue(commands.groupsFor(GUEST).isEmpty());
        });
        f.assertRestored();
        commands.execute(MEMBER, new String[]{"step", GROUP.toString(), "0"});
        assertEquals(f.advanced, f.store.load(GROUP).orElseThrow());
        assertThrows(IllegalArgumentException.class, () -> commands.execute(OWNER, new String[]{"step", GROUP.toString(), "0"}));
        assertEquals(List.of(f.advanced), new SharedEcologyCommands(directory).groupsFor(OWNER));
    }

    @Test
    void genuineAbsenceStillPermitsFirstSaveAndIdempotentDelete() throws Exception {
        Fixture f = new Fixture(); EcologyGroupStore empty = new EcologyGroupStore(directory.resolve("new"));
        assertTrue(empty.loadAll().isEmpty()); assertTrue(empty.load(GROUP).isEmpty()); empty.delete(GROUP);
        empty.save(f.initial); assertEquals(f.initial, empty.load(GROUP).orElseThrow());
        empty.delete(GROUP); empty.delete(GROUP); assertTrue(empty.loadAll().isEmpty());
    }

    private void withLink(Fixture f, boolean root, boolean dangling, Operation assertion) throws Exception {
        Path target = root ? f.path.getParent() : f.path, saved = directory.resolve("link-backup");
        Files.move(target, saved);
        try {
            Files.createSymbolicLink(target, dangling ? directory.resolve("missing") : saved);
            assertion.run(); assertTrue(Files.isSymbolicLink(target));
            assertArrayEquals(f.encoded, Files.readAllBytes(root ? saved.resolve(f.path.getFileName()) : saved));
        } finally { Files.deleteIfExists(target); Files.move(saved, target); }
    }

    private void withMode(Path path, String mode, Path unreadable, Operation assertion) throws Exception {
        assumeTrue(Files.getFileStore(path).supportsFileAttributeView("posix"));
        var original = Files.getPosixFilePermissions(path);
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode));
            assumeFalse(Files.isReadable(unreadable), "Requires enforced POSIX permissions");
            assertion.run();
        } finally { Files.setPosixFilePermissions(path, original); }
    }

    @FunctionalInterface private interface Operation { void run() throws Exception; }

    private final class Fixture {
        final EcologyGroupStore store = new EcologyGroupStore(directory);
        final EcologyGroupRecord initial, advanced;
        final Path path = directory.resolve("ecology-groups").resolve(GROUP + ".eco");
        final byte[] encoded;
        Fixture() throws IOException {
            try (var world = new EcologyWorld(EcologySession.sharedSettings(GROUP))) {
                initial = new EcologyGroupRecord(GROUP, OWNER, List.of(OWNER, MEMBER), world.checkpoint());
                world.step(); advanced = initial.withCheckpoint(world.checkpoint());
            }
            store.save(initial); encoded = Files.readAllBytes(path);
        }
        void assertAllOperationsFail() {
            assertThrows(IOException.class, () -> store.load(GROUP));
            assertThrows(IOException.class, store::loadAll);
            assertThrows(IOException.class, () -> store.save(advanced));
            assertThrows(IOException.class, () -> store.delete(GROUP));
        }
        void assertRestored() throws IOException {
            assertArrayEquals(encoded, Files.readAllBytes(path));
            assertEquals(initial, store.load(GROUP).orElseThrow());
            assertEquals(List.of(initial), store.loadAll());
        }
    }
}
