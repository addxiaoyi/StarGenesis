package dev.stargenesis.paper.arena;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.ArenaRulesetWorkspace;
import dev.stargenesis.paper.runtime.PersistentWorker;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class ArenaDraftCommandTest {
    private static final UUID AUTHOR = new UUID(0, 701), EDITOR = new UUID(0, 702), REVIEWER = new UUID(0, 703);
    private static final String ID = "player:command-arena", VERSION = "1.0.0";
    @TempDir Path directory;

    @Test void disabledPluginDoesNotCreateDraft() throws Exception {
        try (var f = new Fixture(directory)) {
            f.enabled = false; f.command(f.author, "create", ID);
            assertTrue(f.store.listDrafts(AUTHOR).isEmpty()); assertTrue(f.author.messages.isEmpty());
        }
    }

    @Test void offlinePlayerDoesNotCreateDraft() throws Exception {
        try (var f = new Fixture(directory)) {
            f.author.online = false; f.command(f.author, "create", ID);
            assertTrue(f.store.listDrafts(AUTHOR).isEmpty());
        }
    }

    @Test void replacedPlayerObjectCannotUseOriginalConnection() throws Exception {
        try (var f = new Fixture(directory)) {
            Player previous = f.author.player; f.author.player = f.author.newPlayer();
            f.region(f.author, () -> assertTrue(f.controller.handle(previous, new String[]{"create", ID})));
            assertTrue(f.store.listDrafts(AUTHOR).isEmpty());
        }
    }

    @Test void permissionLossStopsPreviewAfterFirstLine() throws Exception {
        try (var f = new Fixture(directory)) {
            f.command(f.author, "create", ID); f.author.onSend = () -> f.author.allowed = false;
            f.command(f.author, "preview"); assertEquals(1, f.author.messages.size());
        }
    }

    @Test void reviewerRevocationStopsPendingQueueAfterHeader() throws Exception {
        try (var f = new Fixture(directory)) {
            f.pending(ID); f.pending("player:second-arena");
            f.reviewer.onSend = () -> f.reviewer.review = false;
            f.command(f.reviewer, "review", "pending"); assertEquals(1, f.reviewer.messages.size());
        }
    }

    @Test void storageFailureKeepsDraftForRetryAndDoesNotExposePath() throws Exception {
        try (var f = new Fixture(directory)) {
            f.command(f.author, "create", ID); ArenaRuleset before = f.saved();
            f.command(f.author, "set", "width", "20"); f.fail = p -> true;
            f.command(f.author, "save"); List<String> failure = List.copyOf(f.author.messages);
            assertEquals(before, f.saved());
            f.fail = p -> false; f.command(f.author, "save"); assertEquals(20, f.saved().width());
            assertTrue(failure.stream().noneMatch(s -> s.contains("private-path") || s.contains(directory.toString())), failure.toString());
            assertTrue(f.logs.stream().anyMatch(r -> r.getThrown() instanceof IOException));
        }
    }

    @Test void rejectionReasonIsPlainInReviewerAndAuthorResponses() throws Exception {
        try (var f = new Fixture(directory)) {
            f.pending(ID); String reason = "revise\n§csecret\u202E direction";
            f.command(f.reviewer, "review", "reject", ID, VERSION, reason); assertPlain(f.reviewer.messages);
            assertEquals(reason, f.record().reason());
            f.command(f.author, "review", "status", ID, VERSION); assertPlain(f.author.messages);
        }
    }

    @Test void malformedArgumentsHaveBoundedPlainErrors() throws Exception {
        try (var f = new Fixture(directory)) {
            f.command(f.author, "create", ID);
            f.command(f.author, "set", "duration", "§\n" + "x".repeat(1000));
            assertEquals(1, f.author.messages.size()); assertPlain(f.author.messages);
        }
    }

    @Test void replyFailureCannotEscapeOrUndoSuccessfulSave() throws Exception {
        try (var f = new Fixture(directory)) {
            f.command(f.author, "create", ID); f.command(f.author, "set", "width", "20");
            f.author.failSend = true;
            assertDoesNotThrow(() -> f.command(f.author, "save"));
            assertEquals(20, f.saved().width());
        }
    }

    @Test void wrongRegionRejectsBeforeReadingMutablePlayerState() throws Exception {
        try (var f = new Fixture(directory)) {
            assertDoesNotThrow(() -> f.controller.handle(f.author.player, new String[]{"create", ID}));
            assertTrue(f.store.listDrafts(AUTHOR).isEmpty());
        }
    }

    @Test void unexpectedStorageFailureIsLoggedWithoutEscaping() throws Exception {
        try (var f = new Fixture(directory)) {
            f.unexpected = true;
            assertDoesNotThrow(() -> f.command(f.author, "create", ID));
            assertTrue(f.store.listDrafts(AUTHOR).isEmpty());
            assertTrue(f.logs.stream().anyMatch(r -> r.getThrown() instanceof UnsupportedOperationException));
            assertTrue(f.author.messages.stream().noneMatch(s -> s.contains("private-path")));
        }
    }

    @Test void permissionLookupFailureDoesNotReachStorage() throws Exception {
        try (var f = new Fixture(directory)) {
            f.author.failPermission = true;
            assertDoesNotThrow(() -> f.command(f.author, "create", ID));
            assertTrue(f.store.listDrafts(AUTHOR).isEmpty());
        }
    }

    @Test void authorAndIndependentReviewerCanEditPublishAndCloneThroughCommands() throws Exception {
        try (var f = new Fixture(directory)) {
            f.command(f.author, "create", ID); ArenaRuleset initial = f.saved();
            f.command(f.author, "set", "width", "20"); f.command(f.author, "set", "height", "18");
            f.command(f.author, "set", "duration", "60"); f.command(f.author, "set", "units", "8");
            f.command(f.author, "set", "version", "1.1.0");
            f.command(f.author, "access", "public", "on"); f.command(f.author, "access", "clone", "true");
            var starter = f.store.latestPublished(new DesignId("genesis:arena_ruleset")).orElseThrow();
            f.command(f.author, "dep", "add", starter.metadata().id().value(), starter.metadata().version(), starter.metadata().hash());
            f.command(f.author, "preview"); assertTrue(f.author.messages.getLast().contains("Dependencies=1"));
            f.command(f.author, "dep", "remove", starter.metadata().id().value());
            f.command(f.author, "save"); ArenaRuleset saved = f.saved();
            assertEquals(20, saved.width()); assertEquals(18, saved.height()); assertEquals(60, saved.durationSteps());
            assertEquals(8, saved.unitBudget()); assertEquals("1.1.0", saved.metadata().version());
            assertNotEquals(initial.metadata().hash(), saved.metadata().hash());
            f.command(f.author, "list"); assertTrue(f.author.messages.getLast().contains(saved.metadata().hash().substring(0, 12)));
            f.command(f.author, "publish"); assertEquals(1, f.store.pendingReviews().size());
            assertTrue(f.store.loadPublished(new DesignId(ID), "1.1.0").isEmpty());
            f.command(f.author, "review", "status", ID, "1.1.0"); assertTrue(f.author.messages.getFirst().contains("PENDING"));
            f.author.review = true; f.command(f.author, "review", "approve", ID, "1.1.0");
            assertTrue(f.author.messages.getFirst().contains("cannot review their own"));
            f.command(f.reviewer, "review", "show", ID, "1.1.0"); assertTrue(f.reviewer.messages.getFirst().contains(AUTHOR.toString()));
            f.command(f.reviewer, "review", "approve", ID, "1.1.0");
            assertEquals(saved, f.store.loadPublished(new DesignId(ID), "1.1.0").orElseThrow());
            f.command(f.editor, "catalog"); assertTrue(f.editor.messages.stream().anyMatch(s -> s.contains(ID + " v1.1.0")));
            f.command(f.editor, "clone", ID, "player:command-copy");
            ArenaRuleset copy = f.store.loadDraft(EDITOR, new DesignId("player:command-copy")).orElseThrow();
            assertEquals(EDITOR, copy.metadata().author()); assertEquals(VERSION, copy.metadata().version());
            assertFalse(copy.metadata().permissions().publicRead()); assertFalse(copy.metadata().permissions().allowClone());
            assertTrue(copy.metadata().source().endsWith("#" + saved.metadata().hash()));
            f.command(f.editor, "close"); f.command(f.editor, "open", "player:command-copy");
            f.command(f.editor, "preview"); assertTrue(f.editor.messages.get(1).contains("Bounds=20x18"));
        }
    }

    @Test void editorCanSaveNumericRulesButCannotChangeAuthorFields() throws Exception {
        try (var f = new Fixture(directory)) {
            f.editable(); f.command(f.editor, "open", ID);
            for (String[] request : List.of(new String[]{"set", "version", "2.0.0"}, new String[]{"access", "public", "on"},
                    new String[]{"access", "editor", REVIEWER.toString()}, new String[]{"dep", "add", "player:dep", VERSION, "a".repeat(64)},
                    new String[]{"dep", "remove", "player:dep"})) {
                f.command(f.editor, request); assertTrue(f.editor.messages.getFirst().contains("Only the Arena author"));
            }
            f.command(f.editor, "set", "width", "22"); f.command(f.editor, "save"); ArenaRuleset saved = f.saved();
            assertEquals(22, saved.width()); assertEquals(AUTHOR, saved.metadata().author()); assertEquals(VERSION, saved.metadata().version());
            assertEquals(java.util.Set.of(EDITOR), saved.metadata().permissions().editors());
            assertTrue(saved.metadata().dependencies().isEmpty()); assertFalse(saved.metadata().permissions().publicRead());
        }
    }

    @Test void concurrentEditorSavePreservesConflictingAuthorWorkspaceUntilReopen() throws Exception {
        try (var f = new Fixture(directory)) {
            f.editable(); f.command(f.editor, "open", ID);
            f.command(f.editor, "set", "height", "18"); f.command(f.editor, "save"); ArenaRuleset concurrent = f.saved();
            f.command(f.author, "set", "width", "22"); f.command(f.author, "save"); assertEquals(concurrent, f.saved());
            f.command(f.author, "preview"); assertTrue(f.author.messages.get(1).contains("Bounds=22x16"));
            f.command(f.author, "undo"); f.command(f.author, "close"); f.command(f.author, "open", ID);
            f.command(f.author, "set", "width", "22"); f.command(f.author, "save");
            assertEquals(22, f.saved().width()); assertEquals(18, f.saved().height());
        }
    }

    @Test void revokedEditorCannotSaveOrReopenAndCanDiscardLocalChanges() throws Exception {
        try (var f = new Fixture(directory)) {
            f.editable(); f.command(f.editor, "open", ID); f.command(f.editor, "set", "width", "22");
            f.command(f.author, "access", "revoke", EDITOR.toString()); f.command(f.author, "save"); ArenaRuleset revoked = f.saved();
            f.command(f.editor, "save"); assertEquals(revoked, f.saved());
            f.command(f.editor, "preview"); assertTrue(f.editor.messages.get(1).contains("Bounds=22x16"));
            f.command(f.editor, "close", "discard"); f.command(f.editor, "open", ID);
            assertTrue(f.editor.messages.getFirst().startsWith("Arena 操作未完成"));
            f.command(f.editor, "preview"); assertTrue(f.editor.messages.getFirst().contains("没有打开"));
        }
    }

    @Test void dirtyCloseAndNewSessionAdmissionPreserveTheExistingWorkspace() throws Exception {
        try (var f = new Fixture(directory)) {
            f.command(f.author, "create", ID); ArenaRuleset original = f.saved();
            f.command(f.author, "set", "width", "20"); f.command(f.author, "close");
            assertTrue(f.author.messages.getFirst().contains("尚未保存"));
            f.command(f.author, "create", "player:unwanted"); assertEquals(1, f.store.listDrafts(AUTHOR).size());
            f.command(f.author, "open", ID); f.command(f.author, "preview"); assertTrue(f.author.messages.get(1).contains("Bounds=20x16"));
            f.command(f.author, "close", "discard"); f.command(f.author, "open", ID);
            assertEquals(original, f.saved()); f.command(f.author, "preview"); assertTrue(f.author.messages.get(1).contains("Bounds=16x16"));
        }
    }

    @Test void failedCreateDoesNotInstallSessionAndCanBeRetried() throws Exception {
        try (var f = new Fixture(directory)) {
            f.fail = p -> true; f.command(f.author, "create", ID); assertTrue(f.store.listDrafts(AUTHOR).isEmpty());
            f.command(f.author, "preview"); assertTrue(f.author.messages.getFirst().contains("没有打开"));
            f.fail = p -> false; f.command(f.author, "create", ID); f.command(f.author, "set", "height", "20");
            f.command(f.author, "save"); assertEquals(20, f.saved().height());
        }
    }

    @Test void failedCloneDoesNotInstallSessionAndCanBeRetried() throws Exception {
        try (var f = new Fixture(directory)) {
            f.fail = p -> true; f.command(f.author, "clone", "genesis:arena_ruleset", ID);
            assertTrue(f.store.listDrafts(AUTHOR).isEmpty());
            f.fail = p -> false; f.command(f.author, "clone", "genesis:arena_ruleset", ID);
            assertTrue(f.saved().metadata().source().startsWith("clone:"));
            f.command(f.author, "preview"); assertEquals(3, f.author.messages.size());
        }
    }

    @Test void failedSaveRetainsUndoAndOriginalHashForCorrectedRetry() throws Exception {
        try (var f = new Fixture(directory)) {
            f.command(f.author, "create", ID); ArenaRuleset original = f.saved();
            f.command(f.author, "set", "width", "20"); f.command(f.author, "set", "height", "18");
            f.fail = p -> true; f.command(f.author, "save"); assertEquals(original, f.saved());
            f.command(f.author, "undo"); f.fail = p -> false; f.command(f.author, "save");
            assertEquals(20, f.saved().width()); assertEquals(16, f.saved().height());
            f.command(f.author, "undo"); assertTrue(f.author.messages.getFirst().contains("没有可撤销"));
        }
    }

    @Test void failedSubmissionCanBeRetriedWithoutSavingAgain() throws Exception {
        try (var f = new Fixture(directory)) {
            f.publicDraft(); ArenaRuleset original = f.saved();
            f.fail = p -> p.getParent().getFileName().toString().equals("reviews"); f.command(f.author, "publish");
            assertTrue(f.store.pendingReviews().isEmpty()); assertEquals(original, f.saved());
            f.fail = p -> false; f.command(f.author, "publish"); assertEquals(original.metadata().hash(), f.record().contentHash());
        }
    }

    @Test void failedApprovalDecisionKeepsPendingAndReviewerCanRetry() throws Exception {
        try (var f = new Fixture(directory)) {
            f.pending(ID); var pending = f.record(); f.fail = p -> true;
            f.command(f.reviewer, "review", "approve", ID, VERSION); assertEquals(pending, f.record());
            assertTrue(f.store.loadPublished(new DesignId(ID), VERSION).isEmpty());
            f.fail = p -> false; f.command(f.reviewer, "review", "approve", ID, VERSION);
            assertEquals(ArenaRulesetStore.ReviewStatus.APPROVED, f.record().status());
            assertEquals(REVIEWER, f.record().reviewer()); assertEquals(f.saved(), f.store.loadPublished(new DesignId(ID), VERSION).orElseThrow());
        }
    }

    @Test void failedPublicationKeepsDecisionAndOnlyOriginalReviewerCanResume() throws Exception {
        try (var f = new Fixture(directory)) {
            f.pending(ID); f.fail = p -> p.getParent().getFileName().toString().equals("published");
            f.command(f.reviewer, "review", "approve", ID, VERSION); var approved = f.record();
            assertEquals(ArenaRulesetStore.ReviewStatus.APPROVED, approved.status());
            assertTrue(f.store.loadPublished(new DesignId(ID), VERSION).isEmpty());
            f.fail = p -> false; f.editor.review = true; f.command(f.editor, "review", "approve", ID, VERSION);
            assertTrue(f.store.loadPublished(new DesignId(ID), VERSION).isEmpty());
            f.command(f.reviewer, "review", "approve", ID, VERSION); assertEquals(approved, f.record());
            assertEquals(f.saved(), f.store.loadPublished(new DesignId(ID), VERSION).orElseThrow());
            f.command(f.reviewer, "review", "approve", ID, VERSION); assertEquals(approved, f.record());
        }
    }

    @Test void failedRejectionPreservesPendingAndRetryKeepsPublicationHidden() throws Exception {
        try (var f = new Fixture(directory)) {
            f.pending(ID); var pending = f.record(); f.fail = p -> true;
            f.command(f.reviewer, "review", "reject", ID, VERSION, "revise", "duration"); assertEquals(pending, f.record());
            f.fail = p -> false; f.command(f.reviewer, "review", "reject", ID, VERSION, "revise", "duration");
            assertEquals("revise duration", f.record().reason()); assertEquals(pending.contentHash(), f.record().contentHash());
            assertTrue(f.store.pendingReviews().isEmpty()); assertTrue(f.store.loadPublished(new DesignId(ID), VERSION).isEmpty());
        }
    }

    @Test void rejectedVersionCannotBeReplacedButAuthorCanSubmitHigherVersion() throws Exception {
        try (var f = new Fixture(directory)) {
            f.publicDraft(); f.command(f.author, "publish"); f.command(f.reviewer, "review", "reject", ID, VERSION, "revise");
            var rejected = f.record(); f.command(f.author, "set", "duration", "60"); f.command(f.author, "save");
            f.command(f.author, "publish"); assertEquals(rejected, f.record()); assertTrue(f.store.pendingReviews().isEmpty());
            f.command(f.author, "set", "version", "1.1.0"); f.command(f.author, "save"); f.command(f.author, "publish");
            assertEquals(rejected, f.record()); assertEquals("1.1.0", f.store.pendingReviews().getFirst().version());
        }
    }

    @Test void changedDraftCannotBeApprovedAgainstOldSubmissionHash() throws Exception {
        try (var f = new Fixture(directory)) {
            f.publicDraft(); f.command(f.author, "publish"); var pending = f.record();
            f.command(f.author, "set", "duration", "60"); f.command(f.author, "save");
            f.command(f.reviewer, "review", "approve", ID, VERSION);
            assertEquals(pending, f.record()); assertTrue(f.store.loadPublished(new DesignId(ID), VERSION).isEmpty());
        }
    }

    @Test void privateDirtyAndMissingDependencyDraftsStayOutOfReviewQueue() throws Exception {
        try (var f = new Fixture(directory)) {
            f.command(f.author, "create", ID); f.command(f.author, "publish"); assertTrue(f.store.pendingReviews().isEmpty());
            f.command(f.author, "access", "public", "on"); f.command(f.author, "publish"); assertTrue(f.store.pendingReviews().isEmpty());
            f.command(f.author, "dep", "add", "player:missing", VERSION, "a".repeat(64)); f.command(f.author, "save");
            f.command(f.author, "publish"); assertTrue(f.store.pendingReviews().isEmpty());
            f.command(f.author, "dep", "remove", "player:missing"); f.command(f.author, "save"); f.command(f.author, "publish");
            assertEquals(ArenaRulesetStore.ReviewStatus.PENDING, f.record().status());
        }
    }

    @Test void publishedClonePermissionIsEnforcedAtCommandEntry() throws Exception {
        try (var f = new Fixture(directory)) {
            f.pending(ID); f.command(f.reviewer, "review", "approve", ID, VERSION);
            f.command(f.editor, "clone", ID, "player:forbidden-copy"); assertTrue(f.store.listDrafts(EDITOR).isEmpty());
            f.command(f.editor, "preview"); assertTrue(f.editor.messages.getFirst().contains("没有打开"));
            f.command(f.editor, "clone", "genesis:arena_ruleset", "player:allowed-copy"); assertEquals(1, f.store.listDrafts(EDITOR).size());
        }
    }

    @Test void basePermissionIsRequiredForAllDraftAndReviewCommands() throws Exception {
        try (var f = new Fixture(directory)) {
            f.pending(ID); var pending = f.record(); f.reviewer.allowed = false;
            for (String[] request : List.of(new String[]{}, new String[]{"create", "player:blocked"}, new String[]{"list"},
                    new String[]{"catalog"}, new String[]{"open", ID}, new String[]{"review", "status", ID, VERSION},
                    new String[]{"review", "approve", ID, VERSION})) {
                f.command(f.reviewer, request); assertEquals(List.of("StarGenesis: permission denied (stargenesis.arena)"), f.reviewer.messages);
            }
            assertEquals(pending, f.record()); assertTrue(f.store.listDrafts(REVIEWER).isEmpty());
        }
    }

    @Test void reviewStatusIsVisibleToAuthorAndReviewerButNotOtherPlayers() throws Exception {
        try (var f = new Fixture(directory)) {
            f.pending(ID); f.command(f.author, "review", "status", ID, VERSION);
            assertTrue(f.author.messages.getFirst().contains("PENDING"));
            for (String verb : List.of("status", "show", "approve", "reject")) {
                f.command(f.editor, "review", verb, ID, VERSION, "reason");
                assertTrue(f.editor.messages.getFirst().contains("permission denied"));
            }
            f.command(f.editor, "review", "status", ID, VERSION);
            assertTrue(f.editor.messages.getFirst().contains("permission denied"));
            f.command(f.editor, "review", "pending"); assertTrue(f.editor.messages.getFirst().contains("permission denied"));
            assertEquals(ArenaRulesetStore.ReviewStatus.PENDING, f.record().status());
            f.command(f.reviewer, "review", "status", ID, VERSION); assertTrue(f.reviewer.messages.getFirst().contains("PENDING"));
        }
    }

    @Test void invalidArgumentsDoNotMutateSavedOrWorkingDraft() throws Exception {
        try (var f = new Fixture(directory)) {
            f.command(f.author, "create", ID); ArenaRuleset original = f.saved();
            for (String[] request : List.of(new String[]{"create"}, new String[]{"set", "width", "3"},
                    new String[]{"set", "height", "129"}, new String[]{"set", "units", "65"},
                    new String[]{"set", "duration", "0"}, new String[]{"set", "version", "invalid"},
                    new String[]{"access", "public", "maybe"}, new String[]{"access", "editor", "7-0-0-0-1"},
                    new String[]{"dep", "add", "player:missing", VERSION, "bad-hash"}, new String[]{"close", "force"},
                    new String[]{"save", "extra"}, new String[]{"publish", "extra"})) {
                f.command(f.author, request); assertTrue(f.author.messages.getFirst().startsWith("Arena 操作未完成"));
                assertEquals(original, f.saved());
            }
            f.command(f.author, "undo"); assertTrue(f.author.messages.getFirst().contains("没有可撤销"));
            f.command(f.author, "close"); assertTrue(f.author.messages.getFirst().contains("已关闭"));
        }
    }

    @Test void quitRetiresCommandsAndDiscardsUnsavedWorkspaceAcrossRestart() throws Exception {
        ArenaRuleset original;
        try (var f = new Fixture(directory)) {
            f.command(f.author, "create", ID); original = f.saved(); f.command(f.author, "set", "width", "20");
            f.region(f.author, () -> f.controller.onQuit(new PlayerQuitEvent(f.author.player, net.kyori.adventure.text.Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED)));
            f.command(f.author, "save"); assertTrue(f.author.messages.isEmpty()); assertEquals(original, f.saved());
        }
        try (var f = new Fixture(directory)) {
            f.command(f.author, "open", ID); f.command(f.author, "preview");
            assertTrue(f.author.messages.get(1).contains("Bounds=16x16")); assertEquals(original, f.saved());
        }
    }

    @Test void controllerCloseSuppressesFurtherHelpAndStorage() throws Exception {
        try (var f = new Fixture(directory)) {
            f.command(f.author, "create", ID); f.command(f.author, "set", "width", "20");
            f.controller.close(); f.command(f.author); assertTrue(f.author.messages.isEmpty());
            f.command(f.author, "save"); assertEquals(16, f.saved().width()); assertTrue(f.author.messages.isEmpty());
        }
    }

    @Test void permissionRevocationAfterWriteKeepsCommitAndSuppressesReply() throws Exception {
        try (var f = new Fixture(directory)) {
            f.command(f.author, "create", ID); f.command(f.author, "set", "width", "20");
            f.afterWrite = () -> f.author.allowed = false; f.command(f.author, "save");
            assertEquals(20, f.saved().width()); assertTrue(f.author.messages.isEmpty());
            f.afterWrite = () -> { }; f.author.allowed = true; f.command(f.author, "preview");
            assertTrue(f.author.messages.get(1).contains("Bounds=20x16"));
        }
    }

    @Test void replacedPlayerStopsCatalogAfterFirstLine() throws Exception {
        try (var f = new Fixture(directory)) {
            f.author.onSend = () -> f.author.player = f.author.newPlayer();
            f.command(f.author, "catalog"); assertEquals(1, f.author.messages.size());
        }
    }

    @Test void changedPluginServerCannotCreateOrReply() throws Exception {
        try (var f = new Fixture(directory)) {
            f.sameServer = false; f.command(f.author, "create", ID);
            assertTrue(f.store.listDrafts(AUTHOR).isEmpty()); assertTrue(f.author.messages.isEmpty());
        }
    }

    private static void assertPlain(List<String> lines) {
        assertFalse(lines.isEmpty());
        for (String line : lines) {
            assertTrue(line.codePointCount(0, line.length()) <= 512, "Response exceeds text budget");
            assertFalse(line.codePoints().anyMatch(c -> Character.isISOControl(c) || c == '§'
                    || Character.getType(c) == Character.FORMAT || Character.getType(c) == Character.SURROGATE
                    || Character.getType(c) == Character.LINE_SEPARATOR || Character.getType(c) == Character.PARAGRAPH_SEPARATOR), line);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final ThreadLocal<UUID> owner = new ThreadLocal<>();
        final ExecutorService region = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "arena-draft-command-region"); t.setDaemon(true); return t;
        });
        final List<LogRecord> logs = new CopyOnWriteArrayList<>();
        final List<Actor> actors = new ArrayList<>();
        final Actor author = new Actor(AUTHOR), editor = new Actor(EDITOR), reviewer = new Actor(REVIEWER);
        final ArenaRulesetStore store;
        final PersistentWorker worker;
        final ArenaController controller;
        boolean enabled = true, sameServer = true, unexpected;
        Predicate<Path> fail = p -> false;
        Runnable afterWrite = () -> { };

        Fixture(Path root) throws Exception {
            reviewer.review = true;
            Logger logger = Logger.getAnonymousLogger(); logger.setUseParentHandlers(false);
            logger.addHandler(new Handler() {
                public void publish(LogRecord r) { logs.add(r); }
                public void flush() { }
                public void close() { }
            });
            Server server = proxy(Server.class, (method, args) -> switch (method) {
                case "isOwnedByCurrentRegion" -> actors.stream().anyMatch(a -> a.id.equals(owner.get()) && a.player == args[0]);
                case "getOnlinePlayers" -> actors.stream().filter(a -> a.online).map(a -> a.player).toList();
                case "getPlayer" -> actors.stream().filter(a -> a.online && a.id.equals(args[0])).map(a -> a.player).findFirst().orElse(null);
                default -> throw new AssertionError(method);
            });
            Plugin plugin = proxy(Plugin.class, (method, args) -> switch (method) {
                case "getServer" -> sameServer ? server : null;
                case "isEnabled" -> enabled;
                case "getLogger" -> logger;
                default -> throw new AssertionError(method);
            });
            store = new ArenaRulesetStore(root.resolve("rulesets"), (path, bytes) -> {
                if (unexpected) throw new UnsupportedOperationException("private-path");
                if (fail.test(path)) throw new IOException("private-path: " + path);
                ArenaRulesetStore.writeAtomic(path, bytes); afterWrite.run();
            });
            Path matches = root.resolve("matches"); worker = PersistentWorker.commands("arena-draft-command-worker", matches, 128);
            controller = new ArenaController(plugin, store, worker, new ArenaMatchPersistence(matches), new ArenaInvitations());
        }

        final class Actor {
            final UUID id;
            final List<String> messages = new CopyOnWriteArrayList<>();
            final EntityScheduler scheduler = proxy(EntityScheduler.class, (method, args) -> { throw new AssertionError("Draft command must remain synchronous: " + method); });
            Player player;
            boolean allowed = true, review, online = true, failSend, failPermission;
            Runnable onSend = () -> { };
            Actor(UUID id) { this.id = id; player = newPlayer(); actors.add(this); }
            Player newPlayer() {
                return proxy(Player.class, (method, args) -> {
                    if (method.equals("getUniqueId")) return id;
                    assertEquals(id, owner.get(), "Mutable Player API must use its own region: " + method);
                    return switch (method) {
                        case "getScheduler" -> scheduler;
                        case "isOnline" -> online;
                        case "hasPermission" -> {
                            if (failPermission) throw new IllegalStateException("private permission failure");
                            yield switch ((String) args[0]) {
                                case "stargenesis.arena" -> allowed;
                                case "stargenesis.arena.review" -> review;
                                default -> throw new AssertionError(args[0]);
                            };
                        }
                        case "sendMessage" -> {
                            if (failSend) throw new IllegalStateException("private send failure");
                            messages.add((String) args[0]); onSend.run(); yield null;
                        }
                        default -> throw new AssertionError(method);
                    };
                });
            }
        }

        void command(Actor actor, String... args) {
            actor.messages.clear(); region(actor, () -> assertTrue(controller.handle(actor.player, args)));
        }
        void region(Actor actor, Runnable action) {
            try {
                region.submit(() -> { owner.set(actor.id); try { action.run(); } finally { owner.remove(); } }).get(5, TimeUnit.SECONDS);
            } catch (ExecutionException failure) {
                if (failure.getCause() instanceof Error error) throw error;
                if (failure.getCause() instanceof RuntimeException error) throw error;
                throw new AssertionError(failure.getCause());
            } catch (Exception failure) { throw new AssertionError(failure); }
        }
        ArenaRuleset saved() throws IOException { return store.loadDraft(AUTHOR, new DesignId(ID)).orElseThrow(); }
        ArenaRulesetStore.ReviewRecord record() throws IOException { return store.reviewRecord(new DesignId(ID), VERSION).orElseThrow(); }
        void editable() { command(author, "create", ID); command(author, "access", "editor", EDITOR.toString()); command(author, "save"); }
        void publicDraft() { command(author, "create", ID); command(author, "access", "public", "on"); command(author, "save"); }
        void pending(String id) throws Exception {
            ArenaRuleset draft = store.create(AUTHOR, new DesignId(id));
            var edit = new ArenaRulesetWorkspace(draft); edit.publicRead(true);
            ArenaRuleset saved = store.saveDraft(AUTHOR, edit.current(), draft.metadata().hash());
            store.submitForReview(AUTHOR, saved.metadata().id(), saved.metadata().hash());
        }
        @Override public void close() throws Exception {
            controller.close(); region.shutdownNow(); assertTrue(region.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(controller.isStopped());
        }
    }

    private interface Call { Object invoke(String method, Object[] args) throws Throwable; }
    @SuppressWarnings("unchecked") private static <T> T proxy(Class<T> type, Call call) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) return switch (method.getName()) {
                case "toString" -> type.getSimpleName() + " proxy";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> throw new AssertionError(method);
            };
            return call.invoke(method.getName(), args == null ? new Object[0] : args);
        });
    }
}
