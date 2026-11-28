package dev.stargenesis.paper;

import dev.stargenesis.sim.FactoryCheckpointCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.*;

class FactoryStorageAccessTest {
    private static final List<UUID> MEMBERS = List.of(1, 2, 3, 4).stream()
            .map(value -> new UUID(0, value)).toList();
    private static final UUID PREVIOUS_REQUEST = new UUID(0, 80), REQUEST = new UUID(0, 81);
    private static final String DIGEST = "a".repeat(64);
    @TempDir Path directory;

    enum FileKind { FACTORY, ORGANIZATION, RECEIPTS, TRANSACTION, OUTBOX }

    @ParameterizedTest
    @EnumSource(FileKind.class)
    void inaccessibleParentsNeverLookLikeMissingRecords(FileKind kind) throws Exception {
        Fixture fixture = new Fixture();
        Map<String, String> before = snapshots();
        Path path = fixture.path(kind);
        withUnsearchableDirectory(path.getParent(), path,
                () -> assertThrows(IOException.class, () -> fixture.load(kind)));
        assertEquals(before, snapshots());
    }

    @ParameterizedTest
    @EnumSource(FileKind.class)
    void unreadableRecordsRejectLoadWithoutChangingState(FileKind kind) throws Exception {
        Fixture fixture = new Fixture();
        Map<String, String> before = snapshots();
        Path path = fixture.path(kind);
        assumeTrue(Files.getFileStore(path).supportsFileAttributeView("posix"));
        var permissions = Files.getPosixFilePermissions(path);
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("---------"));
            assumeFalse(Files.isReadable(path), "Requires a user subject to POSIX permissions");
            assertThrows(IOException.class, () -> fixture.load(kind));
        } finally {
            Files.setPosixFilePermissions(path, permissions);
        }
        assertEquals(before, snapshots());
    }

    @ParameterizedTest
    @EnumSource(FileKind.class)
    void rejectsBothReadableAndDanglingRecordSymlinks(FileKind kind) throws Exception {
        Fixture fixture = new Fixture();
        Map<String, String> before = snapshots();
        Path path = fixture.path(kind);
        Path saved = path.resolveSibling(path.getFileName() + ".saved");
        assumeTrue(Files.getFileStore(path).supportsFileAttributeView("posix"));
        Files.move(path, saved);
        try {
            Files.createSymbolicLink(path, saved.getFileName());
            assertThrows(IOException.class, () -> fixture.load(kind));
            Files.delete(path);
            Files.createSymbolicLink(path, Path.of("missing-checkpoint"));
            assertThrows(IOException.class, () -> fixture.load(kind));
        } finally {
            Files.deleteIfExists(path);
            Files.move(saved, path);
        }
        assertEquals(before, snapshots());
    }

    @ParameterizedTest
    @EnumSource(FileKind.class)
    void rejectsDirectoriesAtRecordPaths(FileKind kind) throws Exception {
        Fixture fixture = new Fixture();
        Map<String, String> before = snapshots();
        Path path = fixture.path(kind);
        Path saved = path.resolveSibling(path.getFileName() + ".saved");
        Files.move(path, saved);
        try {
            Files.createDirectory(path);
            assertThrows(IOException.class, () -> fixture.load(kind));
        } finally {
            Files.delete(path);
            Files.move(saved, path);
        }
        assertEquals(before, snapshots());
    }

    @Test
    void inaccessibleDataDirectoryPreventsServiceInitialization() throws Exception {
        Fixture fixture = new Fixture();
        Map<String, String> before = snapshots();
        withUnsearchableDirectory(directory, fixture.path(FileKind.FACTORY),
                () -> assertThrows(IOException.class, this::service));
        assertEquals(before, snapshots());
    }

    @Test
    void inaccessibleRelayCannotEraseReceiptsOrSkipOrReplacePendingRecovery() throws Exception {
        Fixture fixture = new Fixture();
        Map<String, String> before = snapshots();
        withUnsearchableDirectory(directory.resolve("factory-relay"), fixture.path(FileKind.TRANSACTION), () -> {
            assertThrows(IOException.class, this::service);
            assertThrows(IOException.class, () -> new FactoryRelayReceiptStore(directory));
            assertThrows(IOException.class, () -> fixture.transactions.recover(fixture.factory, fixture.receipts));
            assertThrows(IOException.class, () -> fixture.transactions.prepare(fixture.before.checkpoint(),
                    fixture.after.checkpoint(), UUID.randomUUID(), DIGEST, "different request"));
        });
        assertEquals(before, snapshots());
        FactoryService recovered = service();
        assertEquals(fixture.after.checkpoint(), fixture.factory.load().orElseThrow());
        assertEquals("previous response", recovered.relayReceipts().find(PREVIOUS_REQUEST).orElseThrow().response());
        assertEquals("committed response", recovered.relayReceipts().find(REQUEST).orElseThrow().response());
        assertFalse(Files.exists(fixture.path(FileKind.TRANSACTION)));
        assertTrue(fixture.transactions.recover(fixture.factory, recovered.relayReceipts()).isEmpty());
        // A later successful write must retain both pre-fault request identities.
        recovered.relayReceipts().begin(new UUID(0, 82), DIGEST);
        FactoryRelayReceiptStore reloaded = new FactoryRelayReceiptStore(directory);
        assertEquals(3, reloaded.size());
        assertEquals("previous response", reloaded.find(PREVIOUS_REQUEST).orElseThrow().response());
        assertEquals("committed response", reloaded.find(REQUEST).orElseThrow().response());
    }

    @Test
    void genuinelyMissingRecordsStillAllowFirstStartup() throws Exception {
        Path fresh = directory.resolve("not-created-yet");
        FactoryCheckpointStore factory = new FactoryCheckpointStore(fresh);
        FactoryRelayReceiptStore receipts = new FactoryRelayReceiptStore(fresh);
        assertTrue(factory.load().isEmpty());
        assertTrue(new FactoryOrganizationStore(fresh).load().isEmpty());
        assertEquals(0, receipts.size());
        assertTrue(new FactoryRelayTransactionStore(fresh).recover(factory, receipts).isEmpty());
        assertTrue(new FactoryRelayOutboxStore(fresh).load(REQUEST).isEmpty());
        assertNotNull(new FactoryService(new FactoryStorage(fresh), Runnable::run, Runnable::run, List::of, ignored -> { }, new PlayerRequestGate()));
    }

    @Test
    void rejectsCheckpointGrowthAfterInitialMetadataLookup() throws Exception {
        Fixture fixture = new Fixture();
        FactoryCheckpointStore growing = new FactoryCheckpointStore(directory, path -> {
            long originalSize = Files.size(path);
            try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
                channel.write(ByteBuffer.wrap(new byte[] {1}), FactoryCheckpointCodec.MAX_ENCODED_BYTES);
            }
            return originalSize;
        });
        IOException failure = assertThrows(IOException.class, growing::load);
        assertTrue(failure.getMessage().contains("size is outside the finite bounds"));
        assertEquals(FactoryCheckpointCodec.MAX_ENCODED_BYTES + 1L, Files.size(fixture.path(FileKind.FACTORY)));
    }

    @Test
    void rejectsSymlinkSubstitutedAfterInitialMetadataLookup() throws Exception {
        Fixture fixture = new Fixture();
        assumeTrue(Files.getFileStore(directory).supportsFileAttributeView("posix"));
        Path target = directory.resolve("external.checkpoint");
        byte[] original = Files.readAllBytes(fixture.path(FileKind.FACTORY));
        Files.write(target, original);
        FactoryCheckpointStore replaced = new FactoryCheckpointStore(directory, path -> {
            long size = Files.size(path);
            Files.delete(path);
            Files.createSymbolicLink(path, target.getFileName());
            return size;
        });
        assertThrows(IOException.class, replaced::load);
        assertArrayEquals(original, Files.readAllBytes(target));
    }

    @Test
    void disappearanceAfterMetadataLookupIsNotAnEmptyFactory() throws Exception {
        new Fixture();
        FactoryCheckpointStore disappearing = new FactoryCheckpointStore(directory, path -> {
            long size = Files.size(path);
            Files.delete(path);
            return size;
        });
        assertThrows(IOException.class, disappearing::load);
    }

    private FactoryService service() throws IOException {
        return new FactoryService(new FactoryStorage(directory), Runnable::run, Runnable::run, List::of, ignored -> { }, new PlayerRequestGate());
    }

    private void withUnsearchableDirectory(Path parent, Path record, Runnable assertion) throws IOException {
        assumeTrue(Files.getFileStore(parent).supportsFileAttributeView("posix"));
        var permissions = Files.getPosixFilePermissions(parent);
        try {
            Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rw-------"));
            assumeFalse(Files.isReadable(record), "Requires a user subject to POSIX directory permissions");
            assertion.run();
        } finally {
            Files.setPosixFilePermissions(parent, permissions);
        }
    }

    private Map<String, String> snapshots() throws IOException {
        Map<String, String> files = new TreeMap<>();
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.filter(value -> Files.isRegularFile(value, LinkOption.NOFOLLOW_LINKS)).toList())
                files.put(directory.relativize(path).toString(), HexFormat.of().formatHex(Files.readAllBytes(path)));
        }
        return files;
    }

    private final class Fixture {
        private final FactoryCheckpointStore factory = new FactoryCheckpointStore(directory);
        private final FactoryOrganizationStore organizations = new FactoryOrganizationStore(directory);
        private final FactoryRelayReceiptStore receipts = new FactoryRelayReceiptStore(directory);
        private final FactoryRelayTransactionStore transactions = new FactoryRelayTransactionStore(directory);
        private final FactoryRelayOutboxStore outbox = new FactoryRelayOutboxStore(directory);
        private final FactorySession before = FactorySession.start(MEMBERS);
        private final FactorySession after = before.command(MEMBERS.getFirst(), new String[] {"advance", "0", "1"}).session();

        Fixture() throws IOException {
            factory.save(before.checkpoint());
            organizations.save(new FactoryOrganization("saved_team", MEMBERS.getFirst(), MEMBERS));
            receipts.begin(PREVIOUS_REQUEST, DIGEST);
            receipts.complete(PREVIOUS_REQUEST, DIGEST, "previous response");
            transactions.prepare(before.checkpoint(), after.checkpoint(), REQUEST, DIGEST, "committed response");
            outbox.save(REQUEST, new byte[] {1, 2, 3});
        }

        Path path(FileKind kind) {
            return directory.resolve(switch (kind) {
                case FACTORY -> "factory-v1.checkpoint";
                case ORGANIZATION -> "factory-organization-v1.checkpoint";
                case RECEIPTS -> "factory-relay/inbox-v1.checkpoint";
                case TRANSACTION -> "factory-relay/transaction-v1.checkpoint";
                case OUTBOX -> "factory-relay/outbox/" + REQUEST + ".bin";
            });
        }

        void load(FileKind kind) throws IOException {
            switch (kind) {
                case FACTORY -> factory.load();
                case ORGANIZATION -> organizations.load();
                case RECEIPTS -> new FactoryRelayReceiptStore(directory);
                case TRANSACTION -> transactions.recover(factory, receipts);
                case OUTBOX -> outbox.load(REQUEST);
            }
        }
    }
}
