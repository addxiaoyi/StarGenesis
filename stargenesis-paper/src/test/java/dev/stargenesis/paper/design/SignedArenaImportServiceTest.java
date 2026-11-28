package dev.stargenesis.paper.design;

import dev.stargenesis.api.design.*;
import dev.stargenesis.design.*;
import dev.stargenesis.paper.arena.ArenaRulesetStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;

import static dev.stargenesis.paper.design.DesignCommandFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class SignedArenaImportServiceTest {
    private static final DesignId SOURCE = new DesignId("publisher:arena"), TARGET = new DesignId("player:arena-copy");
    @TempDir Path root;

    @Test void signedRulesetBecomesAPrivateEditableDraftWithExactProvenance() throws Exception {
        var f = new Fixture(); var original = f.shared(List.of());
        var before = savedData(root.resolve("imports"));
        var saved = f.service.cloneArena(OWNER, SOURCE, TARGET);
        assertEquals(OWNER, saved.metadata().author());
        assertEquals("1.0.0", saved.metadata().version());
        assertEquals(new DesignPermissions(false, false, Set.of()), saved.metadata().permissions());
        assertEquals("signed-clone:" + KEY + ":" + OTHER + ":publisher:arena@2.3.4#" + original.metadata().hash(), saved.metadata().source());
        assertEquals(24, saved.width()); assertEquals(18, saved.height());
        assertEquals(900, saved.durationSteps()); assertEquals(8, saved.unitBudget());
        var reopened = new ArenaRulesetStore(root.resolve("arenas"));
        assertEquals(saved, reopened.loadDraft(OWNER, TARGET).orElseThrow());
        assertThrows(SecurityException.class, () -> reopened.loadDraft(OTHER, TARGET));
        var workspace = new ArenaRulesetWorkspace(saved); workspace.resize(32, 28);
        var edited = reopened.saveDraft(OWNER, workspace.current(), saved.metadata().hash());
        assertEquals(32, edited.width()); assertEquals(saved.metadata().source(), edited.metadata().source());
        assertEquals(before, savedData(root.resolve("imports")));
        assertTrue(reopened.reviewRecord(TARGET, "1.0.0").isEmpty());
        assertTrue(reopened.latestPublished(TARGET).isEmpty());
    }

    @Test void importCannotSkipPublicLicenseAndIndependentReviewBeforePlay() throws Exception {
        var f = new Fixture(); f.shared(List.of());
        var saved = f.service.cloneArena(OWNER, SOURCE, TARGET);
        assertThrows(SecurityException.class, () -> f.arenas.submitForReview(OWNER, TARGET, saved.metadata().hash()));
        assertThrows(IOException.class, () -> f.arenas.requirePinnedPlayable(TARGET.value(), "1.0.0", saved.metadata().hash()));
        var publicDraft = f.makePublic(saved);
        var submitted = f.arenas.submitForReview(OWNER, TARGET, publicDraft.metadata().hash());
        assertEquals(ArenaRulesetStore.ReviewStatus.PENDING, submitted.status());
        assertTrue(f.arenas.catalog().stream().noneMatch(d -> d.metadata().id().equals(TARGET)));
        assertThrows(SecurityException.class, () -> f.arenas.approveReview(OWNER, TARGET, "1.0.0"));
        assertThrows(IOException.class, () -> f.arenas.requirePinnedPlayable(TARGET.value(), "1.0.0", publicDraft.metadata().hash()));
        f.arenas.approveReview(OTHER, TARGET, "1.0.0");
        assertEquals(publicDraft, f.arenas.requirePinnedPlayable(TARGET.value(), "1.0.0", publicDraft.metadata().hash()));
    }

    @Test void declaredDependenciesRemainEditableButMissingPinsBlockSubmission() throws Exception {
        var f = new Fixture();
        var dependency = new DesignDependency(new DesignId("publisher:missing"), "1.0.0", "a".repeat(64));
        f.shared(List.of(dependency));
        var copy = f.service.cloneArena(OWNER, SOURCE, TARGET);
        assertEquals(List.of(dependency), copy.metadata().dependencies());
        var ready = f.makePublic(copy);
        assertThrows(IOException.class, () -> f.arenas.submitForReview(OWNER, TARGET, ready.metadata().hash()));
        assertTrue(f.arenas.pendingReviews().isEmpty());
        var edit = new ArenaRulesetWorkspace(ready); edit.removeDependency(dependency.id().value());
        var fixed = f.arenas.saveDraft(OWNER, edit.current(), ready.metadata().hash());
        assertEquals(ArenaRulesetStore.ReviewStatus.PENDING, f.arenas.submitForReview(OWNER, TARGET, fixed.metadata().hash()).status());
    }

    @Test void anotherImportedPackageDoesNotEnterThePublicationDependencyRegistry() throws Exception {
        var f = new Fixture();
        var depId = new DesignId("publisher:private-dependency");
        var depMetadata = new DesignMetadata(depId, 1, "1.0.0", OTHER, "independent-package", List.of(), "", new DesignPermissions(true, true, Set.of()));
        var dependency = stageDocument(root, f.keys, "dependency", new ArenaRuleset(depMetadata, 16, 16, 100, 4));
        f.imports.install(OWNER, "dependency");
        f.shared(List.of(pin(dependency)));
        var ready = f.makePublic(f.service.cloneArena(OWNER, SOURCE, TARGET));
        assertThrows(IOException.class, () -> f.arenas.submitForReview(OWNER, TARGET, ready.metadata().hash()));
        assertEquals(2, f.imports.list(OWNER).size());
        assertTrue(f.arenas.loadPublished(depId, "1.0.0").isEmpty());
    }

    @Test void exactPublishedReusableDependencyCanPassNormalIndependentReview() throws Exception {
        var f = new Fixture();
        var dependency = f.publishDependency(true);
        f.shared(List.of(pin(dependency)));
        var ready = f.makePublic(f.service.cloneArena(OWNER, SOURCE, TARGET));
        f.arenas.submitForReview(OWNER, TARGET, ready.metadata().hash());
        f.arenas.approveReview(OTHER, TARGET, "1.0.0");
        assertEquals(ready, f.arenas.requirePinnedPlayable(TARGET.value(), "1.0.0", ready.metadata().hash()));
    }

    @Test void publishedDependencyWithoutReuseLicenseBlocksImportedDraft() throws Exception {
        var f = new Fixture();
        var dependency = f.publishDependency(false);
        f.shared(List.of(pin(dependency)));
        var ready = f.makePublic(f.service.cloneArena(OWNER, SOURCE, TARGET));
        assertThrows(SecurityException.class, () -> f.arenas.submitForReview(OWNER, TARGET, ready.metadata().hash()));
        assertTrue(f.arenas.reviewRecord(TARGET, "1.0.0").isEmpty());
    }

    @Test void dependencyHashMismatchCannotBeResolvedByIdOrVersionAlone() throws Exception {
        var f = new Fixture(); var dependency = f.publishDependency(true);
        f.shared(List.of(new DesignDependency(dependency.metadata().id(), dependency.metadata().version(), "0".repeat(64))));
        var ready = f.makePublic(f.service.cloneArena(OWNER, SOURCE, TARGET));
        assertThrows(IOException.class, () -> f.arenas.submitForReview(OWNER, TARGET, ready.metadata().hash()));
        assertTrue(f.arenas.pendingReviews().isEmpty());
    }

    @Test void dependencyRemovalAfterSubmissionPreventsApproval() throws Exception {
        var f = new Fixture(); var dependency = f.publishDependency(true);
        f.shared(List.of(pin(dependency)));
        var ready = f.makePublic(f.service.cloneArena(OWNER, SOURCE, TARGET));
        f.arenas.submitForReview(OWNER, TARGET, ready.metadata().hash());
        // Simulate unavailable published content on this test's isolated temporary filesystem.
        try (var files = Files.list(root.resolve("arenas/published"))) {
            Files.move(files.findFirst().orElseThrow(), root.resolve("withheld-dependency.json"));
        }
        assertThrows(IOException.class, () -> f.arenas.approveReview(OTHER, TARGET, "1.0.0"));
        assertEquals(ArenaRulesetStore.ReviewStatus.PENDING, f.arenas.reviewRecord(TARGET, "1.0.0").orElseThrow().status());
        assertTrue(f.arenas.latestPublished(TARGET).isEmpty());
    }

    @Test void rejectedImportedDraftCannotBecomePlayableOrReuseItsRejectedVersion() throws Exception {
        var f = new Fixture(); f.shared(List.of());
        var ready = f.makePublic(f.service.cloneArena(OWNER, SOURCE, TARGET));
        f.arenas.submitForReview(OWNER, TARGET, ready.metadata().hash());
        f.arenas.rejectReview(OTHER, TARGET, "1.0.0", "Reduce duration");
        assertThrows(IOException.class, () -> f.arenas.submitForReview(OWNER, TARGET, ready.metadata().hash()));
        assertThrows(IOException.class, () -> f.arenas.approveReview(OTHER, TARGET, "1.0.0"));
        assertTrue(f.arenas.latestPublished(TARGET).isEmpty());
    }

    @Test void publishedIdentityOwnedBySomeoneElseCannotBeClaimedByImporting() throws Exception {
        var f = new Fixture(); var published = f.publishDependency(true); f.shared(List.of());
        var copy = f.service.cloneArena(OWNER, SOURCE, published.metadata().id());
        var workspace = new ArenaRulesetWorkspace(copy); workspace.publicRead(true); workspace.version("2.0.0");
        var ready = f.arenas.saveDraft(OWNER, workspace.current(), copy.metadata().hash());
        assertThrows(SecurityException.class, () -> f.arenas.submitForReview(OWNER, ready.metadata().id(), ready.metadata().hash()));
        assertEquals(published, f.arenas.latestPublished(published.metadata().id()).orElseThrow());
    }

    @Test void sourceRequiresReadAndClonePermissionUnlessTheCallerIsItsAuthor() throws Exception {
        var permissions = List.of(new DesignPermissions(false, true, Set.of()), new DesignPermissions(true, false, Set.of()),
                new DesignPermissions(false, false, Set.of(OWNER)), new DesignPermissions(false, true, Set.of(OWNER)));
        for (int i = 0; i < permissions.size(); i++) {
            var f = new Fixture(root.resolve("case-" + i));
            f.stage(OTHER, permissions.get(i), List.of());
            if (i < 3) {
                assertThrows(SecurityException.class, () -> f.service.cloneArena(OWNER, SOURCE, TARGET));
                assertTrue(f.arenas.listDrafts(OWNER).isEmpty());
            } else assertEquals(OWNER, f.service.cloneArena(OWNER, SOURCE, TARGET).metadata().author());
        }
        var f = new Fixture(root.resolve("author")); f.stage(OWNER, new DesignPermissions(false, false, Set.of()), List.of());
        assertEquals(OWNER, f.service.cloneArena(OWNER, SOURCE, TARGET).metadata().author());
    }

    @Test void anotherPlayersPrivateImportsCannotBeUsed() throws Exception {
        var f = new Fixture(); f.shared(List.of());
        assertThrows(IOException.class, () -> f.service.cloneArena(OTHER, SOURCE, TARGET));
        assertTrue(f.arenas.listDrafts(OTHER).isEmpty());
    }

    @Test void revokedOrTamperedSourceCannotCreateADraft() throws Exception {
        var f = new Fixture(); f.shared(List.of());
        var before = savedData(root.resolve("imports"));
        new PublisherKeyStore(root.resolve("trusted-publishers")).revoke(KEY, "retired");
        assertThrows(IOException.class, () -> f.service.cloneArena(OWNER, SOURCE, TARGET));
        assertTrue(f.arenas.listDrafts(OWNER).isEmpty());
        assertEquals(before, savedData(root.resolve("imports")));
        var otherRoot = root.resolve("tampered"); var other = new Fixture(otherRoot); other.shared(List.of());
        try (var files = Files.list(otherRoot.resolve("imports").resolve(OWNER.toString()))) {
            var path = files.findFirst().orElseThrow(); Files.writeString(path, Files.readString(path).replaceFirst(KEY, "publisher.substitution"));
        }
        assertThrows(IOException.class, () -> other.service.cloneArena(OWNER, SOURCE, TARGET));
        assertTrue(other.arenas.listDrafts(OWNER).isEmpty());
    }

    @Test void wrongDocumentKindAndIdenticalTargetAreRejected() throws Exception {
        var f = new Fixture();
        DesignCommandFixtures.stage(root, f.keys, "blueprint", "wrong-kind"); f.imports.install(OWNER, "blueprint");
        assertThrows(IOException.class, () -> f.service.cloneArena(OWNER, new DesignId("player:blueprint"), TARGET));
        var service = new SignedArenaImportService((owner, id) -> { fail("No source read expected"); return null; }, copy -> { fail("No save expected"); return null; });
        assertThrows(IllegalArgumentException.class, () -> service.cloneArena(OWNER, SOURCE, SOURCE));
        assertTrue(f.arenas.listDrafts(OWNER).isEmpty());
    }

    @Test void existingDraftAndUnsavedChangesRetainTheirOriginalSaveBase() throws Exception {
        var f = new Fixture(); f.shared(List.of());
        var existing = f.arenas.create(OWNER, TARGET); var edit = new ArenaRulesetWorkspace(existing); edit.unitBudget(13);
        var before = savedData(root.resolve("arenas"));
        assertThrows(IOException.class, () -> f.service.cloneArena(OWNER, SOURCE, TARGET));
        assertEquals(before, savedData(root.resolve("arenas")));
        assertEquals(13, f.arenas.saveDraft(OWNER, edit.current(), existing.metadata().hash()).unitBudget());
    }

    @Test void destinationDraftQuotaAndAuthorQuotaCannotBeBypassed() throws Exception {
        var f = new Fixture(); f.shared(List.of());
        for (int i = 0; i < ArenaRulesetStore.MAX_DRAFTS_PER_AUTHOR; i++) f.arenas.create(OWNER, new DesignId("player:existing-" + i));
        assertThrows(IOException.class, () -> f.service.cloneArena(OWNER, SOURCE, TARGET));
        assertEquals(ArenaRulesetStore.MAX_DRAFTS_PER_AUTHOR, f.arenas.listDrafts(OWNER).size());
        var other = new Fixture(root.resolve("authors")); other.shared(List.of());
        for (int i = 0; i < ArenaRulesetStore.MAX_DRAFT_AUTHORS; i++) other.arenas.create(new UUID(0, 80000 + i), new DesignId("player:author-" + i));
        assertThrows(IOException.class, () -> other.service.cloneArena(OWNER, SOURCE, TARGET));
        assertTrue(other.arenas.listDrafts(OWNER).isEmpty());
    }

    @Test void failureBeforeWriteCanRetryAndLostReplyAfterWriteCannotOverwrite() throws Exception {
        var f = new Fixture(); f.shared(List.of());
        var failing = new SignedArenaImportService(f.imports::loadVerified, copy -> { throw new IOException("before write"); });
        assertThrows(IOException.class, () -> failing.cloneArena(OWNER, SOURCE, TARGET));
        assertTrue(f.arenas.listDrafts(OWNER).isEmpty());
        var lostReply = new SignedArenaImportService(f.imports::loadVerified, copy -> {
            f.arenas.saveDraft(OWNER, copy, ""); throw new IOException("after write");
        });
        assertThrows(IOException.class, () -> lostReply.cloneArena(OWNER, SOURCE, TARGET));
        var before = savedData(root.resolve("arenas"));
        assertThrows(IOException.class, () -> f.service.cloneArena(OWNER, SOURCE, TARGET));
        assertEquals(before, savedData(root.resolve("arenas")));
        assertEquals(1, f.arenas.listDrafts(OWNER).size());
    }

    @Test void sourceSnapshotMayCommitAfterRevocationWithoutNestedDirectoryLocks() throws Exception {
        var f = new Fixture(); f.shared(List.of());
        var service = new SignedArenaImportService((owner, id) -> {
            var verified = f.imports.loadVerified(owner, id);
            new PublisherKeyStore(root.resolve("trusted-publishers")).revoke(KEY, "snapshot limit"); return verified;
        }, copy -> f.arenas.saveDraft(OWNER, copy, ""));
        var saved = service.cloneArena(OWNER, SOURCE, TARGET);
        assertEquals(saved, f.arenas.loadDraft(OWNER, TARGET).orElseThrow());
        assertThrows(IOException.class, () -> f.service.cloneArena(OWNER, SOURCE, new DesignId("player:next")));
        assertTrue(f.arenas.latestPublished(TARGET).isEmpty());
    }

    @Test void concurrentImportersCannotReplaceTheSameTargetDraft() throws Exception {
        var f = new Fixture(); f.shared(List.of());
        var other = new SignedArenaImportService(new SignedDesignPackageStore(root), new ArenaRulesetStore(root.resolve("arenas")));
        var ready = new CountDownLatch(2); var start = new CountDownLatch(1); var pool = Executors.newFixedThreadPool(2);
        try {
            var tasks = List.of(f.service, other).stream().map(service -> pool.submit(() -> {
                ready.countDown(); assertTrue(start.await(5, TimeUnit.SECONDS));
                try { service.cloneArena(OWNER, SOURCE, TARGET); return true; }
                catch (IOException conflict) { assertEquals("Arena draft exists; open it before saving", conflict.getMessage()); return false; }
            })).toList();
            assertTrue(ready.await(5, TimeUnit.SECONDS)); start.countDown();
            int success = 0; for (var task : tasks) if (task.get(5, TimeUnit.SECONDS)) success++;
            assertEquals(1, success); assertEquals(1, f.arenas.listDrafts(OWNER).size());
        } finally { start.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS)); }
    }

    private static DesignDependency pin(DesignDocument d) { return new DesignDependency(d.metadata().id(), d.metadata().version(), d.metadata().hash()); }
    private final class Fixture {
        final Path directory; final KeyPair keys; final SignedDesignPackageStore imports;
        final ArenaRulesetStore arenas; final SignedArenaImportService service;
        Fixture() throws Exception { this(root); }
        Fixture(Path directory) throws Exception {
            this.directory = directory; keys = trusted(directory, KEY); imports = new SignedDesignPackageStore(directory);
            arenas = new ArenaRulesetStore(directory.resolve("arenas")); service = new SignedArenaImportService(imports, arenas);
        }
        ArenaRuleset shared(List<DesignDependency> dependencies) throws Exception { return stage(OTHER, new DesignPermissions(true, true, Set.of()), dependencies); }
        ArenaRuleset stage(UUID author, DesignPermissions permissions, List<DesignDependency> dependencies) throws Exception {
            var metadata = new DesignMetadata(SOURCE, 1, "2.3.4", author, "publisher-arena", dependencies, "", permissions);
            var document = (ArenaRuleset) stageDocument(directory, keys, "arena", new ArenaRuleset(metadata, 24, 18, 900, 8));
            imports.install(OWNER, "arena"); return document;
        }
        ArenaRuleset makePublic(ArenaRuleset saved) throws IOException {
            var edit = new ArenaRulesetWorkspace(saved); edit.publicRead(true);
            return arenas.saveDraft(OWNER, edit.current(), saved.metadata().hash());
        }
        ArenaRuleset publishDependency(boolean reusable) throws IOException {
            var draft = arenas.create(OTHER, new DesignId("player:published-dependency"));
            var edit = new ArenaRulesetWorkspace(draft); edit.publicRead(true); edit.allowClone(reusable);
            var saved = arenas.saveDraft(OTHER, edit.current(), draft.metadata().hash());
            arenas.submitForReview(OTHER, saved.metadata().id(), saved.metadata().hash());
            arenas.approveReview(OWNER, saved.metadata().id(), saved.metadata().version()); return saved;
        }
    }
}
