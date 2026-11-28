package dev.stargenesis.paper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class FactoryStoragePathsTest {
    private static final List<UUID> MEMBERS = List.of(1, 2, 3, 4).stream().map(i -> new UUID(0, i)).toList();
    private static final UUID PREVIOUS = new UUID(0, 80), PENDING = new UUID(0, 81), NEXT = new UUID(0, 82);
    private static final String DIGEST = "a".repeat(64);
    @TempDir Path temporary;
    private Path data() { return temporary.resolve("data"); }
    enum WriteKind { FACTORY, ORGANIZATION, RECEIPT_BEGIN, RECEIPT_COMPLETE }

    @ParameterizedTest
    @EnumSource(WriteKind.class)
    void refusesReadableAndDanglingRecordLinksWithoutPublishingCachedWrites(WriteKind kind) throws Exception {
        Fixture fixture = new Fixture();
        assumeLinks();
        Map<String, String> before = snapshots();
        Path path = fixture.path(kind), saved = path.resolveSibling("saved.checkpoint");
        Files.move(path, saved);
        try {
            for (Path target : List.of(saved.getFileName(), Path.of("missing.checkpoint"))) {
                Files.createSymbolicLink(path, target);
                assertThrows(IOException.class, () -> fixture.write(kind));
                assertTrue(Files.isSymbolicLink(path));
                fixture.checkCachedReceipts();
                Files.delete(path);
            }
        } finally {
            Files.deleteIfExists(path);
            Files.move(saved, path);
        }
        assertEquals(before, snapshots());
        fixture.write(kind);
        fixture.verifyWrite(kind);
    }

    @ParameterizedTest
    @EnumSource(WriteKind.class)
    void refusesEmptyDirectoriesAtReplacementTargets(WriteKind kind) throws Exception {
        Fixture fixture = new Fixture();
        Map<String, String> before = snapshots();
        Path path = fixture.path(kind), saved = path.resolveSibling("saved.checkpoint");
        Files.move(path, saved);
        try {
            Files.createDirectory(path);
            assertThrows(IOException.class, () -> fixture.write(kind));
            assertTrue(Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS));
            fixture.checkCachedReceipts();
        } finally {
            Files.delete(path);
            Files.move(saved, path);
        }
        assertEquals(before, snapshots());
        fixture.write(kind);
        fixture.verifyWrite(kind);
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void refusesLinkedOwnedDirectoriesBeforeReadWriteOrRecovery(boolean relay, boolean dangling) throws Exception {
        Fixture fixture = new Fixture();
        assumeLinks();
        Map<String, String> before = snapshots();
        Path path = relay ? data().resolve("factory-relay") : data();
        Path saved = path.resolveSibling("saved-directory");
        Files.move(path, saved);
        try {
            Files.createSymbolicLink(path, dangling ? Path.of("missing-directory") : saved.getFileName());
            assertDirectoryOperationsRejected(fixture, relay);
            assertTrue(Files.isSymbolicLink(path));
            assertFalse(Files.exists(path.resolveSibling("missing-directory")));
        } finally {
            Files.delete(path);
            Files.move(saved, path);
        }
        assertEquals(before, snapshots());
        fixture.verifyRecovery();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void refusesFilesAtOwnedDirectoryPaths(boolean relay) throws Exception {
        Fixture fixture = new Fixture();
        Map<String, String> before = snapshots();
        Path path = relay ? data().resolve("factory-relay") : data();
        Path saved = path.resolveSibling("saved-directory");
        Files.move(path, saved);
        try {
            Files.writeString(path, "keep this file");
            assertDirectoryOperationsRejected(fixture, relay);
            assertEquals("keep this file", Files.readString(path));
        } finally {
            Files.delete(path);
            Files.move(saved, path);
        }
        assertEquals(before, snapshots());
        fixture.verifyRecovery();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cachedServicePreservesFactoryOrRosterAfterRejectedSave(boolean roster) throws Exception {
        Fixture fixture = new Fixture();
        assumeLinks();
        if (roster) fixture.organizations.save(new FactoryOrganization("saved_team", MEMBERS.getFirst(), List.of(MEMBERS.getFirst())));
        if (roster) Files.delete(fixture.path(WriteKind.FACTORY));
        List<String> replies = new ArrayList<>();
        FactoryService service = service();
        String[] command = roster ? new String[] {"org", "add", MEMBERS.get(1).toString()}
                : new String[] {"advance", "0", "1"};
        Path path = fixture.path(roster ? WriteKind.ORGANIZATION : WriteKind.FACTORY);
        Path saved = path.resolveSibling("saved.checkpoint");
        Map<String, String> before = snapshots();
        Files.move(path, saved);
        try {
            Files.createSymbolicLink(path, saved.getFileName());
            service.execute(MEMBERS.getFirst(), command, replies::add);
            assertTrue(replies.getLast().contains("等待持久化恢复"));
            assertTrue(Files.isSymbolicLink(path));
        } finally {
            Files.delete(path);
            Files.move(saved, path);
        }
        assertEquals(before, snapshots());
        service.execute(MEMBERS.getFirst(), command, replies::add);
        assertFalse(replies.getLast().contains("等待持久化恢复"));
        if (roster) assertEquals(2, fixture.organizations.load().orElseThrow().members().size());
        else assertEquals(1, fixture.factory.load().orElseThrow().tick());
        service.close();
    }

    @Test
    void linkedReceiptsKeepPreparedTransactionRetryableAndDeduplicateAfterRepair() throws Exception {
        Fixture fixture = new Fixture();
        assumeLinks();
        FactoryService service = service();
        FactoryRelayPacket request = FactoryRelayPacket.request("hub_a", "hub_b", NEXT, MEMBERS.getFirst(),
                List.of("advance", "0", "1"));
        List<String> replies = new ArrayList<>();
        Path path = fixture.path(WriteKind.RECEIPT_BEGIN), saved = path.resolveSibling("saved.checkpoint");
        byte[] original = Files.readAllBytes(path);
        Files.move(path, saved);
        try {
            Files.createSymbolicLink(path, saved.getFileName());
            service.executeRelayed(request, replies::add);
            assertNull(replies.getLast(), "A failed save must not produce a terminal receipt");
            assertTrue(Files.isSymbolicLink(path));
            assertArrayEquals(original, Files.readAllBytes(saved));
            assertTrue(service.relayReceipts().find(NEXT).isEmpty());
            assertEquals(0, fixture.factory.load().orElseThrow().tick());
            assertTrue(Files.isRegularFile(data().resolve("factory-relay/transaction-v1.checkpoint")));
        } finally {
            Files.delete(path);
            Files.move(saved, path);
        }
        service.executeRelayed(request, replies::add);
        assertNotNull(replies.getLast());
        assertEquals(1, fixture.factory.load().orElseThrow().tick());
        Map<String, String> committed = snapshots();
        service.executeRelayed(request, replies::add);
        assertEquals(replies.get(1), replies.get(2));
        assertEquals(committed, snapshots());
        assertEquals("previous response", new FactoryRelayReceiptStore(data()).find(PREVIOUS).orElseThrow().response());
        assertFalse(Files.exists(data().resolve("factory-relay/transaction-v1.checkpoint")));
        service.close();
    }

    private void assertDirectoryOperationsRejected(Fixture fixture, boolean relay) throws IOException {
        if (!relay) {
            assertThrows(IOException.class, fixture.factory::load);
            assertThrows(IOException.class, fixture.organizations::load);
            assertThrows(IOException.class, () -> fixture.write(WriteKind.FACTORY));
            assertThrows(IOException.class, () -> fixture.write(WriteKind.ORGANIZATION));
        }
        assertThrows(IOException.class, () -> new FactoryRelayReceiptStore(data()));
        assertThrows(IOException.class, () -> fixture.write(WriteKind.RECEIPT_BEGIN));
        assertThrows(IOException.class, () -> fixture.write(WriteKind.RECEIPT_COMPLETE));
        assertThrows(IOException.class, () -> fixture.transactions.prepare(fixture.before.checkpoint(),
                fixture.after.checkpoint(), NEXT, DIGEST, "committed response"));
        assertThrows(IOException.class, () -> fixture.transactions.recover(fixture.factory, fixture.receipts));
        assertThrows(IOException.class, this::service);
        fixture.checkCachedReceipts();
    }

    private FactoryService service() throws IOException {
        return new FactoryService(new FactoryStorage(data()), Runnable::run, Runnable::run, List::of, ignored -> { }, new PlayerRequestGate());
    }

    private void assumeLinks() throws IOException {
        assumeTrue(Files.getFileStore(temporary).supportsFileAttributeView("posix"));
    }

    private Map<String, String> snapshots() throws IOException {
        Map<String, String> result = new TreeMap<>();
        try (var paths = Files.walk(data())) {
            for (Path path : paths.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).toList())
                result.put(data().relativize(path).toString(), HexFormat.of().formatHex(Files.readAllBytes(path)));
        }
        return result;
    }

    private final class Fixture {
        final FactoryCheckpointStore factory = new FactoryCheckpointStore(data());
        final FactoryOrganizationStore organizations = new FactoryOrganizationStore(data());
        final FactoryRelayReceiptStore receipts = new FactoryRelayReceiptStore(data());
        final FactoryRelayTransactionStore transactions = new FactoryRelayTransactionStore(data());
        final FactorySession before = FactorySession.start(MEMBERS);
        final FactorySession after = before.command(MEMBERS.getFirst(), new String[] {"advance", "0", "1"}).session();
        final FactoryOrganization roster = new FactoryOrganization("saved_team", MEMBERS.getFirst(), MEMBERS);

        Fixture() throws IOException {
            factory.save(before.checkpoint()); organizations.save(roster);
            receipts.begin(PREVIOUS, DIGEST); receipts.complete(PREVIOUS, DIGEST, "previous response");
            receipts.begin(PENDING, DIGEST);
        }

        Path path(WriteKind kind) {
            return data().resolve(switch (kind) {
                case FACTORY -> "factory-v1.checkpoint";
                case ORGANIZATION -> "factory-organization-v1.checkpoint";
                default -> "factory-relay/inbox-v1.checkpoint";
            });
        }

        void write(WriteKind kind) throws IOException {
            switch (kind) {
                case FACTORY -> factory.save(after.checkpoint());
                case ORGANIZATION -> organizations.save(roster.removeMember(MEMBERS.get(3)));
                case RECEIPT_BEGIN -> receipts.begin(NEXT, DIGEST);
                case RECEIPT_COMPLETE -> receipts.complete(PENDING, DIGEST, "completed response");
            }
        }

        void checkCachedReceipts() throws IOException {
            assertEquals(2, receipts.size()); assertTrue(receipts.find(NEXT).isEmpty());
            assertEquals(FactoryRelayReceiptStore.State.PENDING, receipts.find(PENDING).orElseThrow().state());
        }

        void verifyWrite(WriteKind kind) throws IOException {
            switch (kind) {
                case FACTORY -> assertEquals(after.checkpoint(), factory.load().orElseThrow());
                case ORGANIZATION -> assertEquals(3, organizations.load().orElseThrow().members().size());
                case RECEIPT_BEGIN -> assertEquals(3, new FactoryRelayReceiptStore(data()).size());
                case RECEIPT_COMPLETE -> assertEquals("completed response",
                        new FactoryRelayReceiptStore(data()).find(PENDING).orElseThrow().response());
            }
        }

        void verifyRecovery() throws IOException {
            transactions.prepare(before.checkpoint(), after.checkpoint(), NEXT, DIGEST, "committed response");
            assertEquals(after.checkpoint(), transactions.recover(factory, receipts).orElseThrow());
            assertEquals("committed response", new FactoryRelayReceiptStore(data()).find(NEXT).orElseThrow().response());
            assertTrue(transactions.recover(factory, receipts).isEmpty());
        }
    }
}
