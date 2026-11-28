package dev.stargenesis.paper.design;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.io.IOException;
import java.util.List;
import java.util.ArrayList;
import static dev.stargenesis.paper.design.DesignCommandFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class DesignImportControllerTest {
    @TempDir Path root;
    private final Sender sender = new Sender();

    @Test void signedProgramCommandCreatesAPrivateCompiledCopyAndOffersExplicitOpen() throws Exception {
        var keys = trusted(root, KEY); stageProgram(root, keys, "program");
        new SignedDesignPackageStore(root).install(OWNER, "program");
        var controller = new DesignImportController(root);
        controller.handle(sender.player, new String[]{"CLONE-PROGRAM", "player:program", "player:copy"});
        var store = new dev.stargenesis.paper.program.ProgramStore(root.resolve("programs"), new dev.stargenesis.design.TypedProgramCodec());
        var saved = store.load(OWNER, new dev.stargenesis.api.design.DesignId("player:copy")).orElseThrow();
        assertEquals(OWNER, saved.author()); assertNotNull(saved.origin()); assertTrue(store.list(OTHER).isEmpty());
        assertTrue(sender.messages.getFirst().contains("已保存私有程序 player:copy"));
        assertEquals("编辑：/genesis program open player:copy", sender.messages.getLast());
        assertEquals(List.of("clone-program"), controller.complete(sender.player, new String[]{"clone-p"}));
    }

    @Test void programCloneRequiresImportAndProgramPermissionsBeforeReadingStorage() {
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        var service = new SignedProgramImportService((owner, id) -> { reads.incrementAndGet(); throw new IOException("No read"); },
                (owner, id, program, origin) -> { fail("No save"); return null; });
        var controller = new DesignImportController(new ImportAccess(null), null, null, null, service);
        sender.programs = false;
        controller.handle(sender.player, new String[]{"clone-program", "player:program", "player:copy"});
        assertTrue(sender.messages.getLast().contains("stargenesis.program"));
        assertTrue(controller.complete(sender.player, new String[]{"clone"}).isEmpty());
        sender.programs = true; sender.imports = false;
        controller.handle(sender.player, new String[]{"clone-program", "player:program", "player:copy"});
        assertTrue(sender.messages.getLast().contains("stargenesis.import"));
        assertTrue(controller.complete(sender.player, new String[]{"clone"}).isEmpty()); assertEquals(0, reads.get());
    }

    @Test void malformedProgramCommandCannotReadStorageOrRevealPrivateIds() {
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        var service = new SignedProgramImportService((owner, id) -> { reads.incrementAndGet(); throw new IOException("No read"); },
                (owner, id, program, origin) -> { fail("No save"); return null; });
        var controller = new DesignImportController(new ImportAccess(null), null, null, null, service);
        for (var args : List.of(new String[]{"clone-program"}, new String[]{"clone-program", "player:a"},
                new String[]{"clone-program", "../source", "player:copy"}, new String[]{"clone-program", "player:a", "../copy"},
                new String[]{"clone-program", "player:a", "player:a"}, new String[]{"clone-program", "player:a", "player:b", OTHER.toString()}))
            controller.handle(sender.player, args);
        assertEquals(0, reads.get()); assertTrue(controller.complete(sender.console, new String[]{"clone"}).isEmpty());
        assertTrue(controller.complete(sender.player, new String[]{"clone-program", ""}).isEmpty());
    }

    @Test void programCloneFailureDoesNotExposeStoragePaths() {
        var service = new SignedProgramImportService((owner, id) -> { throw new IOException("C:/private/program-source"); },
                (owner, id, program, origin) -> { fail("No save"); return null; });
        new DesignImportController(new ImportAccess(null), null, null, null, service).handle(sender.player,
                new String[]{"clone-program", "player:a", "player:b"});
        assertEquals(1, sender.messages.size()); assertFalse(sender.messages.getFirst().contains("program-source")); safeLines(sender.messages);
    }

    @Test void lostProgramResponseLeavesOneSavedCopyAndRetryCannotOverwrite() throws Exception {
        var keys = trusted(root, KEY); stageProgram(root, keys, "program"); new SignedDesignPackageStore(root).install(OWNER, "program");
        var controller = new DesignImportController(root); sender.failSend = true;
        controller.handle(sender.player, new String[]{"clone-program", "player:program", "player:copy"}); assertEquals(1, sender.sendCalls);
        var store = new dev.stargenesis.paper.program.ProgramStore(root.resolve("programs"), new dev.stargenesis.design.TypedProgramCodec());
        assertEquals(1, store.list(OWNER).size()); var before = savedData(root);
        sender.failSend = false; controller.handle(sender.player, new String[]{"clone-program", "player:program", "player:copy"});
        assertEquals(before, savedData(root)); assertFalse(sender.messages.getLast().contains("已保存"));
    }

    @Test void signedArenaCloneCommandCreatesOnlyAPrivateDraft() throws Exception {
        var keys = trusted(root, KEY); stageArena(root, keys, "arena");
        new SignedDesignPackageStore(root).install(OWNER, "arena");
        var controller = new DesignImportController(root);
        controller.handle(sender.player, new String[]{"CLONE-ARENA", "player:arena", "player:copy"});
        var store = new dev.stargenesis.paper.arena.ArenaRulesetStore(root.resolve("arenas"));
        var saved = store.loadDraft(OWNER, new dev.stargenesis.api.design.DesignId("player:copy")).orElseThrow();
        assertFalse(saved.metadata().permissions().publicRead());
        assertTrue(store.pendingReviews().isEmpty());
        assertTrue(store.latestPublished(saved.metadata().id()).isEmpty());
        assertTrue(sender.messages.getFirst().contains("已保存私有竞技规则草稿 player:copy"));
        assertEquals("编辑：/genesis arena open player:copy", sender.messages.getLast());
        assertEquals(List.of("clone-blueprint", "clone-arena", "clone-program"), controller.complete(sender.player, new String[]{"clone"}));
    }

    @Test void arenaCloneCompletionAndDispatchRequireArenaAndImportPermissions() throws Exception {
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        var service = new SignedArenaImportService((owner, id) -> { reads.incrementAndGet(); throw new IOException("Must not read"); }, copy -> { fail("No save"); return null; });
        var controller = new DesignImportController(new ImportAccess(null), null, null, service);
        sender.arenas = false;
        controller.handle(sender.player, new String[]{"clone-arena", "player:arena", "player:copy"});
        assertTrue(sender.messages.getLast().contains("stargenesis.arena"));
        assertTrue(controller.complete(sender.player, new String[]{"clone"}).isEmpty());
        sender.arenas = true; sender.imports = false;
        controller.handle(sender.player, new String[]{"clone-arena", "player:arena", "player:copy"});
        assertTrue(sender.messages.getLast().contains("stargenesis.import"));
        assertTrue(controller.complete(sender.player, new String[]{"clone"}).isEmpty());
        assertEquals(0, reads.get());
    }

    @Test void malformedArenaCloneArgumentsDoNotReadStorageOrExposePrivateIdentifiers() {
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        var service = new SignedArenaImportService((owner, id) -> { reads.incrementAndGet(); throw new IOException("No read"); }, copy -> { fail("No save"); return null; });
        var controller = new DesignImportController(new ImportAccess(null), null, null, service);
        for (var args : List.of(new String[]{"clone-arena"}, new String[]{"clone-arena", "player:a"},
                new String[]{"clone-arena", "../source", "player:copy"}, new String[]{"clone-arena", "player:a", "../copy"},
                new String[]{"clone-arena", "player:a", "player:a"}, new String[]{"clone-arena", "player:a", "player:b", OTHER.toString()}))
            controller.handle(sender.player, args);
        assertEquals(0, reads.get());
        assertTrue(controller.complete(sender.console, new String[]{"clone"}).isEmpty());
        assertTrue(controller.complete(sender.player, new String[]{"clone-arena", ""}).isEmpty());
    }

    @Test void arenaCloneErrorHidesStorageDetails() {
        var service = new SignedArenaImportService((owner, id) -> { throw new IOException("C:/private/signed-payload"); }, copy -> { fail("No save"); return null; });
        new DesignImportController(new ImportAccess(null), null, null, service).handle(sender.player,
                new String[]{"clone-arena", "player:a", "player:b"});
        assertEquals(1, sender.messages.size()); assertFalse(sender.messages.getFirst().contains("payload")); safeLines(sender.messages);
    }

    @Test void failedArenaCloneResponseLeavesOneSavedDraftAndRetryCannotOverwrite() throws Exception {
        var keys = trusted(root, KEY); stageArena(root, keys, "arena"); new SignedDesignPackageStore(root).install(OWNER, "arena");
        var controller = new DesignImportController(root); sender.failSend = true;
        controller.handle(sender.player, new String[]{"clone-arena", "player:arena", "player:copy"});
        assertEquals(1, sender.sendCalls);
        var store = new dev.stargenesis.paper.arena.ArenaRulesetStore(root.resolve("arenas"));
        assertEquals(1, store.listDrafts(OWNER).size()); var before = savedData(root);
        sender.failSend = false; controller.handle(sender.player, new String[]{"clone-arena", "player:arena", "player:copy"});
        assertEquals(before, savedData(root)); assertFalse(sender.messages.getLast().contains("已保存"));
    }

    @Test void signedCloneCommandCreatesAnEditorDocumentWithoutOpeningOrReplacingAWorkspace() throws Exception {
        imports(root, 1);
        var controller = new DesignImportController(root);
        controller.handle(sender.player, new String[]{"clone-blueprint", "player:design-00", "player:copy"});
        var blueprints = new dev.stargenesis.paper.blueprint.BlueprintStore(root.resolve("blueprints"), new dev.stargenesis.design.DesignCodec());
        var saved = blueprints.load(OWNER, new dev.stargenesis.api.design.DesignId("player:copy")).orElseThrow();
        assertEquals(OWNER, saved.metadata().author());
        assertTrue(sender.messages.getFirst().contains("已保存私有蓝图 player:copy"));
        assertEquals("编辑：/genesis blueprint open player:copy", sender.messages.getLast());
        assertTrue(controller.complete(sender.player, new String[]{"clone"}).contains("clone-blueprint"));
    }

    @Test void signedCloneRequiresBothImportAndBlueprintPermissionsBeforeReadingTheSource() throws Exception {
        var access = new ImportAccess(null);
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        var service = new SignedBlueprintImportService((owner, id) -> { reads.incrementAndGet(); throw new IOException("Must not read"); },
                copy -> { fail("Must not save"); return null; });
        var controller = new DesignImportController(access, null, service);
        sender.blueprints = false;
        controller.handle(sender.player, new String[]{"clone-blueprint", "player:source", "player:copy"});
        assertTrue(sender.messages.getLast().contains("stargenesis.blueprint"));
        assertTrue(controller.complete(sender.player, new String[]{"clone"}).isEmpty());
        sender.blueprints = true; sender.imports = false;
        controller.handle(sender.player, new String[]{"clone-blueprint", "player:source", "player:copy"});
        assertTrue(sender.messages.getLast().contains("stargenesis.import"));
        assertTrue(controller.complete(sender.player, new String[]{"clone"}).isEmpty());
        assertEquals(0, reads.get());
        assertEquals(0, access.calls());
    }

    @Test void malformedCloneArgumentsNeverReachImportStorage() {
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        var service = new SignedBlueprintImportService((owner, id) -> { reads.incrementAndGet(); throw new IOException("Must not read"); },
                copy -> { fail("Must not save"); return null; });
        var controller = new DesignImportController(new ImportAccess(null), null, service);
        for (var args : List.of(new String[]{"clone-blueprint"}, new String[]{"clone-blueprint", "player:source"},
                new String[]{"clone-blueprint", "../source", "player:copy"},
                new String[]{"clone-blueprint", "player:source", "../copy"},
                new String[]{"clone-blueprint", "player:source", "player:source"},
                new String[]{"clone-blueprint", "player:source", "player:copy", OTHER.toString()}))
            controller.handle(sender.player, args);
        assertEquals(0, reads.get());
        assertTrue(controller.complete(sender.console, new String[]{"clone"}).isEmpty());
        assertTrue(controller.complete(sender.player, new String[]{"clone-blueprint", ""}).isEmpty());
    }

    @Test void cloneFailureDoesNotLeakPathsOrSignedPayloads() {
        var service = new SignedBlueprintImportService((owner, id) -> { throw new IOException("C:/private/secret signed payload"); },
                copy -> { fail("Must not save"); return null; });
        new DesignImportController(new ImportAccess(null), null, service).handle(sender.player,
                new String[]{"clone-blueprint", "player:source", "player:copy"});
        assertEquals(1, sender.messages.size());
        assertFalse(sender.messages.getFirst().contains("secret"));
        assertFalse(sender.messages.getFirst().contains("payload"));
        safeLines(sender.messages);
    }

    @Test void failedCloneReplyDoesNotRepeatOrOverwriteTheSavedDocument() throws Exception {
        imports(root, 1);
        var controller = new DesignImportController(root);
        sender.failSend = true;
        controller.handle(sender.player, new String[]{"clone-blueprint", "player:design-00", "player:copy"});
        assertEquals(1, sender.sendCalls);
        var blueprints = new dev.stargenesis.paper.blueprint.BlueprintStore(root.resolve("blueprints"), new dev.stargenesis.design.DesignCodec());
        assertEquals(1, blueprints.list(OWNER).size());
        var before = savedData(root);
        sender.failSend = false;
        controller.handle(sender.player, new String[]{"clone-blueprint", "player:design-00", "player:copy"});
        assertEquals(before, savedData(root));
        assertFalse(sender.messages.getLast().contains("已保存"));
    }

    @Test void defaultListIsBoundedToEightEntries() throws Exception {
        var controller = new DesignImportController(imports(root, 19));
        controller.handle(sender.player, new String[]{"list"});
        assertEquals(8, sender.messages.stream().filter(line -> line.startsWith("player:design-")).count());
        assertTrue(sender.messages.size() <= 10);
    }

    @Test void revocationDuringReadSuppressesTheWholeResponse() throws Exception {
        var access = new ImportAccess(imports(root, 1));
        access.afterRead = () -> sender.imports = false;
        new DesignImportController(access).handle(sender.player, new String[]{"inspect", "player:design-00"});
        assertTrue(sender.messages.isEmpty());
        assertEquals(1, access.loads);
    }

    @Test void revocationAfterFirstLineStopsAllRemainingOutput() throws Exception {
        var controller = new DesignImportController(imports(root, 1));
        sender.afterMessage = () -> sender.imports = false;
        controller.handle(sender.player, new String[]{"inspect", "player:design-00"});
        assertEquals(1, sender.messages.size());
    }

    @Test void allPrivatePagesAreOrderedAndPreserveSavedPackages() throws Exception {
        var store = imports(root, 19);
        var before = savedData(root);
        var access = new ImportAccess(store);
        var controller = new DesignImportController(access);
        var seen = new ArrayList<String>();
        for (int page = 1; page <= 3; page++) {
            sender.messages.clear();
            controller.handle(sender.player, new String[]{"LIST", Integer.toString(page)});
            assertTrue(sender.messages.getFirst().contains("19/64 · page=" + page + "/3"));
            var rows = sender.messages.stream().filter(line -> line.startsWith("player:design-")).toList();
            assertEquals(page == 3 ? 3 : 8, rows.size());
            seen.addAll(rows.stream().map(line -> line.split(" ")[0]).toList());
            assertEquals(page < 3, sender.messages.getLast().contains("下一页"));
            assertTrue(sender.messages.size() <= 10);
        }
        assertEquals(java.util.stream.IntStream.range(0, 19).mapToObj(i -> String.format("player:design-%02d", i)).toList(), seen);
        assertEquals(3, access.lists);
        assertEquals(before, savedData(root));
    }

    @Test void fullPrivateLibraryCanBeReadThroughTheEighthPage() throws Exception {
        var controller = new DesignImportController(imports(root, 64));
        controller.handle(sender.player, new String[]{"list", "8"});
        assertTrue(sender.messages.getFirst().contains("64/64 · page=8/8"));
        assertEquals(9, sender.messages.size());
        assertTrue(sender.messages.get(1).startsWith("player:design-56 "));
        assertTrue(sender.messages.getLast().startsWith("player:design-63 "));
    }

    @Test void invalidPagesAndExtraArgumentsDoNotReadStorage() {
        var access = new ImportAccess(null);
        var controller = new DesignImportController(access);
        for (String page : List.of("0", "-1", "01", "+1", "1.0", "9", "999999999999", " 1", "", "1\n"))
            assertTrue(controller.handle(sender.player, new String[]{"list", page}));
        controller.handle(sender.player, new String[]{"list", "1", "extra"});
        assertEquals(0, access.calls());
    }

    @Test void anotherOwnerCannotListOrInspectPrivateImports() throws Exception {
        var store = imports(root, 1);
        var before = savedData(root);
        var controller = new DesignImportController(store);
        sender.owner = OTHER;
        controller.handle(sender.player, new String[]{"list"});
        assertTrue(sender.messages.getLast().contains("page=1/1"));
        controller.handle(sender.player, new String[]{"list", "2"});
        assertTrue(sender.messages.getLast().contains("页码超出范围"));
        controller.handle(sender.player, new String[]{"inspect", "player:design-00"});
        assertTrue(sender.messages.stream().noneMatch(line -> line.contains("author=") || line.contains("publisher.command-test")));
        assertEquals(before, savedData(root));
    }

    @Test void missingPermissionBlocksEveryReadAndMutation() {
        var access = new ImportAccess(null);
        var controller = new DesignImportController(access);
        sender.imports = false;
        for (var args : List.of(new String[]{}, new String[]{"list", "1"},
                new String[]{"inspect", "player:design"}, new String[]{"install", "package"}))
            assertTrue(controller.handle(sender.player, args));
        assertEquals(0, access.calls());
        assertEquals(4, sender.messages.size());
        assertTrue(sender.messages.stream().allMatch(line -> line.contains("permission denied")));
    }

    @Test void completionSeparatesPlayerImportAndOperatorTrustPermissionsWithoutStorageReads() {
        var access = new ImportAccess(null);
        var controller = new DesignImportController(access);
        sender.publishers = false;
        assertEquals(List.of("list", "install", "inspect"), controller.complete(sender.player, new String[]{""}));
        assertEquals(List.of("install", "inspect"), controller.complete(sender.player, new String[]{"IN"}));
        assertEquals(8, controller.complete(sender.player, new String[]{"list", ""}).size());
        assertTrue(controller.complete(sender.console, new String[]{""}).isEmpty());
        sender.publishers = true;
        sender.imports = false;
        assertEquals(List.of("publishers"), controller.complete(sender.player, new String[]{""}));
        assertEquals(List.of("publishers"), controller.complete(sender.console, new String[]{""}));
        assertTrue(controller.complete(sender.player, new String[]{"list", ""}).isEmpty());
        assertTrue(controller.complete(sender.player, new String[]{"install", ""}).isEmpty());
        assertTrue(controller.complete(sender.player, new String[]{"inspect", ""}).isEmpty());
        sender.failPermission = true;
        assertTrue(controller.complete(sender.player, new String[]{""}).isEmpty());
        assertEquals(0, access.calls());
    }

    @Test void permissionLossAfterFirstRowSuppressesLaterRowsAndNavigation() throws Exception {
        sender.afterMessage = () -> { if (sender.messages.size() == 2) sender.imports = false; };
        new DesignImportController(imports(root, 19)).handle(sender.player, new String[]{"list"});
        assertEquals(2, sender.messages.size());
        assertTrue(sender.messages.getLast().startsWith("player:design-00 "));
    }

    @Test void permissionLossDuringListReadSuppressesThePage() throws Exception {
        var access = new ImportAccess(imports(root, 2));
        access.afterRead = () -> sender.imports = false;
        new DesignImportController(access).handle(sender.player, new String[]{"list"});
        assertTrue(sender.messages.isEmpty());
    }

    @Test void committedImportSurvivesPermissionLossWhileItsReceiptIsSuppressed() throws Exception {
        var keys = trusted(root, KEY);
        var expected = stage(root, keys, "new-design", "command-test");
        var store = new SignedDesignPackageStore(root, (path, bytes) -> {
            SignedDesignPackageStore.writeAtomic(path, bytes);
            sender.imports = false;
        });
        assertTrue(new DesignImportController(store).handle(sender.player, new String[]{"install", "new-design"}));
        assertTrue(sender.messages.isEmpty());
        assertEquals(expected, new SignedDesignPackageStore(root).load(OWNER, expected.metadata().id()));
    }

    @Test void failedDeliveryAfterInstallDoesNotRepeatTheMutation() throws Exception {
        var keys = trusted(root, KEY);
        stage(root, keys, "new-design", "command-test");
        var store = new SignedDesignPackageStore(root);
        var access = new ImportAccess(store);
        var controller = new DesignImportController(access);
        sender.failSend = true;
        assertTrue(controller.handle(sender.player, new String[]{"install", "new-design"}));
        assertEquals(1, access.installs);
        assertEquals(1, sender.sendCalls);
        assertEquals(1, store.list(OWNER).size());
        var before = savedData(root);
        sender.failSend = false;
        controller.handle(sender.player, new String[]{"install", "new-design"});
        assertTrue(sender.messages.getLast().contains("已导入到个人库 player:new-design"));
        assertEquals(before, savedData(root));
    }

    @Test void revokedPublisherInvalidatesCommandReadsWithoutChangingOriginalPackage() throws Exception {
        var store = imports(root, 1);
        new PublisherKeyStore(root.resolve("trusted-publishers")).revoke(KEY, "retired");
        var before = savedData(root);
        var controller = new DesignImportController(store);
        controller.handle(sender.player, new String[]{"list"});
        controller.handle(sender.player, new String[]{"inspect", "player:design-00"});
        assertEquals(2, sender.messages.size());
        assertTrue(sender.messages.stream().noneMatch(line -> line.contains("hash=") || line.contains("author=")));
        assertEquals(before, savedData(root));
    }

    @Test void readErrorsAreGenericAndSuppressedIfPermissionWasWithdrawn() {
        var access = new ImportAccess(null);
        access.failure = new IOException("C:/private/inbox §c\nparser data");
        new DesignImportController(access).handle(sender.player, new String[]{"list"});
        assertEquals(1, sender.messages.size());
        assertFalse(sender.messages.getFirst().contains("private"));
        safeLines(sender.messages);
        sender.messages.clear();
        var revoked = new ImportAccess(null) {
            @Override public List<SignedDesignPackageStore.Imported> list(java.util.UUID owner) throws IOException {
                sender.imports = false; throw new IOException("private storage error");
            }
        };
        new DesignImportController(revoked).handle(sender.player, new String[]{"list"});
        assertTrue(sender.messages.isEmpty());
    }

    @Test void signedSourceTextCannotInjectChatFormattingOrExceedTheLineBudget() throws Exception {
        var keys = trusted(root, KEY);
        stage(root, keys, "noisy", "§\u202e\u2028\n" + "界".repeat(508));
        var store = new SignedDesignPackageStore(root);
        store.install(OWNER, "noisy");
        var before = savedData(root);
        new DesignImportController(store).handle(sender.player, new String[]{"inspect", "player:noisy"});
        safeLines(sender.messages);
        assertEquals(2, sender.messages.size());
        assertTrue(sender.messages.getLast().endsWith("…"));
        assertEquals(before, savedData(root));
    }

    @Test void permissionFailureOrResponseFailureStopsWithoutASecondSend() throws Exception {
        var controller = new DesignImportController(imports(root, 1));
        sender.afterMessage = () -> sender.failPermission = true;
        assertTrue(controller.handle(sender.player, new String[]{"inspect", "player:design-00"}));
        assertEquals(1, sender.sendCalls);
        sender.failSend = true;
        assertTrue(controller.handle(sender.player, new String[]{"list"}));
        assertEquals(2, sender.sendCalls);
    }
}
