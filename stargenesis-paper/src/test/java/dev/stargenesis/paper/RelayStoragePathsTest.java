package dev.stargenesis.paper;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class RelayStoragePathsTest {
    private static final UUID ID = new UUID(0, 1);
    private static final UUID NEXT = new UUID(0, 2);
    private static final byte[] PACKET = {1, 2, 3};
    @TempDir Path temporaryDirectory;

    enum Domain { PROTOCOL, FACTORY, ARENA }
    enum Replacement { LINK, DANGLING_LINK, FILE }
    enum RecordReplacement { LINK, DANGLING_LINK, DIRECTORY }

    @ParameterizedTest
    @MethodSource("directoryFaults")
    void invalidOwnedDirectoryPreservesPendingPacketUntilRepair(Domain domain, int level,
                                                               Replacement replacement) throws Exception {
        Path data = temporaryDirectory.resolve("data");
        Store store = store(domain, data);
        store.save(ID, PACKET);
        Path outbox = outbox(domain, data);
        Path blocked = List.of(data, outbox.getParent(), outbox).get(level);
        Path saved = temporaryDirectory.resolve("saved");
        Path missing = temporaryDirectory.resolve("missing");
        Files.move(blocked, saved);
        Path original = saved.resolve(blocked.relativize(outbox.resolve(ID + ".bin")));
        try {
            if (replacement == Replacement.FILE) Files.write(blocked, new byte[] {9});
            else Files.createSymbolicLink(blocked, replacement == Replacement.LINK ? saved : missing);
            assertThrows(IOException.class, () -> store.load(ID));
            assertThrows(IOException.class, () -> store.load(NEXT));
            assertThrows(IOException.class, store::loadAll);
            assertThrows(IOException.class, () -> store.save(ID, PACKET));
            assertThrows(IOException.class, () -> store.save(NEXT, PACKET));
            assertThrows(IOException.class, () -> store.remove(ID));
            assertThrows(IOException.class, () -> store.remove(NEXT));
            assertArrayEquals(PACKET, Files.readAllBytes(original));
            assertFalse(Files.exists(original.resolveSibling(NEXT + ".bin")));
            assertFalse(Files.exists(missing, LinkOption.NOFOLLOW_LINKS));
            if (replacement == Replacement.FILE) assertArrayEquals(new byte[] {9}, Files.readAllBytes(blocked));
            else assertTrue(Files.isSymbolicLink(blocked));
        } finally {
            Files.delete(blocked);
            Files.move(saved, blocked);
        }
        assertRecovery(store(domain, data));
    }

    @ParameterizedTest
    @MethodSource("recordFaults")
    void invalidRecordCannotBeReadReplacedOrDeleted(Domain domain, RecordReplacement replacement) throws Exception {
        Path data = temporaryDirectory.resolve("data");
        Store store = store(domain, data);
        store.save(ID, PACKET);
        Path record = outbox(domain, data).resolve(ID + ".bin");
        Path saved = temporaryDirectory.resolve("saved.bin");
        Path missing = temporaryDirectory.resolve("missing.bin");
        Files.move(record, saved);
        try {
            if (replacement == RecordReplacement.DIRECTORY) Files.createDirectory(record);
            else Files.createSymbolicLink(record, replacement == RecordReplacement.LINK ? saved : missing);
            assertThrows(IOException.class, () -> store.load(ID));
            assertThrows(IOException.class, store::loadAll);
            assertThrows(IOException.class, () -> store.save(ID, PACKET));
            assertThrows(IOException.class, () -> store.remove(ID));
            assertArrayEquals(PACKET, Files.readAllBytes(saved));
            assertFalse(Files.exists(missing, LinkOption.NOFOLLOW_LINKS));
            if (replacement == RecordReplacement.DIRECTORY)
                assertTrue(Files.isDirectory(record, LinkOption.NOFOLLOW_LINKS));
            else assertTrue(Files.isSymbolicLink(record));
        } finally {
            Files.delete(record);
            Files.move(saved, record);
        }
        assertRecovery(store(domain, data));
    }

    @ParameterizedTest
    @EnumSource(Domain.class)
    void genuinelyMissingStorageCanBeCreatedAndCorruptRegularRecordCanBeRemoved(Domain domain) throws Exception {
        Path data = temporaryDirectory.resolve("new/data");
        Store store = store(domain, data);
        assertFalse(store.remove(ID));
        assertTrue(store.loadAll().isEmpty());
        assertTrue(store.load(ID).isEmpty());
        store.save(ID, PACKET);
        Path record = outbox(domain, data).resolve(ID + ".bin");
        Files.write(record, new byte[0]);
        assertThrows(IOException.class, () -> store.load(ID));
        assertTrue(store.remove(ID));
        assertFalse(store.remove(ID));
        store.save(ID, PACKET);
        assertRecovery(store(domain, data));
    }

    @ParameterizedTest
    @EnumSource(Domain.class)
    void fullOutboxStillAcceptsSameIdentityRetryAndRejectsOverflow(Domain domain) throws Exception {
        Path data = temporaryDirectory.resolve("data");
        Store store = store(domain, data);
        store.save(ID, PACKET);
        Path outbox = outbox(domain, data);
        for (int i = 2; i <= 4096; i++) Files.write(outbox.resolve(new UUID(0, i) + ".bin"), PACKET);
        assertEquals(4096, store.loadAll().size());
        store.save(ID, PACKET);
        assertThrows(IOException.class, () -> store.save(ID, new byte[] {4}));
        UUID overflow = new UUID(0, 4097);
        assertThrows(IllegalStateException.class, () -> store.save(overflow, PACKET));
        assertFalse(Files.exists(outbox.resolve(overflow + ".bin")));
        Files.write(outbox.resolve(overflow + ".bin"), PACKET);
        assertThrows(IOException.class, store::loadAll);
        store.save(ID, PACKET);
        assertArrayEquals(PACKET, store.load(ID).orElseThrow());
        assertTrue(store.remove(overflow));
        assertEquals(4096, store.loadAll().size());
    }

    @ParameterizedTest
    @EnumSource(Domain.class)
    void missingIdentityCannotDeleteAnUnrelatedFile(Domain domain) throws Exception {
        Path data = temporaryDirectory.resolve("data");
        Store store = store(domain, data);
        store.save(ID, PACKET);
        Path unrelated = outbox(domain, data).resolve("null.bin");
        Files.write(unrelated, PACKET);
        assertThrows(IllegalArgumentException.class, () -> store.remove(null));
        assertArrayEquals(PACKET, Files.readAllBytes(unrelated));
        assertArrayEquals(PACKET, store.load(ID).orElseThrow());
    }

    private static Stream<Arguments> directoryFaults() {
        return Arrays.stream(Domain.values()).flatMap(domain -> Stream.of(0, 1, 2).flatMap(level ->
                Arrays.stream(Replacement.values()).map(replacement -> Arguments.of(domain, level, replacement))));
    }

    private static Stream<Arguments> recordFaults() {
        return Arrays.stream(Domain.values()).flatMap(domain -> Arrays.stream(RecordReplacement.values())
                .map(replacement -> Arguments.of(domain, replacement)));
    }

    private static Path outbox(Domain domain, Path data) {
        return data.resolve(switch (domain) {
            case PROTOCOL -> "protocol-relay";
            case FACTORY -> "factory-relay";
            case ARENA -> "arena-relay";
        }).resolve("outbox");
    }

    private static void assertRecovery(Store store) throws IOException {
        assertArrayEquals(PACKET, store.load(ID).orElseThrow());
        store.save(ID, PACKET);
        assertEquals(1, store.loadAll().size());
        assertTrue(store.remove(ID));
        assertFalse(store.remove(ID));
        assertTrue(store.loadAll().isEmpty());
    }

    private interface Store {
        void save(UUID id, byte[] packet) throws IOException;
        Optional<byte[]> load(UUID id) throws IOException;
        List<byte[]> loadAll() throws IOException;
        boolean remove(UUID id) throws IOException;
    }

    private static Store store(Domain domain, Path data) {
        if (domain == Domain.PROTOCOL) {
            var store = new ProtocolRelayOutboxStore(data);
            return new Store() {
                public void save(UUID id, byte[] packet) throws IOException { store.save(id, packet); }
                public Optional<byte[]> load(UUID id) throws IOException {
                    return store.load(id).map(ProtocolRelayOutboxStore.PendingRelay::packet);
                }
                public List<byte[]> loadAll() throws IOException {
                    return store.loadAll().stream().map(ProtocolRelayOutboxStore.PendingRelay::packet).toList();
                }
                public boolean remove(UUID id) throws IOException { return store.remove(id); }
            };
        }
        var store = domain == Domain.FACTORY ? new FactoryRelayOutboxStore(data)
                : new PeerCommandOutboxStore(data, "arena-relay", 8192);
        return new Store() {
            public void save(UUID id, byte[] packet) throws IOException { store.save(id, packet); }
            public Optional<byte[]> load(UUID id) throws IOException {
                return store.load(id).map(PeerCommandOutboxStore.PendingRequest::packet);
            }
            public List<byte[]> loadAll() throws IOException {
                return store.loadAll().stream().map(PeerCommandOutboxStore.PendingRequest::packet).toList();
            }
            public boolean remove(UUID id) throws IOException { return store.remove(id); }
        };
    }
}
