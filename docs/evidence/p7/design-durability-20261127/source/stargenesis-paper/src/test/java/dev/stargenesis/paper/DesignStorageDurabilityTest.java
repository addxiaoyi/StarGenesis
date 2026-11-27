package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignDependency;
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
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class DesignStorageDurabilityTest {
    private static final UUID AUTHOR = new UUID(0, 81), REVIEWER = new UUID(0, 82);
    private static final String REASON = "Revise the map";
    @TempDir Path directory;
    enum Fault { BEFORE, AFTER, DIRECTORY }
    enum Boundary { SUBMISSION, DECISION, PUBLICATION, CLEANUP, ARCHIVE }

    @ParameterizedTest @MethodSource("decisionFailures")
    void everyDecisionBoundaryPreservesRecoveryProofAndStopsDependentCommits(
            boolean approved, Boundary boundary, Fault fault) throws Exception {
        Fixture f = new Fixture(boundary, fault);
        f.queue.submit(f.candidate, AUTHOR);
        var before = snapshot();
        f.ops.armed = true;
        var failure = assertThrows(DesignStorage.CommitUncertainException.class, () -> f.decide(approved));
        assertTrue(f.ops.triggered); assertTrue(failure.getMessage().contains("paused"));
        assertTrue(failure.getMessage().contains("uncertain"));
        f.ops.armed = false;
        var visible = snapshot();
        boolean applied = fault != Fault.BEFORE;
        boolean decision = boundary != Boundary.DECISION || applied;
        boolean publication = approved && (boundary == Boundary.CLEANUP || boundary == Boundary.PUBLICATION && applied);
        boolean pending = boundary != Boundary.CLEANUP || !applied;
        assertEquals(decision, Files.exists(f.decision()));
        assertEquals(publication, Files.exists(f.release()));
        assertEquals(pending, Files.exists(f.pending()));
        if (boundary == Boundary.DECISION && !applied) assertEquals(before, visible);
        byte[] decisionBytes = decision ? Files.readAllBytes(f.decision()) : null;
        if (boundary == Boundary.PUBLICATION) {
            f.assertPublicationPaused(failure);
            assertEquals(1, f.queue.listPending().size());
            assertSame(failure, assertThrows(DesignStorage.CommitUncertainException.class,
                    () -> f.queue.inspectDecision(f.hash)));
        } else f.assertQueuePaused(failure);
        assertSame(failure, assertThrows(DesignStorage.CommitUncertainException.class, () -> f.decide(approved)));
        assertEquals(visible, snapshot());

        var releases = new PublishedDesignStore(directory.resolve("published-designs"), f.codec);
        var restarted = new ArenaReviewQueue(directory, f.codec, releases, f.trust);
        if (decision) {
            // A durable review is historical authorization; current reviewer revocation cannot erase it.
            assertTrue(f.trust.revoke(REVIEWER));
            if (approved) assertEquals(f.candidate, restarted.recoverSignedApproval(f.hash, REVIEWER, f.signature(true)));
            else restarted.reject(f.hash, REVIEWER, REASON, f.signature(false));
        } else {
            if (approved) assertEquals(f.candidate, restarted.approve(f.hash, REVIEWER, f.signature(true)));
            else restarted.reject(f.hash, REVIEWER, REASON, f.signature(false));
        }
        assertTrue(restarted.listPending().isEmpty());
        assertEquals(approved, releases.findArenaByHash(f.hash).isPresent());
        if (decisionBytes != null) assertArrayEquals(decisionBytes, Files.readAllBytes(f.decision()));
        var recovered = snapshot();
        if (approved) assertEquals(f.candidate, restarted.recoverSignedApproval(f.hash, REVIEWER, f.signature(true)));
        else restarted.reject(f.hash, REVIEWER, REASON, f.signature(false));
        assertEquals(recovered, snapshot(), "Repeated recovery must preserve the immutable decision and release");
        assertThrows(IOException.class, () -> restarted.reject(f.hash, REVIEWER, "Different decision", f.signature(false)));
    }

    @ParameterizedTest @EnumSource(Fault.class)
    void uncertainSubmissionPausesQueriesAndCannotBecomeAnApprovalBeforeRestart(Fault fault) throws Exception {
        Fixture f = new Fixture(Boundary.SUBMISSION, fault);
        f.ops.armed = true;
        var failure = assertThrows(DesignStorage.CommitUncertainException.class, () -> f.queue.submit(f.candidate, AUTHOR));
        f.ops.armed = false;
        assertEquals(fault != Fault.BEFORE, Files.exists(f.pending()));
        assertFalse(Files.exists(f.decision())); assertFalse(Files.exists(f.release()));
        var visible = snapshot(); f.assertQueuePaused(failure);
        assertSame(failure, assertThrows(DesignStorage.CommitUncertainException.class, () -> f.decide(true)));
        assertEquals(visible, snapshot());
        var queue = new ArenaReviewQueue(directory, f.codec, f.releases, f.trust);
        assertEquals(f.candidate, queue.submit(f.candidate, AUTHOR));
        assertEquals(f.candidate, queue.approve(f.hash, REVIEWER, f.signature(true)));
        assertTrue(queue.listPending().isEmpty());
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void successfulDecisionCompletesEveryDirectoryBarrierInCausalOrder(boolean approved) throws Exception {
        Fixture f = new Fixture(null, null);
        f.queue.submit(f.candidate, AUTHOR);
        assertEquals(List.of(Boundary.SUBMISSION), f.ops.commits);
        f.decide(approved);
        assertEquals(approved ? List.of(Boundary.SUBMISSION, Boundary.DECISION, Boundary.PUBLICATION, Boundary.CLEANUP)
                : List.of(Boundary.SUBMISSION, Boundary.DECISION, Boundary.CLEANUP), f.ops.commits);
        var before = snapshot(); int commits = f.ops.commits.size();
        f.decide(approved); assertEquals(before, snapshot()); assertEquals(commits, f.ops.commits.size());
    }

    @ParameterizedTest @EnumSource(Fault.class)
    void uncertainArchiveImportBlocksDiscoveryAndCloneConfirmationUntilReadOnlyRecovery(Fault fault) throws Exception {
        DesignCodec codec = new DesignCodec(); DesignExchange exchange = new DesignExchange(codec);
        var key = DesignExchange.newSigningKey();
        String first = example("blueprint.json"), second = example("program.json");
        byte[] artifact = exchange.sign(first, key).encode(), next = exchange.sign(second, key).encode();
        var trust = new DesignSigningTrustFileStore(directory);
        trust.trust(codec.load(first).metadata().author(), key.getPublic().getEncoded());
        trust.trust(codec.load(second).metadata().author(), key.getPublic().getEncoded());
        FaultOperations ops = new FaultOperations(Boundary.ARCHIVE, fault);
        var store = new SignedDesignArchiveStore(new DesignStorage(directory.resolve("design-library"), "Archive", ops), exchange);
        var imported = store.importSigned(artifact, trust);
        var service = new DesignCloneService(store, trust, 128);
        UUID actor = imported.document().metadata().author();
        var confirmation = new DesignCloneService.Confirmation(actor, imported.artifactHash(), DesignKind.BLUEPRINT, null, null);
        service.prepare(actor, imported.artifactHash(), DesignKind.BLUEPRINT);
        ops.armed = true;
        var failure = assertThrows(DesignStorage.CommitUncertainException.class, () -> store.importSigned(next, trust));
        ops.armed = false;
        var visible = snapshot();
        for (Operation action : List.<Operation>of(store::list, () -> store.find(imported.artifactHash()),
                () -> store.findTrusted(imported.artifactHash(), trust), () -> store.find("0".repeat(64)),
                () -> store.importSigned(artifact, trust),
                () -> new DesignLibraryCatalog(store, trust).page(actor, DesignKind.BLUEPRINT, 1),
                () -> confirmation.apply(actor, service, null, null, bytes -> fail("Paused archive overwrote draft"))))
            assertSame(failure, assertThrows(DesignStorage.CommitUncertainException.class, action::run));
        assertEquals(visible, snapshot());
        var recovered = new SignedDesignArchiveStore(directory, exchange);
        assertEquals(fault == Fault.BEFORE ? 1 : 2, recovered.list().size());
        assertEquals(imported, recovered.findTrusted(imported.artifactHash(), trust).orElseThrow());
        assertEquals(visible, snapshot(), "Reading an uncertain archive must not rewrite signed bytes");
        var added = recovered.importSigned(next, trust);
        assertEquals(added, recovered.importSigned(next, trust));
        assertEquals(2, recovered.list().size());
        assertArrayEquals(next, Files.readAllBytes(directory.resolve("design-library/" + added.artifactHash() + ".sgdesign")));
    }

    @ParameterizedTest @ValueSource(strings = {"release", "review", "archive"})
    void precommitAndRecoveryFailuresLeaveStoresRetryable(String kind) throws Exception {
        AtomicBoolean fail = new AtomicBoolean(false);
        var storage = new DesignStorage(directory.resolve(kind), kind, new DesignStorage.FileOperations() {
            @Override void forceDirectory(Path path) throws IOException {
                if (fail.getAndSet(false)) throw new IOException("recovery barrier failed");
                super.forceDirectory(path);
            }
        });
        Path target = storage.root().resolve("entry");
        storage.writeImmutable(target, new byte[] {1, 2, 3});
        var before = snapshot(); fail.set(true);
        assertThrows(IOException.class, () -> storage.check(storage.root(), false));
        storage.requireAvailable(); assertEquals(before, snapshot());
        assertTrue(storage.check(storage.root(), false));
        fail.set(true);
        assertThrows(IOException.class, () -> storage.writeImmutable(target.resolveSibling("next"), new byte[] {4}));
        storage.requireAvailable(); assertEquals(before, snapshot());
        storage.writeImmutable(target.resolveSibling("next"), new byte[] {4});
        fail.set(true); assertThrows(IOException.class, () -> storage.remove(target));
        storage.requireAvailable(); assertTrue(Files.exists(target)); storage.remove(target);
        assertFalse(Files.exists(target));
    }

    @ParameterizedTest @ValueSource(strings = {"release", "review", "archive"})
    void unsupportedAtomicPublicationCanRetryWithOriginalBytes(String kind) throws Exception {
        AtomicBoolean fail = new AtomicBoolean(true);
        var storage = new DesignStorage(directory.resolve(kind), kind, new DesignStorage.FileOperations() {
            @Override void move(Path temporary, Path target) throws IOException {
                if (fail.getAndSet(false)) throw new AtomicMoveNotSupportedException(temporary.toString(), target.toString(), "fixture");
                super.move(temporary, target);
            }
        });
        Path target = storage.root().resolve("entry");
        assertThrows(IOException.class, () -> storage.writeImmutable(target, new byte[] {1}));
        storage.requireAvailable(); assertFalse(Files.exists(target));
        storage.writeImmutable(target, new byte[] {1});
        assertArrayEquals(new byte[] {1}, Files.readAllBytes(target));
        assertThrows(IOException.class, () -> storage.writeImmutable(target, new byte[] {2}));
        assertArrayEquals(new byte[] {1}, Files.readAllBytes(target));
    }

    @Test
    void parentBarrierFailureStopsCreationUntilTheSameParentIsSynced() throws Exception {
        AtomicBoolean fail = new AtomicBoolean(true), retried = new AtomicBoolean();
        var storage = new DesignStorage(directory.resolve("new/plugin/catalog"), "Catalog", new DesignStorage.FileOperations() {
            @Override void forceDirectory(Path path) throws IOException {
                if (path.equals(directory)) {
                    if (fail.getAndSet(false)) throw new IOException("parent barrier failed");
                    retried.set(true);
                }
                super.forceDirectory(path);
            }
        });
        Path target = storage.root().resolve("identity/entry");
        assertThrows(IOException.class, () -> storage.writeImmutable(target, new byte[] {1}));
        assertTrue(Files.isDirectory(directory.resolve("new"))); assertFalse(Files.exists(directory.resolve("new/plugin")));
        storage.writeImmutable(target, new byte[] {1}); assertTrue(retried.get());
        assertArrayEquals(new byte[] {1}, Files.readAllBytes(target));
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void linkedPluginDirectoryCannotSupplyPublishedOrArchivedAuthorization(boolean dangling) throws Exception {
        Path data = directory.resolve("plugin"), backup = directory.resolve("backup");
        DesignCodec codec = new DesignCodec(); var rules = starter(codec);
        var releases = new PublishedDesignStore(data.resolve("published-designs"), codec); releases.seedBundled(rules);
        var archive = new SignedDesignArchiveStore(data, new DesignExchange(codec));
        Files.move(data, backup); Files.createSymbolicLink(data, dangling ? directory.resolve("missing") : backup);
        assertThrows(IOException.class, () -> releases.list(DesignKind.ARENA_RULESET));
        assertThrows(IOException.class, () -> releases.seedBundled(rules));
        assertThrows(IOException.class, () -> releases.requireCanEdit(rules, rules.metadata().author()));
        assertThrows(IOException.class, archive::list);
        assertThrows(IOException.class, () -> archive.find("0".repeat(64)));
        Files.delete(data); Files.move(backup, data);
        assertEquals(List.of(rules), releases.list(DesignKind.ARENA_RULESET));
        assertTrue(archive.list().isEmpty());
    }

    private static Stream<Arguments> decisionFailures() {
        return Stream.of(true, false).flatMap(approved -> Stream.of(Boundary.DECISION, Boundary.PUBLICATION, Boundary.CLEANUP)
                .filter(boundary -> approved || boundary != Boundary.PUBLICATION)
                .flatMap(boundary -> Stream.of(Fault.values()).map(fault -> Arguments.of(approved, boundary, fault))));
    }

    private final class Fixture {
        final DesignCodec codec = new DesignCodec();
        final FaultOperations ops;
        final PublishedDesignStore releases;
        final ArenaReviewQueue queue;
        final ArenaReviewTrustFileStore trust = new ArenaReviewTrustFileStore(directory);
        final KeyPair key = DesignExchange.newSigningKey();
        final ArenaRuleset candidate;
        final String hash;
        Fixture(Boundary boundary, Fault fault) throws IOException {
            ops = new FaultOperations(boundary, fault);
            releases = new PublishedDesignStore(new DesignStorage(directory.resolve("published-designs"), "Published design", ops), codec);
            var starter = starter(codec); releases.seedBundled(starter);
            var editor = ArenaRulesetEditorSession.create(AUTHOR, starter); editor.preview();
            candidate = (ArenaRuleset) codec.load(editor.save(codec)); hash = candidate.metadata().hash();
            trust.trust(REVIEWER, key.getPublic().getEncoded());
            queue = new ArenaReviewQueue(new DesignStorage(directory.resolve("arena-reviews"), "Arena review", ops), codec, releases, trust);
            ops.commits.clear();
        }
        Path pending() { return directory.resolve("arena-reviews/pending/" + hash + ".submission"); }
        Path decision() { return directory.resolve("arena-reviews/decisions/" + hash + ".decision"); }
        Path release() throws Exception {
            String identity = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(candidate.metadata().id().value().getBytes(StandardCharsets.UTF_8)));
            return directory.resolve("published-designs/" + identity + "/" + candidate.metadata().version() + "-" + hash + ".json");
        }
        String signature(boolean approved) {
            return Base64.getEncoder().encodeToString(ArenaReviewSignature.sign(hash, REVIEWER,
                    approved ? ArenaReviewSignature.Outcome.APPROVE : ArenaReviewSignature.Outcome.REJECT,
                    approved ? "" : REASON, key));
        }
        void decide(boolean approved) throws IOException {
            if (approved) queue.approve(hash, REVIEWER, signature(true));
            else queue.reject(hash, REVIEWER, REASON, signature(false));
        }
        void assertQueuePaused(DesignStorage.CommitUncertainException failure) {
            for (Operation action : List.<Operation>of(queue::listPending, () -> queue.listDecisions(1),
                    () -> queue.inspectCandidate(hash), () -> queue.inspectDecision(hash), () -> queue.inspectCandidate("0".repeat(64)),
                    () -> queue.submit(candidate, AUTHOR), () -> queue.recoverSignedApproval(hash, REVIEWER, signature(true))))
                assertSame(failure, assertThrows(DesignStorage.CommitUncertainException.class, action::run));
        }
        void assertPublicationPaused(DesignStorage.CommitUncertainException failure) {
            var dependency = new DesignDependency(candidate.metadata().id(), candidate.metadata().version(), hash);
            for (Operation action : List.<Operation>of(() -> releases.list(DesignKind.ARENA_RULESET),
                    () -> releases.findExact(dependency), () -> releases.findArenaByHash(hash),
                    () -> releases.personalArena(AUTHOR), () -> releases.requireCanEdit(candidate, AUTHOR),
                    () -> releases.validatePublication(candidate, AUTHOR), () -> releases.publish(candidate, AUTHOR),
                    () -> releases.seedBundled(starter(codec)), () -> releases.arenaPage(AUTHOR, 1),
                    () -> releases.cloneableArena(candidate.metadata().id().value(), candidate.metadata().version())))
                assertSame(failure, assertThrows(DesignStorage.CommitUncertainException.class, action::run));
        }
    }

    private static final class FaultOperations extends DesignStorage.FileOperations {
        final Boundary selected;
        final Fault fault;
        final List<Boundary> commits = new ArrayList<>();
        boolean armed, triggered;
        Path pending;
        Boundary pendingBoundary;
        FaultOperations(Boundary selected, Fault fault) { this.selected = selected; this.fault = fault; }
        @Override void move(Path temporary, Path target) throws IOException {
            Boundary boundary = target.toString().endsWith(".submission") ? Boundary.SUBMISSION
                    : target.toString().endsWith(".decision") ? Boundary.DECISION
                    : target.toString().endsWith(".sgdesign") ? Boundary.ARCHIVE : Boundary.PUBLICATION;
            if (armed && selected == boundary && fault == Fault.BEFORE) failNow();
            super.move(temporary, target);
            if (armed && selected == boundary && fault == Fault.AFTER) failNow();
            pending = target.getParent(); pendingBoundary = boundary;
        }
        @Override void remove(Path target) throws IOException {
            if (armed && selected == Boundary.CLEANUP && fault == Fault.BEFORE) failNow();
            super.remove(target);
            if (armed && selected == Boundary.CLEANUP && fault == Fault.AFTER) failNow();
            pending = target.getParent(); pendingBoundary = Boundary.CLEANUP;
        }
        @Override void forceDirectory(Path path) throws IOException {
            if (path.equals(pending)) {
                if (armed && selected == pendingBoundary && fault == Fault.DIRECTORY) failNow();
                super.forceDirectory(path); commits.add(pendingBoundary); pending = null; pendingBoundary = null;
            } else super.forceDirectory(path);
        }
        void failNow() throws IOException { triggered = true; throw new IOException("injected " + selected + " " + fault); }
    }

    private static String example(String name) throws IOException {
        try (var input = DesignStorageDurabilityTest.class.getResourceAsStream("/examples/" + name)) {
            assertNotNull(input); return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
    private static ArenaRuleset starter(DesignCodec codec) throws IOException { return (ArenaRuleset) codec.load(example("arena_ruleset-v2.json")); }
    private Map<String, String> snapshot() throws IOException {
        Map<String, String> records = new TreeMap<>();
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.filter(Files::isRegularFile).toList())
                records.put(directory.relativize(path).toString(), HexFormat.of().formatHex(Files.readAllBytes(path)));
        }
        return records;
    }
    @FunctionalInterface private interface Operation { void run() throws IOException; }
}
