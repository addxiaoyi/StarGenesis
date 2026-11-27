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
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.util.Base64;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.*;

class ReviewStorageAccessTest {
    private static final UUID REVIEWER = new UUID(0, 81);
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"", "arena-reviews"})
    void inaccessibleParentsNeverHidePendingSubmissionsOrPersistedDecisions(String parent) throws Exception {
        Fixture f = new Fixture();
        withMode(directory.resolve(parent), "rw-------", f.decisionPath, () -> {
            assertThrows(AccessDeniedException.class, f.queue::listPending);
            assertThrows(AccessDeniedException.class, () -> f.queue.listDecisions(1));
            assertThrows(AccessDeniedException.class, () -> f.queue.inspectDecision(f.approved.metadata().hash()));
            assertThrows(AccessDeniedException.class, f::recover);
            assertThrows(AccessDeniedException.class, () -> f.queue.approve(f.pending.metadata().hash(), REVIEWER,
                    f.signature(f.pending, ArenaReviewSignature.Outcome.APPROVE, "")));
        });
        f.assertPreserved();
    }

    @Test
    void inaccessibleDecisionDirectoryCannotLookAbsentToRecoveryOrANewDecision() throws Exception {
        Fixture f = new Fixture();
        withMode(f.decisionPath.getParent(), "rw-------", f.decisionPath, () -> {
            f.assertDecisionReadFailure();
            assertThrows(IOException.class, () -> f.queue.approve(f.pending.metadata().hash(), REVIEWER,
                    f.signature(f.pending, ArenaReviewSignature.Outcome.APPROVE, "")));
            assertThrows(IOException.class, () -> f.queue.reject(f.pending.metadata().hash(), REVIEWER, "Please revise",
                    f.signature(f.pending, ArenaReviewSignature.Outcome.REJECT, "Please revise")));
        });
        f.assertPreserved();
        assertFalse(Files.exists(f.decisionPath.resolveSibling(f.pending.metadata().hash() + ".decision")));
    }

    @Test
    void inaccessiblePendingDirectoryRefusesResubmissionApprovalAndRejection() throws Exception {
        Fixture f = new Fixture();
        withMode(f.pendingPath.getParent(), "rw-------", f.pendingPath, () -> {
            f.assertPendingReadFailure();
            assertThrows(IOException.class, () -> f.queue.reject(f.pending.metadata().hash(), REVIEWER, "Please revise",
                    f.signature(f.pending, ArenaReviewSignature.Outcome.REJECT, "Please revise")));
        });
        f.assertPreserved();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unreadableRecordsRemainVisibleAsFailuresAndRecoverExactly(boolean decision) throws Exception {
        Fixture f = new Fixture(); Path path = decision ? f.decisionPath : f.pendingPath;
        withMode(path, "---------", path, () -> {
            if (decision) f.assertDecisionReadFailure(); else f.assertPendingReadFailure();
        });
        f.assertPreserved();
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void recordSymlinksNeverSatisfyQueriesRetriesOrRecovery(boolean decision, boolean dangling) throws Exception {
        Fixture f = new Fixture(); Path path = decision ? f.decisionPath : f.pendingPath;
        Path saved = directory.resolve("saved-record"); byte[] original = Files.readAllBytes(path);
        Files.move(path, saved);
        try {
            Files.createSymbolicLink(path, dangling ? directory.resolve("missing-record") : saved);
            if (decision) f.assertDecisionReadFailure(); else f.assertPendingReadFailure();
            assertTrue(Files.isSymbolicLink(path));
            assertArrayEquals(original, Files.readAllBytes(saved));
        } finally { Files.deleteIfExists(path); Files.move(saved, path); }
        f.assertPreserved();
    }

    @ParameterizedTest
    @CsvSource({"true,0", "true,2049", "false,0", "false,262657"})
    void invalidSizesFailBeforeAnyReviewStateChange(boolean decision, int size) throws Exception {
        Fixture f = new Fixture(); Path path = decision ? f.decisionPath : f.pendingPath;
        Files.write(path, new byte[size]);
        if (decision) f.assertDecisionReadFailure(); else f.assertPendingReadFailure();
        assertEquals(size, Files.size(path));
    }

    @Test
    void absentQueuesStillSupportFirstSubmissionAndSignedDecision() throws Exception {
        DesignCodec codec = new DesignCodec();
        PublishedDesignStore releases = new PublishedDesignStore(directory.resolve("published-designs"), codec);
        ArenaReviewTrustFileStore trust = new ArenaReviewTrustFileStore(directory);
        ArenaReviewQueue queue = new ArenaReviewQueue(directory, codec, releases, trust);
        assertTrue(queue.listPending().isEmpty());
        assertTrue(queue.listDecisions(1).decisions().isEmpty());
        assertTrue(queue.inspectDecision("0".repeat(64)).isEmpty());
        releases.seedBundled(starter(codec));
        ArenaRuleset candidate = candidate(codec, new UUID(0, 84));
        queue.submit(candidate, candidate.metadata().author());
        var keys = DesignExchange.newSigningKey(); trust.trust(REVIEWER, keys.getPublic().getEncoded());
        String proof = Base64.getEncoder().encodeToString(ArenaReviewSignature.sign(candidate.metadata().hash(),
                REVIEWER, ArenaReviewSignature.Outcome.APPROVE, "", keys));
        assertEquals(candidate, queue.approve(candidate.metadata().hash(), REVIEWER, proof));
        assertTrue(queue.listPending().isEmpty());
        assertEquals(candidate, queue.recoverSignedApproval(candidate.metadata().hash(), REVIEWER, proof));
    }

    private void withMode(Path path, String mode, Path unreadable, Operation assertions) throws Exception {
        assumeTrue(Files.getFileStore(path).supportsFileAttributeView("posix"));
        var original = Files.getPosixFilePermissions(path);
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode));
            assumeFalse(Files.isReadable(unreadable), "Requires enforced POSIX read/search permissions");
            assertions.run();
        } finally { Files.setPosixFilePermissions(path, original); }
    }

    private static ArenaRuleset starter(DesignCodec codec) throws IOException {
        try (var input = ReviewStorageAccessTest.class.getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            assertNotNull(input);
            return (ArenaRuleset) codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static ArenaRuleset candidate(DesignCodec codec, UUID author) throws IOException {
        var editor = ArenaRulesetEditorSession.create(author, starter(codec)); editor.preview();
        return (ArenaRuleset) codec.load(editor.save(codec));
    }

    @FunctionalInterface private interface Operation { void run() throws Exception; }

    private final class Fixture {
        final DesignCodec codec = new DesignCodec();
        final PublishedDesignStore releases = new PublishedDesignStore(directory.resolve("published-designs"), codec);
        final KeyPair keys = DesignExchange.newSigningKey();
        final ArenaReviewTrustFileStore trust = new ArenaReviewTrustFileStore(directory);
        final ArenaReviewQueue queue = new ArenaReviewQueue(directory, codec, releases, trust);
        final ArenaRuleset approved = candidate(codec, new UUID(0, 82)), pending = candidate(codec, new UUID(0, 83));
        final Path decisionPath = directory.resolve("arena-reviews/decisions").resolve(approved.metadata().hash() + ".decision");
        final Path pendingPath = directory.resolve("arena-reviews/pending").resolve(pending.metadata().hash() + ".submission");
        final byte[] decisionBytes, pendingBytes;
        Fixture() throws IOException {
            releases.seedBundled(starter(codec)); trust.trust(REVIEWER, keys.getPublic().getEncoded());
            queue.submit(approved, approved.metadata().author());
            queue.approve(approved.metadata().hash(), REVIEWER, signature(approved, ArenaReviewSignature.Outcome.APPROVE, ""));
            queue.submit(pending, pending.metadata().author());
            decisionBytes = Files.readAllBytes(decisionPath); pendingBytes = Files.readAllBytes(pendingPath);
        }
        String signature(ArenaRuleset candidate, ArenaReviewSignature.Outcome outcome, String reason) {
            return Base64.getEncoder().encodeToString(ArenaReviewSignature.sign(
                    candidate.metadata().hash(), REVIEWER, outcome, reason, keys));
        }
        ArenaRuleset recover() throws IOException {
            return queue.recoverSignedApproval(approved.metadata().hash(), REVIEWER,
                    signature(approved, ArenaReviewSignature.Outcome.APPROVE, ""));
        }
        void assertDecisionReadFailure() {
            assertThrows(IOException.class, () -> queue.listDecisions(1));
            assertThrows(IOException.class, () -> queue.inspectDecision(approved.metadata().hash()));
            assertThrows(IOException.class, this::recover);
        }
        void assertPendingReadFailure() {
            assertThrows(IOException.class, queue::listPending);
            assertThrows(IOException.class, () -> queue.submit(pending, pending.metadata().author()));
            assertThrows(IOException.class, () -> queue.approve(pending.metadata().hash(), REVIEWER,
                    signature(pending, ArenaReviewSignature.Outcome.APPROVE, "")));
        }
        void assertPreserved() throws IOException {
            assertArrayEquals(decisionBytes, Files.readAllBytes(decisionPath));
            assertArrayEquals(pendingBytes, Files.readAllBytes(pendingPath));
            assertEquals(1, queue.listPending().size()); assertEquals(1, queue.listDecisions(1).decisions().size());
            assertEquals(ArenaReviewQueue.PublicationState.PUBLISHED,
                    queue.inspectDecision(approved.metadata().hash()).orElseThrow().publication());
            assertEquals(approved, recover());
        }
    }
}
