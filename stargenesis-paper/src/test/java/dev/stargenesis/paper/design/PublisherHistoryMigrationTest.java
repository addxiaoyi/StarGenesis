package dev.stargenesis.paper.design;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static dev.stargenesis.paper.design.DesignCommandFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class PublisherHistoryMigrationTest {
    @TempDir Path root;

    @Test void explicitMigrationCommandAllowsRevokingALegacyKeyAfterHistoryFilled() throws Exception {
        var store = publishers(root, 1);
        seed(PublisherKeyStore.MAX_REVOKED_KEYS);
        var before = savedData(root);
        var sender = new Sender();
        var controller = new PublisherTrustController(root);
        controller.handle(sender.console, new String[]{"migrate-history"});
        controller.handle(sender.console, new String[]{"revoke", "key-00", "legacy capacity migration"});
        assertFalse(store.loadAll().containsKey("key-00"), "Explicit migration must allow retiring the remaining legacy key");
        assertTrue(sender.messages.stream().anyMatch(line -> line.contains("迁移已完成")));
        var retired = store.listEntries().stream().filter(entry -> entry.keyId().equals("key-00")).findFirst().orElseThrow();
        assertEquals("legacy capacity migration", retired.reason());
        var after = savedData(root);
        before.forEach((name, hash) -> {
            if (name.endsWith(".revoked.json")) assertEquals(hash, after.get(name));
        });
        assertEquals(PublisherKeyStore.MAX_REVOKED_KEYS + 1, store.listEntries().size());
    }

    @Test void migrationReservesEveryLegacyActiveIdentityWithoutOpeningNewAdmission() throws Exception {
        var store = stagedPublishers(PublisherKeyStore.MAX_KEYS);
        seed(PublisherKeyStore.MAX_REVOKED_KEYS);
        var before = savedData(root);
        var result = store.migrateLegacyHistory();
        assertTrue(result.migrated());
        assertEquals(4128, result.revocationCapacity());
        assertEquals(32, result.reservedKeys());
        byte[] manifest = Files.readAllBytes(history());
        assertTrue(manifest.length <= 16 * 1024);
        var after = savedData(root);
        before.forEach((name, hash) -> assertEquals(hash, after.get(name)));
        assertTrue(store.addFromInbox("key-00", "key-00").trusted());
        assertThrows(IOException.class, () -> store.addFromInbox("new-key", "key-00"));
        assertEquals(result, new PublisherKeyStore(trust()).migrateLegacyHistory());
        assertArrayEquals(manifest, Files.readAllBytes(history()));
        for (int index = 0; index < 32; index++) assertFalse(store.revoke(String.format("key-%02d", index), "reserved retirement").trusted());
        var reopened = new PublisherKeyStore(trust());
        assertTrue(reopened.loadAll().isEmpty());
        assertEquals(4128, reopened.listEntries().size());
        assertThrows(IOException.class, () -> reopened.addFromInbox("new-key", "key-00"));
        assertThrows(IOException.class, () -> reopened.addFromInbox("key-00", "key-00"));
        assertEquals(result, reopened.migrateLegacyHistory());
        assertArrayEquals(manifest, Files.readAllBytes(history()));
    }

    @Test void healthyHistoryMigrationIsANoopAndDoesNotConsumeLaterCapacity() throws Exception {
        var store = stagedPublishers(1);
        var before = savedData(root);
        var result = store.migrateLegacyHistory();
        assertFalse(result.migrated());
        assertEquals(4096, result.revocationCapacity());
        assertEquals(0, result.reservedKeys());
        assertFalse(Files.exists(history()));
        assertEquals(before, savedData(root));
        assertTrue(store.addFromInbox("new-key", "key-00").trusted());
    }

    @Test void migrationCanReserveBeforeHistoryIsCompletelyFullAndKeepsColonIds() throws Exception {
        var store = publishers(root, 2);
        Files.move(trust().resolve("key-00.pub"), trust().resolve("publisher%3Alegacy.pub"));
        seed(4095);
        var migrated = store.migrateLegacyHistory();
        assertEquals(4097, migrated.revocationCapacity());
        assertEquals(2, migrated.reservedKeys());
        assertFalse(store.revoke("publisher:legacy", "retire colon identity").trusted());
        assertFalse(new PublisherKeyStore(trust()).revoke("key-01", "last reserved identity").trusted());
        assertTrue(new PublisherKeyStore(trust()).loadAll().isEmpty());
    }

    @Test void malformedManifestCannotReopenAdmissionOrBypassLegacyEvidenceChecks() throws Exception {
        var store = publishers(root, 1);
        seed(4096);
        store.migrateLegacyHistory();
        String original = Files.readString(history());
        for (String invalid : List.of(
                original.replace("\"schemaVersion\":2", "\"schemaVersion\":3"),
                original.replace("\"schemaVersion\":2", "\"schemaVersion\":2.1"),
                original.replace("\"schemaVersion\":2", "\"schemaVersion\":\"2\""),
                original.replace("\"legacyRevocationCount\":4096", "\"legacyRevocationCount\":4097"),
                original.replace("\"legacyRevocationCount\":4096", "\"legacyRevocationCount\":-1"),
                original.replace("\"keyId\":\"key-00\"", "\"keyId\":123"),
                original.replace("\"reservedKeys\":[{", "\"reservedKeys\":[null,{"),
                original.replace("\"reservedKeys\":[", "\"reservedKeys\":null,\"reservedKeys\":["),
                original.substring(0, original.length() - 1) + ",\"unknown\":1}",
                original + "{}", " ".repeat(16 * 1024 + 1))) {
            Files.writeString(history(), invalid);
            assertThrows(IOException.class, store::loadAll);
            assertThrows(IOException.class, store::migrateLegacyHistory);
        }
        Files.writeString(history(), original);
        assertEquals(1, store.loadAll().size());
        Path retired = trust().resolve("retired-0.revoked.json");
        byte[] oldRecord = Files.readAllBytes(retired);
        Files.writeString(retired, Files.readString(retired).replace("fixture", "modified"));
        assertThrows(IOException.class, store::loadAll);
        assertThrows(IOException.class, () -> store.revoke("key-00", "must reject changed baseline"));
        Files.write(retired, oldRecord);
        Files.delete(retired);
        assertThrows(IOException.class, store::loadAll);
        Files.write(retired, oldRecord);
        assertEquals(1, store.loadAll().size());
    }

    @Test void migratedIdentityMustKeepItsFingerprintAndCannotDisappearOrBeReplaced() throws Exception {
        var store = publishers(root, 1);
        seed(4096);
        store.migrateLegacyHistory();
        Path key = trust().resolve("key-00.pub");
        byte[] before = Files.readAllBytes(key);
        var other = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Files.writeString(key, pem(other));
        assertThrows(IOException.class, store::loadAll);
        Files.write(key, before);
        Files.move(key, trust().resolve("unreserved.pub"));
        assertThrows(IOException.class, store::loadAll);
        Files.move(trust().resolve("unreserved.pub"), key);
        Files.delete(key);
        assertThrows(IOException.class, store::loadAll);
        Files.write(key, before);
        store.revoke("key-00", "planned");
        Path record = trust().resolve("key-00.revoked.json");
        String good = Files.readString(record);
        String changed = good.replaceAll("\"fingerprint\":\"[a-f0-9]{64}\"", "\"fingerprint\":\"" + "0".repeat(64) + "\"");
        Files.writeString(record, changed);
        assertThrows(IOException.class, store::loadAll);
        Files.writeString(record, good);
        assertTrue(store.loadAll().isEmpty());
        Files.delete(history());
        assertThrows(IOException.class, store::loadAll, "An extended history requires the migration marker");
    }

    @Test void migrationFailureBeforeOrAfterCommitRetainsOriginalFilesAndRetriesIdempotently() throws Exception {
        publishers(root, 1);
        seed(4096);
        var before = savedData(root);
        var beforeFailure = new PublisherKeyStore(trust(), (target, bytes) -> { throw new IOException("before commit"); });
        assertThrows(IOException.class, beforeFailure::migrateLegacyHistory);
        assertEquals(before, savedData(root));
        var afterFailure = new PublisherKeyStore(trust(), (target, bytes) -> {
            PublisherKeyStore.writeNewAtomic(target, bytes);
            throw new IOException("after commit");
        });
        assertThrows(IOException.class, afterFailure::migrateLegacyHistory);
        byte[] committed = Files.readAllBytes(history());
        var reopened = new PublisherKeyStore(trust());
        assertTrue(reopened.migrateLegacyHistory().migrated());
        assertArrayEquals(committed, Files.readAllBytes(history()));
        var after = savedData(root);
        before.forEach((name, hash) -> assertEquals(hash, after.get(name)));
        assertThrows(IOException.class, () -> afterFailure.revoke("key-00", "first revocation evidence"));
        byte[] revocation = Files.readAllBytes(trust().resolve("key-00.revoked.json"));
        assertTrue(Files.exists(trust().resolve("key-00.pub")));
        assertTrue(reopened.loadAll().isEmpty());
        var retried = reopened.revoke("key-00", "retry after committed revocation");
        assertFalse(retried.trusted());
        assertEquals("first revocation evidence", retried.reason());
        assertArrayEquals(revocation, Files.readAllBytes(trust().resolve("key-00.revoked.json")));
        assertFalse(Files.exists(trust().resolve("key-00.pub")));
    }

    @Test void concurrentMigrationAndRevocationWaitForTheSameAtomicPublication() throws Exception {
        publishers(root, 1);
        seed(4096);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = new PublisherKeyStore(trust(), (target, bytes) -> {
            entered.countDown();
            try { if (!release.await(60, TimeUnit.SECONDS)) throw new IOException("fixture timed out"); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IOException(interrupted); }
            PublisherKeyStore.writeNewAtomic(target, bytes);
        });
        var second = new PublisherKeyStore(trust());
        var workers = Executors.newFixedThreadPool(3);
        try {
            var migration = workers.submit(first::migrateLegacyHistory);
            // Reading all4096 real files is fixture preparation, not a production latency guarantee.
            assertTrue(entered.await(60, TimeUnit.SECONDS));
            var contenders = new CountDownLatch(2);
            var retry = workers.submit(() -> { contenders.countDown(); return second.migrateLegacyHistory(); });
            var revocation = workers.submit(() -> { contenders.countDown(); return second.revoke("key-00", "concurrent retirement"); });
            try {
                assertTrue(contenders.await(5, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> retry.get(100, TimeUnit.MILLISECONDS));
                assertThrows(TimeoutException.class, () -> revocation.get(100, TimeUnit.MILLISECONDS));
            } finally { release.countDown(); }
            assertEquals(migration.get(60, TimeUnit.SECONDS), retry.get(60, TimeUnit.SECONDS));
            assertFalse(revocation.get(60, TimeUnit.SECONDS).trusted());
            assertTrue(second.loadAll().isEmpty());
        } finally {
            release.countDown(); workers.shutdownNow();
            assertTrue(workers.awaitTermination(60, TimeUnit.SECONDS));
        }
    }

    @Test void migrationRejectsUnreadableLegacyHistoryWithoutWritingAMarker() throws Exception {
        var store = publishers(root, 1);
        seed(4096);
        Path damaged = trust().resolve("retired-0.revoked.json");
        Files.writeString(damaged, "{broken}");
        var before = savedData(root);
        assertThrows(IOException.class, store::migrateLegacyHistory);
        assertEquals(before, savedData(root));
        assertFalse(Files.exists(history()));
    }

    private Path trust() { return root.resolve("trusted-publishers"); }
    private Path history() { return trust().resolve("history-reserve.v2.json"); }
    private PublisherKeyStore stagedPublishers(int count) throws Exception {
        var store = publishers(root, count);
        Files.copy(trust().resolve("key-00.pub"), root.resolve("publisher-inbox/key-00.pub"));
        return store;
    }

    private void seed(int count) throws Exception {
        for (int index = 0; index < count; index++) {
            String id = "retired-" + index;
            Files.writeString(root.resolve("trusted-publishers").resolve(id + ".revoked.json"),
                    "{\"schemaVersion\":1,\"keyId\":\"" + id + "\",\"fingerprint\":\"" + "0".repeat(64)
                            + "\",\"revokedAt\":\"2026-11-26T00:00:00Z\",\"reason\":\"fixture\"}");
        }
    }
}
