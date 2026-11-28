package dev.stargenesis.paper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.*;

class ProtocolStorageAccessTest {
    private static final UUID ID = new UUID(0, 51);
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"", "protocol-relay", "protocol-relay/outbox"})
    void inaccessibleDirectoriesRejectAcknowledgementLookupAndKeepOriginalPacket(String parent) throws Exception {
        ProtocolRelayOutboxStore store = seed();
        byte[] original = Files.readAllBytes(record());
        Path blocked = directory.resolve(parent);
        assumeTrue(Files.getFileStore(blocked).supportsFileAttributeView("posix"));
        var mode = Files.getPosixFilePermissions(blocked);
        try {
            Files.setPosixFilePermissions(blocked, PosixFilePermissions.fromString("rw-------"));
            assumeFalse(Files.isReadable(record()), "Requires a user subject to POSIX permissions");
            assertThrows(AccessDeniedException.class, () -> store.load(ID));
            assertThrows(IOException.class, store::loadAll);
            assertThrows(IOException.class, () -> store.save(ID, original));
            assertThrows(IOException.class, () -> store.save(ID, new byte[] {7, 8, 9}));
            assertThrows(IOException.class, () -> store.remove(ID));
        } finally { Files.setPosixFilePermissions(blocked, mode); }
        assertOriginalAndRetry(store, original);
    }

    @Test
    void unreadablePacketCannotBeAcknowledgedOrOverwritten() throws Exception {
        ProtocolRelayOutboxStore store = seed();
        byte[] original = Files.readAllBytes(record());
        assumeTrue(Files.getFileStore(record()).supportsFileAttributeView("posix"));
        var mode = Files.getPosixFilePermissions(record());
        try {
            Files.setPosixFilePermissions(record(), PosixFilePermissions.fromString("---------"));
            assumeFalse(Files.isReadable(record()), "Requires a user subject to POSIX permissions");
            assertThrows(AccessDeniedException.class, () -> store.load(ID));
            assertThrows(IOException.class, store::loadAll);
            assertThrows(IOException.class, () -> store.save(ID, original));
            assertThrows(IOException.class, () -> store.save(ID, new byte[] {9}));
        } finally { Files.setPosixFilePermissions(record(), mode); }
        assertOriginalAndRetry(store, original);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void recordSymlinksAreNeverReadOrReplaced(boolean dangling) throws Exception {
        ProtocolRelayOutboxStore store = seed();
        byte[] original = Files.readAllBytes(record());
        Path saved = directory.resolve("original.bin");
        Files.move(record(), saved);
        try {
            Files.createSymbolicLink(record(), dangling ? directory.resolve("missing.bin") : saved);
            assertThrows(IOException.class, () -> store.load(ID));
            assertThrows(IOException.class, store::loadAll);
            assertThrows(IOException.class, () -> store.save(ID, original));
            assertTrue(Files.isSymbolicLink(record()));
            assertArrayEquals(original, Files.readAllBytes(saved));
        } finally {
            Files.deleteIfExists(record());
            Files.move(saved, record());
        }
        assertOriginalAndRetry(store, original);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void invalidStoredSizeCannotBeReadOrReplaced(boolean oversized) throws Exception {
        ProtocolRelayOutboxStore store = seed();
        byte[] invalid = new byte[oversized ? ProtocolRelayPacketCodec.MAX_PACKET_BYTES + 1 : 0];
        Files.write(record(), invalid);
        assertThrows(IOException.class, () -> store.load(ID));
        assertThrows(IOException.class, store::loadAll);
        assertThrows(IOException.class, () -> store.save(ID, packet()));
        assertArrayEquals(invalid, Files.readAllBytes(record()));
    }

    @Test
    void directoryAtPacketPathRejectsReadsAndSave() throws Exception {
        ProtocolRelayOutboxStore store = seed();
        Files.delete(record());
        Files.createDirectory(record());
        assertThrows(IOException.class, () -> store.load(ID));
        assertThrows(IOException.class, store::loadAll);
        assertThrows(IOException.class, () -> store.save(ID, packet()));
        assertTrue(Files.isDirectory(record()));
    }

    @Test
    void genuineAbsenceAllowsFirstSaveAndRetryWithoutChangingPacket() throws Exception {
        ProtocolRelayOutboxStore store = new ProtocolRelayOutboxStore(directory.resolve("new-data"));
        assertTrue(store.load(ID).isEmpty());
        assertTrue(store.loadAll().isEmpty());
        store.save(ID, packet());
        store.save(ID, packet());
        assertEquals(1, store.loadAll().size());
        assertArrayEquals(packet(), store.load(ID).orElseThrow().packet());
        assertTrue(store.remove(ID));
        assertTrue(store.load(ID).isEmpty());
        assertFalse(store.remove(ID));
    }

    @Test
    void symlinkedOutboxDirectoryIsRejected() throws Exception {
        Path outside = Files.createDirectory(directory.resolve("outside"));
        Files.createDirectories(record().getParent().getParent());
        Files.createSymbolicLink(record().getParent(), outside);
        ProtocolRelayOutboxStore store = new ProtocolRelayOutboxStore(directory);
        assertThrows(IOException.class, () -> store.load(ID));
        assertThrows(IOException.class, store::loadAll);
        assertThrows(IOException.class, () -> store.save(ID, packet()));
        try (var paths = Files.list(outside)) { assertEquals(0, paths.count()); }
    }

    private ProtocolRelayOutboxStore seed() throws IOException {
        ProtocolRelayOutboxStore store = new ProtocolRelayOutboxStore(directory);
        store.save(ID, packet());
        return store;
    }

    private Path record() { return directory.resolve("protocol-relay/outbox").resolve(ID + ".bin"); }

    private static byte[] packet() {
        return ProtocolRelayPacketCodec.encode(new ProtocolRelayPacket("hub_a", "hub_b", ID,
                new UUID(0, 52), "sender", new UUID(0, 53), "genesis:protocol", "8:sequence=1:7",
                1_800_000_000_000L, 1_800_000_060_000L), new byte[32]);
    }

    private void assertOriginalAndRetry(ProtocolRelayOutboxStore store, byte[] original) throws IOException {
        assertArrayEquals(original, Files.readAllBytes(record()));
        assertArrayEquals(original, store.load(ID).orElseThrow().packet());
        assertArrayEquals(original, store.loadAll().getFirst().packet());
        new ProtocolRelayOutboxStore(directory).save(ID, original);
        assertThrows(IOException.class, () -> store.save(ID, new byte[] {9}));
        assertArrayEquals(original, Files.readAllBytes(record()));
    }
}
