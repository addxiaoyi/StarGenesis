package dev.stargenesis.paper.design;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.api.design.DesignPermissions;
import dev.stargenesis.design.Blueprint;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.SignedDesignCodec;
import dev.stargenesis.paper.runtime.DocumentWriteRace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SignedDesignPackageStoreConcurrencyTest {
    private static final UUID OWNER = new UUID(0, 10051), OTHER_OWNER = new UUID(0, 10052);
    private static final DesignId ID = new DesignId("player:concurrent-import");
    private static final String KEY_ID = "publisher.concurrent-2026";
    @TempDir Path root;

    @Test void conflictingHashCannotReplaceTheFirstImport() throws Exception { conflictingImport(false, false); }
    @Test void conflictingPublisherCannotReplaceTheFirstImport() throws Exception { conflictingImport(true, false); }
    @Test void concurrentImportsCannotExceedTheLastOwnerSlot() throws Exception { conflictingImport(false, true); }

    private void conflictingImport(boolean otherPublisher, boolean lastSlot) throws Exception {
        KeyPair keys = trust(KEY_ID);
        stage("first", ID, 0, KEY_ID, keys);
        var second = new SignedDesignPackageStore(root);
        if (lastSlot) for (int i = 0; i < SignedDesignPackageStore.MAX_IMPORTS_PER_PLAYER - 1; i++) {
            stage("seed", new DesignId("player:seed-" + i), 0, KEY_ID, keys);
            second.install(OWNER, "seed");
        }
        String nextKey = otherPublisher ? "publisher.other-2026" : KEY_ID;
        KeyPair nextKeys = otherPublisher ? trust(nextKey) : keys;
        DesignId nextId = lastSlot ? new DesignId("player:last-slot") : ID;
        stage("second", nextId, otherPublisher ? 0 : 1, nextKey, nextKeys);
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = paused(writing, release);

        var saved = DocumentWriteRace.rejectsContender(() -> first.install(OWNER, "first"),
                () -> second.install(OWNER, "second"), writing, release);

        assertEquals(saved.documentHash(), second.load(OWNER, ID).metadata().hash());
        assertEquals(saved, second.install(OWNER, "first"));
        assertEquals(lastSlot ? 64 : 1, second.list(OWNER).size());
        if (lastSlot) assertFalse(Files.exists(importedPath(OWNER, nextId)));
        assertNoTemporaryFiles(OWNER);
    }

    @Test void identicalConcurrentImportReturnsOriginalEnvelopeWithoutAnotherWrite() throws Exception {
        KeyPair keys = trust(KEY_ID);
        String envelope = stage("first", ID, 0, KEY_ID, keys);
        Files.writeString(root.resolve("design-inbox/second.json"), "\n" + envelope + "\n");
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = paused(writing, release);
        var writes = new AtomicInteger();
        var second = new SignedDesignPackageStore(root, (target, bytes) -> {
            writes.incrementAndGet();
            SignedDesignPackageStore.writeAtomic(target, bytes);
        });

        var result = contending(() -> first.install(OWNER, "first"),
                () -> second.install(OWNER, "second"), writing, release, () -> { });

        assertEquals(result.first(), result.second());
        assertEquals(envelope, result.first().signedEnvelope());
        assertEquals(0, writes.get());
        assertEquals(List.of(result.first()), second.list(OWNER));
        byte[] before = Files.readAllBytes(importedPath(OWNER, ID));
        assertEquals(result.first(), new SignedDesignPackageStore(root).install(OWNER, "second"));
        assertArrayEquals(before, Files.readAllBytes(importedPath(OWNER, ID)));
    }

    @Test void sameDesignIdForDifferentOwnersKeepsSeparateImports() throws Exception {
        KeyPair keys = trust(KEY_ID);
        stage("first", ID, 0, KEY_ID, keys);
        stage("second", ID, 1, KEY_ID, keys);
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = paused(writing, release);
        var second = new SignedDesignPackageStore(root);

        var result = contending(() -> first.install(OWNER, "first"),
                () -> second.install(OTHER_OWNER, "second"), writing, release, () -> { });

        assertNotEquals(result.first().documentHash(), result.second().documentHash());
        assertEquals(List.of(result.first()), second.list(OWNER));
        assertEquals(List.of(result.second()), second.list(OTHER_OWNER));
    }

    @Test void failedWriteReleasesLockAndRetryReplacesOnlyTemporaryBytes() throws Exception {
        KeyPair keys = trust(KEY_ID);
        stage("first", ID, 0, KEY_ID, keys);
        var failing = new SignedDesignPackageStore(root, (target, bytes) -> {
            Files.writeString(target.resolveSibling(target.getFileName() + ".tmp"), "interrupted write");
            throw new IOException("Injected before publication");
        });
        assertThrows(IOException.class, () -> failing.install(OWNER, "first"));
        assertFalse(Files.exists(importedPath(OWNER, ID)));

        var retry = new SignedDesignPackageStore(root);
        var saved = retry.install(OWNER, "first");
        assertEquals(saved.documentHash(), retry.load(OWNER, ID).metadata().hash());
        assertEquals(List.of(saved), retry.list(OWNER));
        assertNoTemporaryFiles(OWNER);
    }

    @Test void failureAfterPublicationReleasesLockAndRetryPreservesCommittedBytes() throws Exception {
        KeyPair keys = trust(KEY_ID);
        stage("first", ID, 0, KEY_ID, keys);
        var failing = new SignedDesignPackageStore(root, (target, bytes) -> {
            SignedDesignPackageStore.writeAtomic(target, bytes);
            throw new IOException("Injected after publication");
        });
        assertThrows(IOException.class, () -> failing.install(OWNER, "first"));
        byte[] before = Files.readAllBytes(importedPath(OWNER, ID));
        var retry = new SignedDesignPackageStore(root, (target, bytes) -> fail("Retry must not rewrite a committed import"));
        var saved = retry.install(OWNER, "first");
        assertEquals(1, saved.schemaVersion());
        assertEquals(saved.documentHash(), retry.load(OWNER, ID).metadata().hash());
        assertArrayEquals(before, Files.readAllBytes(importedPath(OWNER, ID)));
    }

    @Test void queuedImportChecksPublisherRevocationAfterEarlierPublication() throws Exception {
        KeyPair keys = trust(KEY_ID);
        stage("first", ID, 0, KEY_ID, keys);
        DesignId nextId = new DesignId("player:queued");
        stage("second", nextId, 0, KEY_ID, keys);
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = paused(writing, release);
        var second = new SignedDesignPackageStore(root);

        contending(() -> first.install(OWNER, "first"),
                () -> assertThrows(IOException.class, () -> second.install(OWNER, "second")), writing, release,
                () -> new PublisherKeyStore(root.resolve("trusted-publishers")).revoke(KEY_ID, "retired while queued"));

        // Trust checks are snapshots: the already validated writer may commit, but later reads must reject it.
        assertTrue(Files.exists(importedPath(OWNER, ID)));
        byte[] before = Files.readAllBytes(importedPath(OWNER, ID));
        assertFalse(Files.exists(importedPath(OWNER, nextId)));
        assertThrows(IOException.class, () -> second.load(OWNER, ID));
        assertThrows(IOException.class, () -> second.list(OWNER));
        assertThrows(IOException.class, () -> second.install(OWNER, "first"));
        assertArrayEquals(before, Files.readAllBytes(importedPath(OWNER, ID)));
    }

    @Test void queuedImportReadsTheCurrentInboxAfterAcquiringLock() throws Exception {
        KeyPair keys = trust(KEY_ID);
        stage("first", ID, 0, KEY_ID, keys);
        DesignId nextId = new DesignId("player:queued");
        stage("second", nextId, 0, KEY_ID, keys);
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = paused(writing, release);
        var second = new SignedDesignPackageStore(root);

        contending(() -> first.install(OWNER, "first"),
                () -> assertThrows(IOException.class, () -> second.install(OWNER, "second")), writing, release,
                () -> Files.writeString(root.resolve("design-inbox/second.json"), "invalid envelope"));

        assertFalse(Files.exists(importedPath(OWNER, nextId)));
        assertEquals(1, second.list(OWNER).size());
    }

    @Test void listWaitsForPublicationAndReturnsVerifiedEntries() throws Exception { concurrentRead(true); }
    @Test void loadWaitsForPublicationAndReturnsVerifiedDocument() throws Exception { concurrentRead(false); }

    private void concurrentRead(boolean list) throws Exception {
        KeyPair keys = trust(KEY_ID);
        stage("first", ID, 0, KEY_ID, keys);
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = paused(writing, release);
        var second = new SignedDesignPackageStore(root);
        var result = contending(() -> first.install(OWNER, "first"), () -> list
                ? second.list(OWNER).getFirst().documentHash() : second.load(OWNER, ID).metadata().hash(),
                writing, release, () -> { });
        assertEquals(result.first().documentHash(), result.second());
    }

    @Test void nonRegularLockRejectsAllEntryPointsWithoutChangingSavedImport() throws Exception {
        KeyPair keys = trust(KEY_ID);
        stage("first", ID, 0, KEY_ID, keys);
        var store = new SignedDesignPackageStore(root);
        store.install(OWNER, "first");
        byte[] before = Files.readAllBytes(importedPath(OWNER, ID));
        Path lock = root.resolve("imports/.documents.lock");
        Files.deleteIfExists(lock);
        Files.createDirectory(lock);
        assertThrows(IOException.class, () -> store.install(OWNER, "first"));
        assertThrows(IOException.class, () -> store.list(OWNER));
        assertThrows(IOException.class, () -> store.load(OWNER, ID));
        assertArrayEquals(before, Files.readAllBytes(importedPath(OWNER, ID)));
    }

    private SignedDesignPackageStore paused(CountDownLatch writing, CountDownLatch release) throws IOException {
        return new SignedDesignPackageStore(root, (file, bytes) -> {
            DocumentWriteRace.hold(writing, release);
            SignedDesignPackageStore.writeAtomic(file, bytes);
        });
    }

    private KeyPair trust(String keyId) throws Exception {
        KeyPair keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Path directory = root.resolve("trusted-publishers");
        Files.createDirectories(directory);
        Files.writeString(directory.resolve(keyId + ".pub"), "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getEncoder().encodeToString(keys.getPublic().getEncoded()) + "\n-----END PUBLIC KEY-----\n");
        return keys;
    }

    private String stage(String alias, DesignId id, int x, String keyId, KeyPair keys) throws Exception {
        var metadata = new DesignMetadata(id, 1, "1.0.0", OWNER, "unit-test", List.of(), "",
                new DesignPermissions(false, false, Set.of()));
        var blueprint = new Blueprint(metadata, List.of(new Blueprint.Component("core", "core", x, 0, 0, 0)), List.of());
        var designs = new DesignCodec();
        String envelope = new SignedDesignCodec(designs).sign(designs.load(designs.seal(blueprint)), keyId, keys.getPrivate());
        Files.createDirectories(root.resolve("design-inbox"));
        Files.writeString(root.resolve("design-inbox").resolve(alias + ".json"), envelope);
        return envelope;
    }

    private Path importedPath(UUID owner, DesignId id) throws Exception {
        String hash = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(id.value().getBytes(StandardCharsets.UTF_8)));
        return root.resolve("imports").resolve(owner.toString()).resolve(hash + ".json");
    }

    private void assertNoTemporaryFiles(UUID owner) throws IOException {
        try (var files = Files.list(root.resolve("imports").resolve(owner.toString()))) {
            assertFalse(files.anyMatch(path -> path.getFileName().toString().endsWith(".tmp")));
        }
    }

    private static <A, B> Results<A, B> contending(Callable<A> first, Callable<B> second,
            CountDownLatch writing, CountDownLatch release, CheckedAction beforeRelease) throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        try {
            var pending = executor.submit(first);
            if (!writing.await(5, TimeUnit.SECONDS)) {
                if (pending.isDone()) pending.get(1, TimeUnit.SECONDS);
                fail("First writer did not reach publication");
            }
            var started = new CountDownLatch(1);
            var contender = executor.submit(() -> { started.countDown(); return second.call(); });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> contender.get(250, TimeUnit.MILLISECONDS),
                    "The second operation must wait for publication");
            beforeRelease.run();
            release.countDown();
            return new Results<>(pending.get(10, TimeUnit.SECONDS), contender.get(10, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private record Results<A, B>(A first, B second) { }
    @FunctionalInterface private interface CheckedAction { void run() throws Exception; }
}
