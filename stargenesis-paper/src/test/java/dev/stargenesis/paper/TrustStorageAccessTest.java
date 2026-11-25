package dev.stargenesis.paper;

import dev.stargenesis.design.ArenaReviewSignature;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.ArenaRulesetEditorSession;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.DesignExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.*;

class TrustStorageAccessTest {
    private static final UUID ID = new UUID(0, 71);
    @TempDir Path directory;
    enum Kind { PUBLISHER, REVIEWER }

    @ParameterizedTest
    @CsvSource({"PUBLISHER,true", "PUBLISHER,false", "REVIEWER,true", "REVIEWER,false"})
    void deniedSearchNeverReportsMissingAndFailedRevocationPreservesThePin(Kind kind, boolean parent)
            throws Exception {
        Fixture fixture = new Fixture(kind);
        byte[] original = Files.readAllBytes(fixture.record);
        withMode(parent ? directory : fixture.record.getParent(), "rw-------", () -> {
            assumeFalse(Files.isReadable(fixture.record), "Requires enforced POSIX search permissions");
            if (parent) assertThrows(IOException.class, fixture::count);
            else assertEquals(1, fixture.count()); // Listing names does not require directory search.
            fixture.assertReadFailure();
            assertThrows(IOException.class, fixture::revoke);
            assertThrows(IOException.class, () -> fixture.trust(DesignExchange.newSigningKey().getPublic().getEncoded()));
        });
        fixture.assertPreserved(original);
        assertTrue(fixture.revoke());
        assertTrue(fixture.publicKey().isEmpty());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void unreadableRecordFailsLookupAndListThenRecoversExactly(Kind kind) throws Exception {
        Fixture fixture = new Fixture(kind);
        byte[] original = Files.readAllBytes(fixture.record);
        withMode(fixture.record, "---------", () -> {
            assumeFalse(Files.isReadable(fixture.record), "Requires enforced POSIX read permissions");
            assertEquals(1, fixture.count());
            fixture.assertReadFailure();
        });
        fixture.assertPreserved(original);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void failedRotationAndRevocationCannotSilentlyLeaveAnOldPin(Kind kind) throws Exception {
        Fixture fixture = new Fixture(kind);
        byte[] original = Files.readAllBytes(fixture.record);
        byte[] rotated = DesignExchange.newSigningKey().getPublic().getEncoded();
        withMode(fixture.record.getParent(), "r-xr-xr-x", () -> {
            assumeFalse(Files.isWritable(fixture.record.getParent()), "Requires enforced POSIX write permissions");
            assertThrows(IOException.class, () -> fixture.trust(rotated));
            assertThrows(IOException.class, fixture::revoke);
            fixture.assertPreserved(original);
        });
        fixture.assertPreserved(original);
        fixture.trust(rotated);
        assertArrayEquals(rotated, fixture.publicKey().orElseThrow());
        assertEquals(1, fixture.count());
        assertTrue(fixture.revoke());
    }

    @ParameterizedTest
    @CsvSource({"PUBLISHER,true", "PUBLISHER,false", "REVIEWER,true", "REVIEWER,false"})
    void symlinksAreNeverReadRotatedOrRevoked(Kind kind, boolean dangling) throws Exception {
        Fixture fixture = new Fixture(kind);
        byte[] original = Files.readAllBytes(fixture.record);
        Path saved = directory.resolve("original.key");
        Files.move(fixture.record, saved);
        try {
            Files.createSymbolicLink(fixture.record, dangling ? directory.resolve("missing.key") : saved);
            fixture.assertReadFailure();
            assertThrows(IOException.class, () -> fixture.trust(fixture.key));
            assertThrows(IOException.class, fixture::revoke);
            assertTrue(Files.isSymbolicLink(fixture.record));
            assertArrayEquals(original, Files.readAllBytes(saved));
        } finally {
            Files.deleteIfExists(fixture.record);
            Files.move(saved, fixture.record);
        }
        fixture.assertPreserved(original);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void directoryAtRecordPathIsNotReplacedOrRemoved(Kind kind) throws Exception {
        Fixture fixture = new Fixture(kind);
        Files.delete(fixture.record);
        Files.createDirectory(fixture.record);
        fixture.assertReadFailure();
        assertThrows(IOException.class, () -> fixture.trust(fixture.key));
        assertThrows(IOException.class, fixture::revoke);
        assertTrue(Files.isDirectory(fixture.record));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void revocationDoesNotRequireDecodingOrReadingARegularRecord(Kind kind) throws Exception {
        Fixture fixture = new Fixture(kind);
        Files.write(fixture.record, new byte[] {1, 2, 3});
        fixture.assertReadFailure();
        assertTrue(fixture.revoke());
        fixture.trust(fixture.key);
        withMode(fixture.record, "---------", () -> {
            assumeFalse(Files.isReadable(fixture.record), "Requires enforced POSIX read permissions");
            fixture.assertReadFailure();
            assertTrue(fixture.revoke());
        });
        assertFalse(Files.exists(fixture.record));
        assertFalse(fixture.revoke());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void genuinelyAbsentStoresRetainTheirEmptySemantics(Kind kind) throws Exception {
        Fixture fixture = new Fixture(kind);
        assertTrue(fixture.revoke());
        Files.delete(fixture.record.getParent());
        assertEquals(0, fixture.count());
        assertEquals(0, fixture.loadedCount());
        assertTrue(fixture.publicKey().isEmpty());
        assertFalse(fixture.revoke());
        fixture.trust(fixture.key);
        assertArrayEquals(fixture.key, fixture.publicKey().orElseThrow());
        assertEquals(1, fixture.loadedCount());
    }

    @Test
    void signedImportsRejectInaccessiblePinsAndRevokedKeys() throws Exception {
        DesignCodec codec = new DesignCodec();
        DesignExchange exchange = new DesignExchange(codec);
        String json = example("blueprint.json");
        UUID author = codec.load(json).metadata().author();
        var key = DesignExchange.newSigningKey();
        byte[] artifact = exchange.sign(json, key).encode();
        DesignSigningTrustFileStore store = new DesignSigningTrustFileStore(directory);
        store.trust(author, key.getPublic().getEncoded());
        assertEquals(codec.load(json), exchange.verify(artifact, store).document());
        withMode(directory, "rw-------", () -> {
            assumeFalse(Files.isReadable(directory.resolve("design-trust").resolve(author + ".key")));
            var failure = assertThrows(IllegalStateException.class, () -> exchange.verify(artifact, store));
            assertInstanceOf(IOException.class, failure.getCause());
            assertThrows(IOException.class, () -> store.revoke(author));
        });
        assertEquals(codec.load(json), exchange.verify(artifact, store).document());
        assertTrue(store.revoke(author));
        assertThrows(SecurityException.class, () -> exchange.verify(artifact, store));
    }

    @Test
    void approvalCannotPersistADecisionWhenReviewerTrustIsInaccessible() throws Exception {
        DesignCodec codec = new DesignCodec();
        ArenaRuleset starter = (ArenaRuleset) codec.load(example("arena_ruleset-v2.json"));
        PublishedDesignStore releases = new PublishedDesignStore(directory.resolve("published-designs"), codec);
        releases.seedBundled(starter);
        ArenaRulesetEditorSession editor = ArenaRulesetEditorSession.create(new UUID(0, 72), starter);
        editor.preview();
        ArenaRuleset candidate = (ArenaRuleset) codec.load(editor.save(codec));
        ArenaReviewTrustFileStore trust = new ArenaReviewTrustFileStore(directory);
        var key = DesignExchange.newSigningKey();
        trust.trust(ID, key.getPublic().getEncoded());
        ArenaReviewQueue queue = new ArenaReviewQueue(directory, codec, releases, trust);
        queue.submit(candidate, candidate.metadata().author());
        String hash = candidate.metadata().hash();
        String signature = Base64.getEncoder().encodeToString(ArenaReviewSignature.sign(
                hash, ID, ArenaReviewSignature.Outcome.APPROVE, "", key));
        withMode(directory.resolve("arena-review-trust"), "rw-------", () -> {
            assumeFalse(Files.isReadable(directory.resolve("arena-review-trust").resolve(ID + ".key")));
            var failure = assertThrows(IllegalStateException.class, () -> queue.approve(hash, ID, signature));
            assertInstanceOf(IOException.class, failure.getCause());
            assertFalse(Files.exists(directory.resolve("arena-reviews/decisions").resolve(hash + ".decision")));
            assertTrue(releases.findArenaByHash(hash).isEmpty());
            assertEquals(1, queue.listPending().size());
        });
        assertEquals(candidate, queue.approve(hash, ID, signature));
        assertTrue(queue.listPending().isEmpty());
    }

    private void withMode(Path path, String deniedMode, Operation assertions) throws Exception {
        assumeTrue(Files.getFileStore(path).supportsFileAttributeView("posix"));
        var original = Files.getPosixFilePermissions(path);
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(deniedMode));
            assertions.run();
        } finally {
            if (Files.exists(path)) Files.setPosixFilePermissions(path, original);
        }
    }

    private static String example(String name) throws IOException {
        try (var input = TrustStorageAccessTest.class.getResourceAsStream("/examples/" + name)) {
            assertNotNull(input);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @FunctionalInterface private interface Operation { void run() throws Exception; }

    private final class Fixture {
        final Kind kind;
        final DesignSigningTrustFileStore publisher = new DesignSigningTrustFileStore(directory);
        final ArenaReviewTrustFileStore reviewer = new ArenaReviewTrustFileStore(directory);
        final byte[] key = DesignExchange.newSigningKey().getPublic().getEncoded();
        final Path record;
        Fixture(Kind kind) throws IOException {
            this.kind = kind;
            record = directory.resolve(kind == Kind.PUBLISHER ? "design-trust" : "arena-review-trust")
                    .resolve(ID + ".key");
            trust(key);
        }
        int count() throws IOException { return kind == Kind.PUBLISHER ? publisher.count() : reviewer.count(); }
        int loadedCount() throws IOException {
            return kind == Kind.PUBLISHER ? publisher.loadAll().size() : reviewer.loadAll().size();
        }
        Optional<byte[]> publicKey() { return kind == Kind.PUBLISHER ? publisher.publicKey(ID) : reviewer.publicKey(ID); }
        void trust(byte[] encoded) throws IOException {
            if (kind == Kind.PUBLISHER) publisher.trust(ID, encoded);
            else reviewer.trust(ID, encoded);
        }
        boolean revoke() throws IOException { return kind == Kind.PUBLISHER ? publisher.revoke(ID) : reviewer.revoke(ID); }
        void assertReadFailure() {
            assertThrows(IOException.class, this::loadedCount);
            assertInstanceOf(IOException.class, assertThrows(IllegalStateException.class, this::publicKey).getCause());
        }
        void assertPreserved(byte[] original) throws IOException {
            assertArrayEquals(original, Files.readAllBytes(record));
            assertArrayEquals(key, publicKey().orElseThrow());
            assertEquals(1, count());
            assertEquals(1, loadedCount());
        }
    }
}
