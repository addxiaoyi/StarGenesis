package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignKind;
import dev.stargenesis.design.ArenaReviewSignature;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.ArenaRulesetEditorSession;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.DesignExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class TrustStorageDurabilityTest {
    private static final UUID ID = new UUID(0, 71), OTHER = new UUID(0, 72), NEW = new UUID(0, 73);
    @TempDir Path directory;
    enum Fault { BEFORE, AFTER, DIRECTORY }
    enum Change { CREATE, ROTATE, REVOKE }

    @ParameterizedTest @MethodSource("changesAndFaults")
    void uncertainChangesFenceTheWholeRegistryAndRestartReadsTheVisiblePin(
            TrustStorage.Kind kind, Change change, Fault fault) throws Exception {
        Fixture initial = new Fixture(directory, kind, new TrustStorage.FileOperations());
        byte[] original = key(), other = key(), rotated = key();
        initial.trust(ID, original); initial.trust(OTHER, other);
        var before = snapshot();
        FaultOperations operations = new FaultOperations(fault);
        Fixture store = new Fixture(directory, kind, operations);
        UUID changed = change == Change.CREATE ? NEW : ID;
        Operation action = change == Change.REVOKE ? () -> store.revoke(changed) : () -> store.trust(changed, rotated);
        var failure = assertThrows(TrustStorage.CommitUncertainException.class, action::run);
        assertTrue(operations.triggered);
        assertTrue(failure.getMessage().contains("paused"));
        assertTrue(failure.getMessage().contains("uncertain"));
        var visible = snapshot();
        if (fault == Fault.BEFORE) assertEquals(before, visible); else assertNotEquals(before, visible);
        int calls = operations.calls;
        for (Operation request : List.<Operation>of(store::count, store::loadAll, () -> store.trust(OTHER, original),
                () -> store.revoke(OTHER), () -> store.revoke(UUID.randomUUID())))
            assertSame(failure, assertThrows(TrustStorage.CommitUncertainException.class, request::run));
        for (UUID id : List.of(ID, OTHER, NEW)) {
            var lookup = assertThrows(IllegalStateException.class, () -> store.publicKey(id));
            assertSame(failure, lookup.getCause());
            assertTrue(lookup.getMessage().contains("paused"));
        }
        assertEquals(calls, operations.calls, "Paused calls must not attempt further storage operations");
        assertEquals(visible, snapshot());
        Fixture independent = new Fixture(directory, kind == TrustStorage.Kind.PUBLISHER
                ? TrustStorage.Kind.REVIEWER : TrustStorage.Kind.PUBLISHER, new TrustStorage.FileOperations());
        independent.trust(OTHER, other); assertArrayEquals(other, independent.publicKey(OTHER).orElseThrow());
        assertTrue(independent.revoke(OTHER));

        Fixture restarted = new Fixture(directory, kind, new TrustStorage.FileOperations());
        assertArrayEquals(other, restarted.publicKey(OTHER).orElseThrow());
        boolean applied = fault != Fault.BEFORE;
        if (change == Change.REVOKE && applied || change == Change.CREATE && !applied)
            assertTrue(restarted.publicKey(changed).isEmpty());
        else assertArrayEquals(applied ? rotated : original, restarted.publicKey(changed).orElseThrow());
        if (change == Change.CREATE) assertArrayEquals(original, restarted.publicKey(ID).orElseThrow());
        int count = 2 + (change == Change.CREATE && applied ? 1 : 0) - (change == Change.REVOKE && applied ? 1 : 0);
        assertEquals(count, restarted.count()); assertEquals(count, restarted.loadAll());
        assertEquals(visible, snapshot(), "Recovery must preserve committed pins and revocations exactly");
        try (var paths = Files.walk(directory)) {
            assertFalse(paths.anyMatch(path -> path.toString().endsWith(".tmp")));
        }
    }

    @ParameterizedTest @EnumSource(TrustStorage.Kind.class)
    void eachMutationCompletesItsDirectoryBarrierBeforeReturning(TrustStorage.Kind kind) throws Exception {
        List<String> commits = new ArrayList<>();
        Fixture store = new Fixture(directory, kind, new TrustStorage.FileOperations() {
            String pending;
            @Override void move(Path temporary, Path target) throws IOException {
                assertNull(pending); super.move(temporary, target); pending = "pin";
            }
            @Override void remove(Path target) throws IOException {
                assertNull(pending); super.remove(target); pending = "revoke";
            }
            @Override void forceDirectory(Path path) throws IOException {
                super.forceDirectory(path);
                if (pending != null) {
                    assertEquals(directory.resolve(kind.directory), path); commits.add(pending); pending = null;
                }
            }
        });
        store.trust(ID, key()); assertEquals(List.of("pin"), commits);
        store.trust(ID, key()); assertEquals(List.of("pin", "pin"), commits);
        assertTrue(store.revoke(ID)); assertEquals(List.of("pin", "pin", "revoke"), commits);
        assertFalse(store.revoke(ID)); assertEquals(List.of("pin", "pin", "revoke"), commits);
    }

    @ParameterizedTest @MethodSource("recoveryReads")
    void failedPrecommitOrRecoveryBarrierPreservesPinsAndCanRetry(TrustStorage.Kind kind, String operation)
            throws Exception {
        byte[] original = key(), rotated = key();
        new Fixture(directory, kind, new TrustStorage.FileOperations()).trust(ID, original);
        var before = snapshot();
        AtomicBoolean fail = new AtomicBoolean(true);
        Fixture store = new Fixture(directory, kind, new TrustStorage.FileOperations() {
            @Override void forceDirectory(Path path) throws IOException {
                if (fail.getAndSet(false)) throw new IOException("recovery barrier failed");
                super.forceDirectory(path);
            }
        });
        Operation action = switch (operation) {
            case "count" -> store::count;
            case "list" -> store::loadAll;
            case "key" -> () -> store.publicKey(ID);
            case "trust" -> () -> store.trust(ID, rotated);
            case "revoke" -> () -> store.revoke(ID);
            default -> throw new AssertionError();
        };
        Throwable failure = operation.equals("key")
                ? assertThrows(IllegalStateException.class, action::run).getCause()
                : assertThrows(IOException.class, action::run);
        assertInstanceOf(IOException.class, failure);
        assertFalse(failure instanceof TrustStorage.CommitUncertainException);
        assertEquals(before, snapshot());
        action.run();
        if (operation.equals("revoke")) assertTrue(store.publicKey(ID).isEmpty());
        else assertArrayEquals(operation.equals("trust") ? rotated : original, store.publicKey(ID).orElseThrow());
    }

    @ParameterizedTest @EnumSource(TrustStorage.Kind.class)
    void unsupportedAtomicMoveCanRetryWithoutRewritingTheOldPin(TrustStorage.Kind kind) throws Exception {
        byte[] original = key(), rotated = key();
        new Fixture(directory, kind, new TrustStorage.FileOperations()).trust(ID, original);
        var before = snapshot();
        AtomicBoolean fail = new AtomicBoolean(true);
        Fixture store = new Fixture(directory, kind, new TrustStorage.FileOperations() {
            @Override void move(Path temporary, Path target) throws IOException {
                if (fail.getAndSet(false)) throw new AtomicMoveNotSupportedException(temporary.toString(), target.toString(), "fixture");
                super.move(temporary, target);
            }
        });
        var failure = assertThrows(IOException.class, () -> store.trust(ID, rotated));
        assertFalse(failure instanceof TrustStorage.CommitUncertainException);
        assertEquals(before, snapshot()); assertArrayEquals(original, store.publicKey(ID).orElseThrow());
        store.trust(ID, rotated); assertArrayEquals(rotated, store.publicKey(ID).orElseThrow());
    }

    @ParameterizedTest @EnumSource(TrustStorage.Kind.class)
    void failedParentBarrierIsRetriedBeforeCreatingTheNextChild(TrustStorage.Kind kind) throws Exception {
        Path data = directory.resolve("new/parent/plugin");
        AtomicBoolean fail = new AtomicBoolean(true), retried = new AtomicBoolean();
        Fixture store = new Fixture(data, kind, new TrustStorage.FileOperations() {
            @Override void forceDirectory(Path path) throws IOException {
                if (path.equals(directory)) {
                    if (fail.getAndSet(false)) throw new IOException("parent barrier failed");
                    retried.set(true);
                }
                super.forceDirectory(path);
            }
        });
        byte[] key = key();
        assertThrows(IOException.class, () -> store.trust(ID, key));
        assertTrue(Files.isDirectory(directory.resolve("new")));
        assertFalse(Files.exists(directory.resolve("new/parent")));
        store.trust(ID, key); assertTrue(retried.get());
        assertArrayEquals(key, new Fixture(data, kind, new TrustStorage.FileOperations()).publicKey(ID).orElseThrow());
    }

    @ParameterizedTest @MethodSource("linkedPaths")
    void pluginAndRegistryLinksCannotAuthorizeRotateOrRevoke(TrustStorage.Kind kind, boolean plugin, boolean dangling)
            throws Exception {
        Path data = directory.resolve("plugin"), backup = directory.resolve("backup");
        Fixture store = new Fixture(data, kind, new TrustStorage.FileOperations());
        byte[] key = key(); store.trust(ID, key);
        Path path = plugin ? data : data.resolve(kind.directory);
        Files.move(path, backup); Files.createSymbolicLink(path, dangling ? directory.resolve("missing") : backup);
        assertThrows(IOException.class, store::count); assertThrows(IOException.class, store::loadAll);
        assertThrows(IllegalStateException.class, () -> store.publicKey(ID));
        assertThrows(IOException.class, () -> store.trust(ID, key));
        assertThrows(IOException.class, () -> store.revoke(ID));
        Files.delete(path); Files.move(backup, path);
        assertArrayEquals(key, store.publicKey(ID).orElseThrow());
    }

    @ParameterizedTest @EnumSource(Fault.class)
    void uncertainPublisherRevocationStopsImportDiscoveryAndOpenCloneConfirmations(Fault fault) throws Exception {
        DesignCodec codec = new DesignCodec();
        DesignExchange exchange = new DesignExchange(codec);
        String json = example("blueprint.json");
        UUID author = codec.load(json).metadata().author();
        var key = DesignExchange.newSigningKey();
        byte[] artifact = exchange.sign(json, key).encode();
        new DesignSigningTrustFileStore(directory).trust(author, key.getPublic().getEncoded());
        var archive = new SignedDesignArchiveStore(directory, exchange);
        var trust = new DesignSigningTrustFileStore(new TrustStorage(directory, TrustStorage.Kind.PUBLISHER, new FaultOperations(fault)));
        var imported = archive.importSigned(artifact, trust);
        var service = new DesignCloneService(archive, trust, 128);
        var confirmation = new DesignCloneService.Confirmation(author, imported.artifactHash(), DesignKind.BLUEPRINT, null, null);
        service.prepare(author, imported.artifactHash(), DesignKind.BLUEPRINT);
        assertEquals(1, new DesignLibraryCatalog(archive, trust).page(author, DesignKind.BLUEPRINT, 1).total());
        var paused = assertThrows(TrustStorage.CommitUncertainException.class, () -> trust.revoke(author));
        var before = snapshot();
        for (Operation use : List.<Operation>of(() -> exchange.verify(artifact, trust), () -> archive.importSigned(artifact, trust),
                () -> archive.findTrusted(imported.artifactHash(), trust),
                () -> new DesignLibraryCatalog(archive, trust).page(author, DesignKind.BLUEPRINT, 1),
                () -> confirmation.apply(author, service, null, null, bytes -> fail("Paused trust must not overwrite a draft"))))
            assertSame(paused, assertThrows(IllegalStateException.class, use::run).getCause());
        assertEquals(before, snapshot());
        assertTrue(archive.find(imported.artifactHash()).isPresent(), "Historical signature inspection is still possible");
        if (fault == Fault.BEFORE) assertEquals(imported.document(), exchange.verify(artifact, new DesignSigningTrustFileStore(directory)).document());
        else assertThrows(SecurityException.class, () -> exchange.verify(artifact, new DesignSigningTrustFileStore(directory)));
    }

    @ParameterizedTest @EnumSource(ArenaReviewSignature.Outcome.class)
    void uncertainReviewerRevocationCannotCreateANewDecision(ArenaReviewSignature.Outcome outcome) throws Exception {
        DesignCodec codec = new DesignCodec();
        var starter = (ArenaRuleset) codec.load(example("arena_ruleset-v2.json"));
        var releases = new PublishedDesignStore(directory.resolve("published-designs"), codec); releases.seedBundled(starter);
        var editor = ArenaRulesetEditorSession.create(OTHER, starter); editor.preview();
        var candidate = (ArenaRuleset) codec.load(editor.save(codec));
        var key = DesignExchange.newSigningKey();
        new ArenaReviewTrustFileStore(directory).trust(ID, key.getPublic().getEncoded());
        var trust = new ArenaReviewTrustFileStore(new TrustStorage(directory, TrustStorage.Kind.REVIEWER, new FaultOperations(Fault.BEFORE)));
        var queue = new ArenaReviewQueue(directory, codec, releases, trust); queue.submit(candidate, OTHER);
        String hash = candidate.metadata().hash(), reason = outcome == ArenaReviewSignature.Outcome.APPROVE ? "" : "needs revision";
        String signature = Base64.getEncoder().encodeToString(ArenaReviewSignature.sign(hash, ID, outcome, reason, key));
        var paused = assertThrows(TrustStorage.CommitUncertainException.class, () -> trust.revoke(ID));
        var before = snapshot();
        Operation review = outcome == ArenaReviewSignature.Outcome.APPROVE ? () -> queue.approve(hash, ID, signature)
                : () -> queue.reject(hash, ID, reason, signature);
        assertSame(paused, assertThrows(IllegalStateException.class, review::run).getCause());
        assertEquals(before, snapshot()); assertEquals(1, queue.listPending().size());
        assertTrue(releases.findArenaByHash(hash).isEmpty());
        assertFalse(Files.exists(directory.resolve("arena-reviews/decisions/" + hash + ".decision")));
        var restarted = new ArenaReviewQueue(directory, codec, releases, new ArenaReviewTrustFileStore(directory));
        if (outcome == ArenaReviewSignature.Outcome.APPROVE) assertEquals(candidate, restarted.approve(hash, ID, signature));
        else restarted.reject(hash, ID, reason, signature);
        assertTrue(restarted.listPending().isEmpty());
    }

    @Test
    void historicalSignedDecisionRemainsRecoverableWhileNewTrustIsPaused() throws Exception {
        DesignCodec codec = new DesignCodec();
        var starter = (ArenaRuleset) codec.load(example("arena_ruleset-v2.json"));
        var releases = new PublishedDesignStore(directory.resolve("published-designs"), codec); releases.seedBundled(starter);
        var editor = ArenaRulesetEditorSession.create(OTHER, starter); editor.preview();
        var candidate = (ArenaRuleset) codec.load(editor.save(codec));
        var key = DesignExchange.newSigningKey();
        new ArenaReviewTrustFileStore(directory).trust(ID, key.getPublic().getEncoded());
        var trust = new ArenaReviewTrustFileStore(new TrustStorage(directory, TrustStorage.Kind.REVIEWER, new FaultOperations(Fault.DIRECTORY)));
        var queue = new ArenaReviewQueue(directory, codec, releases, trust); queue.submit(candidate, OTHER);
        String hash = candidate.metadata().hash();
        String signature = Base64.getEncoder().encodeToString(ArenaReviewSignature.sign(hash, ID, ArenaReviewSignature.Outcome.APPROVE, "", key));
        queue.approve(hash, ID, signature);
        assertThrows(TrustStorage.CommitUncertainException.class, () -> trust.revoke(ID));
        var before = snapshot();
        assertEquals(candidate, queue.recoverSignedApproval(hash, ID, signature));
        assertEquals(before, snapshot());
    }

    private static Stream<Arguments> changesAndFaults() {
        return Stream.of(TrustStorage.Kind.values()).flatMap(kind -> Stream.of(Change.values())
                .flatMap(change -> Stream.of(Fault.values()).map(fault -> Arguments.of(kind, change, fault))));
    }
    private static Stream<Arguments> recoveryReads() {
        return Stream.of(TrustStorage.Kind.values()).flatMap(kind -> Stream.of("count", "list", "key", "trust", "revoke")
                .map(operation -> Arguments.of(kind, operation)));
    }
    private static Stream<Arguments> linkedPaths() {
        return Stream.of(TrustStorage.Kind.values()).flatMap(kind -> Stream.of(true, false)
                .flatMap(plugin -> Stream.of(true, false).map(dangling -> Arguments.of(kind, plugin, dangling))));
    }
    private static byte[] key() { return DesignExchange.newSigningKey().getPublic().getEncoded(); }
    private static String example(String name) throws IOException {
        try (var input = TrustStorageDurabilityTest.class.getResourceAsStream("/examples/" + name)) {
            assertNotNull(input); return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
    private Map<String, String> snapshot() throws IOException {
        Map<String, String> records = new TreeMap<>();
        try (var files = Files.walk(directory)) {
            for (Path path : files.filter(Files::isRegularFile).toList())
                records.put(directory.relativize(path).toString(), java.util.HexFormat.of().formatHex(Files.readAllBytes(path)));
        }
        return records;
    }
    private static final class Fixture {
        final DesignSigningTrustFileStore publisher;
        final ArenaReviewTrustFileStore reviewer;
        Fixture(Path data, TrustStorage.Kind kind, TrustStorage.FileOperations operations) {
            TrustStorage storage = new TrustStorage(data, kind, operations);
            publisher = kind == TrustStorage.Kind.PUBLISHER ? new DesignSigningTrustFileStore(storage) : null;
            reviewer = kind == TrustStorage.Kind.REVIEWER ? new ArenaReviewTrustFileStore(storage) : null;
        }
        int count() throws IOException { return publisher != null ? publisher.count() : reviewer.count(); }
        int loadAll() throws IOException { return publisher != null ? publisher.loadAll().size() : reviewer.loadAll().size(); }
        Optional<byte[]> publicKey(UUID id) { return publisher != null ? publisher.publicKey(id) : reviewer.publicKey(id); }
        void trust(UUID id, byte[] key) throws IOException { if (publisher != null) publisher.trust(id, key); else reviewer.trust(id, key); }
        boolean revoke(UUID id) throws IOException { return publisher != null ? publisher.revoke(id) : reviewer.revoke(id); }
    }
    private static final class FaultOperations extends TrustStorage.FileOperations {
        final Fault fault;
        Path pending;
        boolean triggered;
        int calls;
        FaultOperations(Fault fault) { this.fault = fault; }
        @Override void move(Path temporary, Path target) throws IOException {
            calls++; if (fault == Fault.BEFORE) failNow(); super.move(temporary, target);
            if (fault == Fault.AFTER) failNow(); pending = target.getParent();
        }
        @Override void remove(Path target) throws IOException {
            calls++; if (fault == Fault.BEFORE) failNow(); super.remove(target);
            if (fault == Fault.AFTER) failNow(); pending = target.getParent();
        }
        @Override void forceDirectory(Path path) throws IOException {
            calls++; if (path.equals(pending)) failNow(); super.forceDirectory(path);
        }
        void failNow() throws IOException { triggered = true; throw new IOException("injected " + fault); }
    }
    @FunctionalInterface private interface Operation { void run() throws IOException; }
}
