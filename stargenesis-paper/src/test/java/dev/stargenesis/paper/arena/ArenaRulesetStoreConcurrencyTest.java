package dev.stargenesis.paper.arena;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.api.design.DesignPermissions;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.paper.runtime.DocumentWriteRace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ArenaRulesetStoreConcurrencyTest {
    private static final UUID AUTHOR = new UUID(0, 970), EDITOR = new UUID(0, 971),
            REVIEWER = new UUID(0, 972), OTHER_REVIEWER = new UUID(0, 973);
    private static final DesignId ID = new DesignId("player:concurrent-arena");
    @TempDir Path root;
    private final CountDownLatch writing = new CountDownLatch(1), release = new CountDownLatch(1);

    @Test void concurrentCreationCannotReplaceTheFirstDraft() throws Exception {
        var other = new ArenaRulesetStore(root);
        var first = blocked("drafts");
        var saved = reject(() -> first.create(AUTHOR, ID), () -> other.create(AUTHOR, ID));
        assertEquals(saved, other.loadDraft(AUTHOR, ID).orElseThrow());
        assertEquals(1, other.listDrafts(AUTHOR).size());
    }

    @Test void concurrentSaveRechecksTheCommittedHash() throws Exception {
        var other = new ArenaRulesetStore(root);
        var initial = other.create(AUTHOR, ID);
        var first = blocked("drafts");
        var saved = reject(() -> first.saveDraft(AUTHOR, resized(initial, 20), initial.metadata().hash()),
                () -> other.saveDraft(AUTHOR, resized(initial, 24), initial.metadata().hash()));
        assertEquals(saved, other.loadDraft(AUTHOR, ID).orElseThrow());
    }

    @Test void cloneCannotOverwriteAConcurrentlyCreatedDraft() throws Exception {
        var other = new ArenaRulesetStore(root);
        var first = blocked("drafts");
        var saved = reject(() -> first.create(AUTHOR, ID),
                () -> other.clonePublished(AUTHOR, new DesignId("genesis:arena_ruleset"), ID));
        assertEquals(saved, other.loadDraft(AUTHOR, ID).orElseThrow());
    }

    @Test void createAndSaveCannotBothConsumeTheLastDraftSlot() throws Exception {
        var other = new ArenaRulesetStore(root);
        for (int i = 0; i < ArenaRulesetStore.MAX_DRAFTS_PER_AUTHOR - 1; i++)
            other.create(AUTHOR, new DesignId("player:seed-" + i));
        var first = blocked("drafts");
        reject(() -> first.create(AUTHOR, ID),
                () -> other.saveDraft(AUTHOR, candidate(AUTHOR, new DesignId("player:overflow"), "1.0.0"), ""));
        assertEquals(ArenaRulesetStore.MAX_DRAFTS_PER_AUTHOR, other.listDrafts(AUTHOR).size());
        assertTrue(other.loadDraft(AUTHOR, new DesignId("player:overflow")).isEmpty());
    }

    @Test void concurrentSubmissionCannotReplaceThePendingRecord() throws Exception {
        var other = new ArenaRulesetStore(root);
        var draft = publicDraft(other);
        var first = blocked("reviews");
        var saved = reject(() -> submit(first, draft), () -> submit(other, draft));
        assertEquals(saved, other.reviewRecord(ID, "1.0.0").orElseThrow());
        assertEquals(List.of(saved), other.pendingReviews());
    }

    @Test void concurrentSubmissionCannotClaimAnotherAuthorsIdentity() throws Exception {
        var other = new ArenaRulesetStore(root);
        var draft = publicDraft(other);
        var impostor = other.saveDraft(EDITOR, candidate(EDITOR, ID, "2.0.0"), "");
        var first = blocked("reviews");
        var saved = reject(() -> submit(first, draft), () -> {
            var denied = assertThrows(SecurityException.class, () -> submit(other, impostor));
            throw new IOException("Identity is owned by the first submitter", denied);
        });
        assertEquals(List.of(saved), other.pendingReviews());
        assertTrue(other.reviewRecord(ID, "2.0.0").isEmpty());
    }

    @Test void submissionRechecksPermissionAfterConcurrentRevocation() throws Exception {
        var other = new ArenaRulesetStore(root);
        var draft = publicDraft(other);
        var shared = other.saveDraft(AUTHOR, permissions(draft, new DesignPermissions(true, true, Set.of(EDITOR))),
                draft.metadata().hash());
        var first = blocked("drafts");
        var saved = reject(() -> first.saveDraft(AUTHOR, permissions(shared, new DesignPermissions(true, true, Set.of())),
                shared.metadata().hash()), () -> {
            var denied = assertThrows(SecurityException.class, () -> other.submitForReview(EDITOR, ID, shared.metadata().hash()));
            throw new IOException("Editing permission revoked", denied);
        });
        assertEquals(saved, other.loadDraft(AUTHOR, ID).orElseThrow());
        assertTrue(other.pendingReviews().isEmpty());
    }

    @Test void approvalCannotReplaceAConcurrentRejection() throws Exception {
        var other = submitted();
        var first = blocked("reviews");
        var saved = reject(() -> first.rejectReview(REVIEWER, ID, "1.0.0", "Revise unit budget"),
                () -> other.approveReview(OTHER_REVIEWER, ID, "1.0.0"));
        assertEquals(saved, other.reviewRecord(ID, "1.0.0").orElseThrow());
        assertTrue(other.loadPublished(ID, "1.0.0").isEmpty());
        assertEquals(0, jsonCount("published"));
    }

    @Test void rejectionCannotReplaceAConcurrentApproval() throws Exception {
        var other = submitted();
        var first = blocked("reviews");
        var saved = reject(() -> first.approveReview(REVIEWER, ID, "1.0.0"),
                () -> other.rejectReview(OTHER_REVIEWER, ID, "1.0.0", "Late rejection"));
        assertEquals(saved, other.reviewRecord(ID, "1.0.0").orElseThrow());
        assertEquals(saved.contentHash(), other.loadPublished(ID, "1.0.0").orElseThrow().metadata().hash());
    }

    @Test void concurrentReviewerCannotReplaceTheApprovingIdentity() throws Exception {
        var other = submitted();
        var first = blocked("reviews");
        var saved = reject(() -> first.approveReview(REVIEWER, ID, "1.0.0"), () -> {
            var denied = assertThrows(SecurityException.class, () -> other.approveReview(OTHER_REVIEWER, ID, "1.0.0"));
            throw new IOException("Only the approving reviewer can resume", denied);
        });
        assertEquals(REVIEWER, saved.reviewer());
        assertEquals(saved, other.reviewRecord(ID, "1.0.0").orElseThrow());
    }

    @Test void concurrentSubmissionsCannotExceedTheReviewRecordBudget() throws Exception {
        var other = new ArenaRulesetStore(root);
        var firstDraft = publicDraft(other);
        var secondDraft = other.saveDraft(AUTHOR, candidate(AUTHOR, new DesignId("player:second"), "1.0.0"), "");
        seedCatalog(ArenaRulesetStore.MAX_REVIEW_RECORDS - 1, false);
        var first = blocked("reviews");
        // Real 512-record validation may take several seconds on a loaded Windows filesystem.
        DocumentWriteRace.rejectsContender(() -> submit(first, firstDraft), () -> submit(other, secondDraft), writing, release, 30);
        assertEquals(ArenaRulesetStore.MAX_REVIEW_RECORDS, other.pendingReviews().size());
        assertTrue(other.reviewRecord(secondDraft.metadata().id(), "1.0.0").isEmpty());
    }

    @Test void concurrentApprovalsCannotExceedThePublishedCatalogBudget() throws Exception {
        var other = submitted();
        var second = other.saveDraft(AUTHOR, candidate(AUTHOR, new DesignId("player:second"), "1.0.0"), "");
        submit(other, second);
        seedCatalog(ArenaRulesetStore.MAX_PUBLISHED_ARENAS - 1, true);
        var first = blocked("published");
        DocumentWriteRace.rejectsContender(() -> first.approveReview(REVIEWER, ID, "1.0.0"),
                () -> other.approveReview(REVIEWER, second.metadata().id(), "1.0.0"), writing, release, 30);
        assertEquals(ArenaRulesetStore.MAX_PUBLISHED_ARENAS, jsonCount("published"));
        assertEquals(ArenaRulesetStore.MAX_PUBLISHED_ARENAS + 1, other.catalog().size()); // Includes bundled starter.
        assertEquals(ArenaRulesetStore.ReviewStatus.PENDING, other.reviewRecord(second.metadata().id(), "1.0.0").orElseThrow().status());
    }

    @Test void sameReviewerRetryWaitsForPublicationWithoutRewritingTheDecision() throws Exception {
        retryPublication(false);
    }

    @Test void waitingOriginalReviewerCanResumeAfterPublicationFailure() throws Exception {
        retryPublication(true);
    }

    private void retryPublication(boolean failFirst) throws Exception {
        var other = submitted();
        var secondWrites = new AtomicInteger();
        var retry = new ArenaRulesetStore(root, (path, bytes) -> {
            secondWrites.incrementAndGet();
            ArenaRulesetStore.writeAtomic(path, bytes);
        });
        var first = new ArenaRulesetStore(root, (path, bytes) -> {
            if (category(path).equals("published")) {
                DocumentWriteRace.hold(writing, release);
                if (failFirst) throw new IOException("Injected publication failure");
            }
            ArenaRulesetStore.writeAtomic(path, bytes);
        });
        var executor = Executors.newFixedThreadPool(2);
        try {
            var pending = executor.submit(() -> first.approveReview(REVIEWER, ID, "1.0.0"));
            assertTrue(writing.await(5, TimeUnit.SECONDS));
            var approved = other.reviewRecord(ID, "1.0.0").orElseThrow();
            assertEquals(ArenaRulesetStore.ReviewStatus.APPROVED, approved.status());
            assertTrue(other.loadPublished(ID, "1.0.0").isEmpty());
            var started = new CountDownLatch(1);
            var contender = executor.submit(() -> {
                started.countDown();
                return retry.approveReview(REVIEWER, ID, "1.0.0");
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            try { assertThrows(TimeoutException.class, () -> contender.get(250, TimeUnit.MILLISECONDS)); }
            finally { release.countDown(); }
            if (failFirst) {
                var failed = assertThrows(ExecutionException.class, () -> pending.get(10, TimeUnit.SECONDS));
                assertInstanceOf(IOException.class, failed.getCause());
            } else assertEquals(approved, pending.get(10, TimeUnit.SECONDS));
            assertEquals(approved, contender.get(10, TimeUnit.SECONDS));
            assertEquals(approved, other.reviewRecord(ID, "1.0.0").orElseThrow());
            assertEquals(approved.contentHash(), other.loadPublished(ID, "1.0.0").orElseThrow().metadata().hash());
            assertEquals(failFirst ? 1 : 0, secondWrites.get());
            assertEquals(1, jsonCount("published"));
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private ArenaRulesetStore submitted() throws IOException {
        var store = new ArenaRulesetStore(root);
        submit(store, publicDraft(store));
        return store;
    }

    private ArenaRuleset publicDraft(ArenaRulesetStore store) throws IOException {
        return store.saveDraft(AUTHOR, candidate(AUTHOR, ID, "1.0.0"), "");
    }

    private ArenaRulesetStore.ReviewRecord submit(ArenaRulesetStore store, ArenaRuleset draft) throws IOException {
        return store.submitForReview(draft.metadata().author(), draft.metadata().id(), draft.metadata().hash());
    }

    private ArenaRulesetStore blocked(String directory) throws IOException {
        return new ArenaRulesetStore(root, (path, bytes) -> {
            if (category(path).equals(directory)) DocumentWriteRace.hold(writing, release);
            ArenaRulesetStore.writeAtomic(path, bytes);
        });
    }

    private String category(Path path) { return root.relativize(path).getName(0).toString(); }

    private <T> T reject(Callable<T> first, Callable<?> second) throws Exception {
        return DocumentWriteRace.rejectsContender(first, second, writing, release);
    }

    private long jsonCount(String directory) throws IOException {
        try (var files = Files.list(root.resolve(directory))) {
            return files.filter(path -> path.toString().endsWith(".json")).count();
        }
    }

    // Valid isolated fixtures avoid O(n^2) setup through the submission API at the 512-record boundary.
    private void seedCatalog(int count, boolean published) throws Exception {
        var codec = new DesignCodec();
        var mapper = new ObjectMapper();
        for (int i = 0; i < count; i++) {
            var arena = (ArenaRuleset) codec.load(codec.seal(candidate(AUTHOR, new DesignId("player:fixture-" + i), "1.0.0")));
            var metadata = arena.metadata();
            String file = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((metadata.id().value() + "@1.0.0").getBytes(StandardCharsets.UTF_8))) + ".json";
            var record = new ArenaRulesetStore.ReviewRecord(1, AUTHOR, metadata.id(), "1.0.0", metadata.hash(),
                    published ? ArenaRulesetStore.ReviewStatus.APPROVED : ArenaRulesetStore.ReviewStatus.PENDING,
                    "2026-01-01T00:00:00Z", published ? REVIEWER : null, "", published ? "2026-01-01T00:00:01Z" : "");
            Files.write(root.resolve("reviews").resolve(file), mapper.writeValueAsBytes(record));
            if (published) Files.writeString(root.resolve("published").resolve(file), codec.write(arena));
        }
    }

    private static ArenaRuleset candidate(UUID author, DesignId id, String version) {
        return new ArenaRuleset(new DesignMetadata(id, DesignCodec.SCHEMA_VERSION, version, author,
                "player:draft", List.of(), "", new DesignPermissions(true, true, Set.of())), 16, 16, 1200, 4);
    }

    private static ArenaRuleset resized(ArenaRuleset draft, int width) {
        var old = draft.metadata();
        return new ArenaRuleset(new DesignMetadata(old.id(), old.schemaVersion(), old.version(), old.author(),
                old.source(), old.dependencies(), "", old.permissions()), width, draft.height(), draft.durationSteps(), draft.unitBudget());
    }

    private static ArenaRuleset permissions(ArenaRuleset draft, DesignPermissions permissions) {
        var old = draft.metadata();
        return new ArenaRuleset(new DesignMetadata(old.id(), old.schemaVersion(), old.version(), old.author(),
                old.source(), old.dependencies(), "", permissions), draft.width(), draft.height(), draft.durationSteps(), draft.unitBudget());
    }
}
