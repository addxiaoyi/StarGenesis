package dev.stargenesis.paper;

import dev.stargenesis.design.*;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.persistence.PersistentDataContainer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BiConsumer;

import static dev.stargenesis.paper.ArenaPlayerStore.Action.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class ArenaPlayerStoreTest {
    private static final UUID OWNER = new UUID(0, 98), AUTHOR = new UUID(0, 99), OTHER = new UUID(0, 100);
    private static final String DRAFT = "arena-editor-checkpoint-v1", SAVED = "arena-ruleset-saved-v1";
    @TempDir Path directory;
    private final DesignCodec codec = new DesignCodec();
    private final Thread playerThread = Thread.currentThread();
    private final BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
    private final Map<String, byte[]> legacy = new HashMap<>();
    private final List<ArenaPlayerStore> stores = new ArrayList<>();
    private final AtomicLong nanos = new AtomicLong();
    private Inventory inventory = inventory();
    private final Player player = player();

    @AfterEach void close() { stores.forEach(store -> assertTrue(store.close())); }

    @Test void migrationCapturesLegacyOnPlayerAndOnlyPublishesAfterWorkerCommit() throws Exception {
        byte[] original = ArenaRulesetEditorSession.create(OWNER, starter()).encodeCheckpoint(codec); legacy.put(DRAFT, original.clone());
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var files = new PlayerStateFileStore(directory, (temporary, target) -> {
            assertEquals("StarGenesis-arena-player-storage", Thread.currentThread().getName());
            entered.countDown(); await(release); move(temporary, target);
        });
        var store = store(files); var result = new AtomicReference<ArenaPlayerStore.State>();
        try {
            store.load(player, false, success(result)); assertTrue(entered.await(5, TimeUnit.SECONDS));
            legacy.get(DRAFT)[0] = 0; assertTrue(callbacks.isEmpty()); release.countDown(); callback();
            assertArrayEquals(original, fields(files).get(DRAFT));
            assertThrows(UnsupportedOperationException.class, () -> result.get().draft().layout().teams().clear());
        } finally { release.countDown(); }
    }

    @Test void staleEditorRefreshesWithoutOverwritingAndSavedReadFollowsQueuedSave() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files); var initial = load(store);
        var edited = adjust(store, initial, WIDTH, 1).state();
        var stale = change(store, initial, UNDO); assertNotNull(stale.message());
        assertEquals(codec.writeEdited(edited.draft(), OWNER), codec.writeEdited(stale.state().draft(), OWNER)); assertEquals(starter().width(), initial.draft().width());
        var preview = change(store, edited, PREVIEW); assertTrue(preview.preview().valid());
        var save = new AtomicReference<ArenaPlayerStore.Change>(); var saved = new AtomicReference<ArenaRuleset>();
        store.change(player, preview.state(), ArenaPlayerStore.Edit.simple(SAVE), success(save));
        store.saved(player, success(saved)); callback(); callback();
        assertTrue(save.get().saved()); assertEquals(save.get().state().saved(), saved.get());
    }

    @Test void savedOnlyChangeInvalidatesAnOtherwiseMatchingDraft() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files); var state = saved(store);
        var newer = ArenaRulesetEditorSession.edit(OWNER, state.saved()); newer.adjustWidth(1); newer.preview();
        byte[] saved = newer.save(codec).getBytes(StandardCharsets.UTF_8), draft = fields(files).get(DRAFT);
        files.save(OWNER, "arena", Map.of(DRAFT, draft, SAVED, saved));
        var result = change(store, state, UNDO); assertNotNull(result.message());
        assertArrayEquals(draft, fields(files).get(DRAFT)); assertArrayEquals(saved, fields(files).get(SAVED));
    }

    @Test void mapAndSpawnCommandUseLatestDraftAndOldMapSelectionCannotOverwriteIt() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files); var initial = load(store);
        var cell = new ArenaRuleset.Cell(5, 5); var map = new AtomicReference<ArenaPlayerStore.Change>();
        store.change(player, initial, new ArenaPlayerStore.Edit(MAP, 0, ArenaMapTool.OBSTACLE, cell), success(map));
        var command = new AtomicReference<ArenaPlayerStore.State>();
        store.editSpawn(player, ArenaSpawnEdit.parse(new String[]{"arena", "spawn", "green", "1", "7", "7"}), success(command));
        callback(); callback();
        assertTrue(command.get().draft().layout().obstacles().contains(cell));
        assertEquals(3, command.get().draft().layout().teams().size());
        var stale = change(store, map.get().state(), UNDO); assertNotNull(stale.message());
        assertEquals(codec.writeEdited(command.get().draft(), OWNER), codec.writeEdited(stale.state().draft(), OWNER));
        assertEquals(map.get().state().draft().layout(), change(store, stale.state(), UNDO).state().draft().layout());
    }

    @Test void safeFailedSaveKeepsBothFieldsAndPreviewForRetry() throws Exception {
        var deny = new AtomicBoolean(); var files = files(deny); var store = store(files);
        var preview = change(store, load(store), PREVIEW).state(); byte[] before = fields(files).get(DRAFT);
        var failure = new AtomicReference<RuntimeException>(); deny.set(true);
        store.change(player, preview, ArenaPlayerStore.Edit.simple(SAVE), (value, problem) -> failure.set(problem)); callback();
        assertInstanceOf(PlayerStateStore.UnavailableException.class, failure.get());
        assertArrayEquals(before, fields(files).get(DRAFT)); assertNull(fields(files).get(SAVED));
        deny.set(false); var committed = change(store, preview, SAVE);
        assertTrue(committed.saved()); assertEquals(committed.state().saved(), decode(fields(files).get(SAVED)));
    }

    @Test void noOpAndUnchangedOpenDoNotWriteOrInvalidatePreview() throws Exception {
        var moves = new AtomicInteger(); var files = new PlayerStateFileStore(directory, (source, target) -> { moves.incrementAndGet(); move(source, target); });
        var store = store(files); var state = adjust(store, load(store), CONTROLLED, 1).state();
        state = change(store, state, PREVIEW).state(); int before = moves.get();
        state = adjust(store, state, CONTROLLED, 1).state(); load(store);
        assertEquals(before, moves.get()); assertTrue(change(store, state, SAVE).saved());
    }

    @Test void reviewFailureReturnsDurableSavedStateAndRetryNeedsNoPreviewOrRewrite() throws Exception {
        var moves = new AtomicInteger(); var files = new PlayerStateFileStore(directory, (source, target) -> { moves.incrementAndGet(); move(source, target); });
        var store = store(files); var preview = change(store, load(store), PREVIEW).state();
        Files.writeString(directory.resolve("arena-reviews"), "temporarily blocked");
        var failedReview = change(store, preview, PUBLISH); assertTrue(failedReview.saved());
        assertNotNull(failedReview.reviewFailure()); assertNull(failedReview.submitted());
        assertEquals(failedReview.state().saved(), decode(fields(files).get(SAVED)));
        byte[] draft = fields(files).get(DRAFT); int before = moves.get();
        Files.delete(directory.resolve("arena-reviews")); var retry = change(store, failedReview.state(), PUBLISH);
        assertFalse(retry.saved()); assertNull(retry.reviewFailure()); assertEquals(failedReview.state().saved(), retry.submitted());
        assertEquals(before, moves.get()); assertArrayEquals(draft, fields(files).get(DRAFT));
        assertEquals(1, reviews().listPending().size());
    }

    @Test void publishCommandFollowsQueuedSaveAndUsesCommittedVersion() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files); var preview = change(store, load(store), PREVIEW).state();
        var save = new AtomicReference<ArenaPlayerStore.Change>(); var submitted = new AtomicReference<ArenaRuleset>();
        store.change(player, preview, ArenaPlayerStore.Edit.simple(SAVE), success(save));
        store.publishSaved(player, success(submitted)); callback(); callback();
        assertEquals(save.get().state().saved(), submitted.get());
        assertEquals(submitted.get().metadata().hash(), reviews().listPending().getFirst().hash());
    }

    @Test void revokedPublishedPermissionRejectsCurrentEditorAndResetReturnsToPersonalDesign() throws Exception {
        var source = shared(); var files = new PlayerStateFileStore(directory); var store = store(files);
        var publishedEdit = prepareEdit(store, source); applyEdit(store, publishedEdit);
        var state = saved(store); byte[] before = fields(files).get(DRAFT);
        var author = ArenaRulesetEditorSession.edit(AUTHOR, source); author.revokeEditor(OWNER); publish(author, AUTHOR);
        var failure = new AtomicReference<RuntimeException>();
        store.change(player, state, ArenaPlayerStore.Edit.simple(WIDTH), (value, problem) -> failure.set(problem)); callback();
        assertTrue(failure.get().getMessage().contains("reset")); assertArrayEquals(before, fields(files).get(DRAFT));
        store.saved(player, (value, problem) -> failure.set(problem)); callback(); assertInstanceOf(SecurityException.class, failure.get());
        var reset = new AtomicReference<ArenaPlayerStore.State>(); store.load(player, true, success(reset)); callback();
        assertEquals(OWNER, reset.get().draft().metadata().author()); assertEquals("1.0.0", reset.get().draft().metadata().version());
        var changed = new AtomicReference<ArenaPlayerStore.State>(); store.changeEditor(player, OTHER, true, success(changed)); callback();
        assertEquals(OWNER, changed.get().saved().metadata().author()); assertTrue(changed.get().saved().metadata().permissions().editors().contains(OTHER));
        store.changeEditor(player, OTHER, false, success(changed)); callback(); assertFalse(changed.get().saved().metadata().permissions().editors().contains(OTHER));
    }

    @Test void publishedEditRejectsStaleDraftAndPermissionRevocationBeforeConfirmation() throws Exception {
        var source = shared(); var files = new PlayerStateFileStore(directory); var store = store(files); var state = load(store);
        var edit = prepareEdit(store, source); adjust(store, state, WIDTH, 1);
        var failure = new AtomicReference<RuntimeException>();
        store.applyPublishedEdit(player, edit, (value, problem) -> failure.set(problem)); callback(); assertTrue(failure.get().getMessage().contains("已变化"));
        edit = prepareEdit(store, source);
        var author = ArenaRulesetEditorSession.edit(AUTHOR, source); author.revokeEditor(OWNER); publish(author, AUTHOR);
        byte[] before = fields(files).get(DRAFT);
        store.applyPublishedEdit(player, edit, (value, problem) -> failure.set(problem)); callback(); assertNotNull(failure.get());
        assertArrayEquals(before, fields(files).get(DRAFT));
    }

    @Test void publishedEditSafeFailureIsRetryableAndAppliedConfirmationCannotBeReused() throws Exception {
        var source = shared(); var deny = new AtomicBoolean(); var files = files(deny); var store = store(files); saved(store);
        byte[] saved = fields(files).get(SAVED); var edit = prepareEdit(store, source); var failure = new AtomicReference<RuntimeException>();
        deny.set(true); store.applyPublishedEdit(player, edit, (value, problem) -> failure.set(problem)); callback();
        assertInstanceOf(PlayerStateStore.UnavailableException.class, failure.get()); deny.set(false); applyEdit(store, edit);
        var state = load(store); assertEquals(AUTHOR, state.draft().metadata().author()); assertArrayEquals(saved, fields(files).get(SAVED));
        store.applyPublishedEdit(player, edit, (value, problem) -> failure.set(problem)); callback(); assertTrue(failure.get().getMessage().contains("重复"));
    }

    @Test void cloneRechecksDraftAndPersonalPublishedVersionBeforeReplacingCheckpoint() throws Exception {
        var source = shared(); var files = new PlayerStateFileStore(directory); var store = store(files); var state = saved(store);
        var clone = prepareClone(store, source); state = adjust(store, state, WIDTH, 1).state();
        var failure = new AtomicReference<RuntimeException>();
        store.cloneDraft(player, clone, (value, problem) -> failure.set(problem)); callback(); assertTrue(failure.get().getMessage().contains("已变化"));
        clone = prepareClone(store, source); var personal = ArenaRulesetEditorSession.edit(OWNER, state.saved());
        personal.bumpPatchVersion(); publish(personal, OWNER);
        store.cloneDraft(player, clone, (value, problem) -> failure.set(problem)); callback(); assertTrue(failure.get().getMessage().contains("个人发布版本"));
        byte[] saved = fields(files).get(SAVED); clone = prepareClone(store, source);
        store.cloneDraft(player, clone, success(new AtomicReference<>())); callback(); var cloned = load(store);
        assertEquals("1.0.2", cloned.draft().metadata().version()); assertEquals(OWNER, cloned.draft().metadata().author());
        assertFalse(cloned.draft().metadata().permissions().publicRead()); assertFalse(cloned.canUndo());
        assertEquals(List.of(ArenaRoom.reference(source)), cloned.draft().metadata().dependencies()); assertArrayEquals(saved, fields(files).get(SAVED));
    }

    @Test void cloneSafeFailureRetriesOnceAndDoesNotAlterSavedDocument() throws Exception {
        var source = shared(); var deny = new AtomicBoolean(); var files = files(deny); var store = store(files); saved(store);
        byte[] saved = fields(files).get(SAVED); var clone = prepareClone(store, source); var failure = new AtomicReference<RuntimeException>();
        deny.set(true); store.cloneDraft(player, clone, (value, problem) -> failure.set(problem)); callback();
        assertInstanceOf(PlayerStateStore.UnavailableException.class, failure.get()); deny.set(false);
        store.cloneDraft(player, clone, success(new AtomicReference<>())); callback(); assertArrayEquals(saved, fields(files).get(SAVED));
        store.cloneDraft(player, clone, (value, problem) -> failure.set(problem)); callback(); assertTrue(failure.get().getMessage().contains("已经完成"));
    }

    @Test void exportFollowsSaveRejectsStaleConfirmationAndCanRetryFilesystemRefusal() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files); var state = saved(store);
        var service = new DesignExportService(new DesignExportStore(directory)); var export = prepareExport(store, service);
        state = change(store, adjust(store, state, WIDTH, 1).state(), PREVIEW).state();
        store.change(player, state, ArenaPlayerStore.Edit.simple(SAVE), success(new AtomicReference<>()));
        var failure = new AtomicReference<RuntimeException>(); store.export(player, service, export, (value, problem) -> failure.set(problem)); callback(); callback();
        assertTrue(failure.get().getMessage().contains("发生变化")); assertFalse(Files.exists(directory.resolve("design-exports")));
        export = prepareExport(store, service); byte[] before = fields(files).get(DRAFT); Files.writeString(directory.resolve("design-exports"), "blocked");
        store.export(player, service, export, (value, problem) -> failure.set(problem)); callback(); assertNotNull(failure.get());
        Files.delete(directory.resolve("design-exports")); var result = new AtomicReference<DesignExportStore.Exported>();
        store.export(player, service, export, success(result)); callback();
        var document = (ArenaRuleset) codec.load(Files.readString(directory.resolve("design-exports").resolve(result.get().fileName())));
        assertEquals(state.draft().width(), document.width()); assertArrayEquals(before, fields(files).get(DRAFT));
        store.export(player, service, export, (value, problem) -> failure.set(problem)); callback(); assertTrue(failure.get().getMessage().contains("已经完成"));
    }

    @Test void malformedSavedDataCannotBeExportedOrReplaceAnExistingCheckpoint() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files); var state = saved(store); byte[] draft = fields(files).get(DRAFT);
        files.save(OWNER, "arena", Map.of(DRAFT, draft, SAVED, new byte[]{(byte) 0xff}));
        var failure = new AtomicReference<RuntimeException>(); store.saved(player, (value, problem) -> failure.set(problem)); callback();
        assertTrue(failure.get().getMessage().contains("UTF-8"));
        var service = new DesignExportService(new DesignExportStore(directory));
        store.prepareExport(player, service, DesignExportService.Request.parse("arena:test", "1.0.0", "private"), (value, problem) -> failure.set(problem)); callback();
        assertNotNull(failure.get()); assertFalse(Files.exists(directory.resolve("design-exports")));
        assertNotNull(change(store, state, UNDO).message()); assertArrayEquals(draft, fields(files).get(DRAFT));
    }

    @Test void expiryDisconnectAndOldQuitCannotPublishOrApplyQueuedChangesToNewConnection() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var slow = new AtomicBoolean();
        var files = new PlayerStateFileStore(directory, this::move, path -> {
            if (slow.compareAndSet(true, false)) { entered.countDown(); await(release); }
            PlayerStateFileStore.forceDirectory(path);
        });
        var store = store(files); var initial = load(store); var failure = new AtomicReference<RuntimeException>();
        try {
            slow.set(true); store.load(player, false, success(new AtomicReference<>())); assertTrue(entered.await(5, TimeUnit.SECONDS));
            store.change(player, initial, ArenaPlayerStore.Edit.adjust(WIDTH, 1), (value, problem) -> failure.set(problem));
            nanos.addAndGet(PlayerRequestGate.MAX_QUEUE_NANOS); release.countDown(); callback(); callback();
            assertEquals(PlayerStorageWorker.expired("竞技规则"), failure.get().getMessage());
            store.load(player, false, (value, problem) -> fail("Old callback published")); var old = take();
            Player fresh = player(); store.connected(fresh); store.disconnected(player); old.run();
            var result = new AtomicReference<ArenaPlayerStore.State>(); store.load(fresh, false, success(result)); callback();
            assertEquals(codec.writeEdited(initial.draft(), OWNER), codec.writeEdited(result.get().draft(), OWNER));
            store.load(fresh, true, (value, problem) -> fail("Disconnected callback published"));
            store.disconnected(fresh); assertTrue(store.close()); callbacks.forEach(Runnable::run);
        } finally { release.countDown(); }
    }

    @Test void viewsRequireLatestRequestOriginalInventoryAndExactConnection() throws Exception {
        var store = store(new PlayerStateFileStore(directory)); var first = store.beginView(player); var next = store.beginView(player);
        assertFalse(store.takeView(player, first)); assertTrue(store.takeView(player, next)); assertFalse(store.takeView(player, next));
        first = store.beginView(player); inventory = inventory(); assertFalse(store.takeView(player, first));
        first = store.beginView(player); store.cancelView(player); assertFalse(store.takeView(player, first));
        first = store.beginView(player); Player fresh = player(); store.connected(fresh); store.disconnected(player);
        assertFalse(store.takeView(fresh, first)); assertTrue(store.takeView(fresh, store.beginView(fresh)));
    }

    @Test void uncertainCommitFencesSubsequentResetAndExport() throws Exception {
        var ordinary = new PlayerStateFileStore(directory); var seed = store(ordinary); var initial = saved(seed); assertTrue(seed.close());
        var files = new PlayerStateFileStore(directory, (source, target) -> { move(source, target); throw new IOException("after move"); });
        var store = store(files); var state = load(store); var failure = new AtomicReference<RuntimeException>();
        store.change(player, state, ArenaPlayerStore.Edit.adjust(WIDTH, 1), (value, problem) -> failure.set(problem)); callback();
        assertInstanceOf(PlayerStateStore.UnavailableException.class, failure.get());
        store.load(player, true, (value, problem) -> failure.set(problem)); callback(); assertInstanceOf(PlayerStateStore.UnavailableException.class, failure.get());
        store.prepareExport(player, new DesignExportService(new DesignExportStore(directory)),
                DesignExportService.Request.parse("arena:test", "1.0.0", "private"), (value, problem) -> failure.set(problem)); callback();
        assertInstanceOf(PlayerStateStore.UnavailableException.class, failure.get()); assertFalse(Files.exists(directory.resolve("design-exports")));
        assertEquals(initial.saved(), decode(fields(ordinary).get(SAVED)));
    }

    private ArenaPlayerStore store(PlayerStateFileStore files) throws Exception {
        var releases = releases(); releases.seedBundled(starter());
        var store = new ArenaPlayerStore("test", files, releases, reviews(), starter(),
                (player, work, retired) -> { callbacks.add(work); return true; }, (message, failure) -> fail(message, failure), nanos::get);
        stores.add(store); store.connected(player); return store;
    }
    private PlayerStateFileStore files(AtomicBoolean deny) {
        return new PlayerStateFileStore(directory, (source, target) -> {
            if (deny.get()) throw new AtomicMoveNotSupportedException(source.toString(), target.toString(), "refused before move");
            move(source, target);
        });
    }
    private ArenaPlayerStore.State load(ArenaPlayerStore store) throws Exception {
        var result = new AtomicReference<ArenaPlayerStore.State>(); store.load(player, false, success(result)); callback(); return result.get();
    }
    private ArenaPlayerStore.Change change(ArenaPlayerStore store, ArenaPlayerStore.State state, ArenaPlayerStore.Action action) throws Exception {
        return adjust(store, state, action, 0);
    }
    private ArenaPlayerStore.Change adjust(ArenaPlayerStore store, ArenaPlayerStore.State state, ArenaPlayerStore.Action action, int delta) throws Exception {
        var result = new AtomicReference<ArenaPlayerStore.Change>(); store.change(player, state, ArenaPlayerStore.Edit.adjust(action, delta), success(result)); callback(); return result.get();
    }
    private ArenaPlayerStore.State saved(ArenaPlayerStore store) throws Exception {
        return change(store, change(store, load(store), PREVIEW).state(), SAVE).state();
    }
    private Map<String, byte[]> fields(PlayerStateFileStore files) throws IOException { return files.load(OWNER, "arena").orElseThrow(); }
    private ArenaRuleset decode(byte[] bytes) { return (ArenaRuleset) codec.load(new String(bytes, StandardCharsets.UTF_8)); }
    private ArenaRuleset starter() throws IOException {
        try (var input = getClass().getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            return decode(Objects.requireNonNull(input).readAllBytes());
        }
    }
    private PublishedDesignStore releases() { return new PublishedDesignStore(directory.resolve("published-designs"), codec); }
    private ArenaReviewQueue reviews() { return new ArenaReviewQueue(directory, codec, releases()); }
    private ArenaRuleset shared() throws Exception {
        releases().seedBundled(starter()); var session = ArenaRulesetEditorSession.create(AUTHOR, starter());
        session.grantEditor(OWNER); session.setSharing(true, true); return publish(session, AUTHOR);
    }
    private ArenaRuleset publish(ArenaRulesetEditorSession session, UUID actor) throws IOException {
        session.preview(); return (ArenaRuleset) releases().publish(codec.load(session.save(codec)), actor);
    }
    private ArenaPlayerStore.PublishedEdit prepareEdit(ArenaPlayerStore store, ArenaRuleset source) throws Exception {
        var result = new AtomicReference<ArenaPlayerStore.PublishedEdit>();
        store.preparePublishedEdit(player, source.metadata().id().value(), source.metadata().version(), success(result)); callback(); return result.get();
    }
    private void applyEdit(ArenaPlayerStore store, ArenaPlayerStore.PublishedEdit edit) throws Exception {
        store.applyPublishedEdit(player, edit, success(new AtomicReference<>())); callback();
    }
    private ArenaPlayerStore.Clone prepareClone(ArenaPlayerStore store, ArenaRuleset source) throws Exception {
        var result = new AtomicReference<ArenaPlayerStore.Clone>();
        store.prepareClone(player, source.metadata().id().value(), source.metadata().version(), success(result)); callback(); return result.get();
    }
    private ArenaPlayerStore.Export prepareExport(ArenaPlayerStore store, DesignExportService service) throws Exception {
        var result = new AtomicReference<ArenaPlayerStore.Export>();
        store.prepareExport(player, service, DesignExportService.Request.parse("arena:export", "2.0.0", "cloneable"), success(result)); callback(); return result.get();
    }
    private <T> BiConsumer<T, RuntimeException> success(AtomicReference<T> result) { return (value, failure) -> { assertNull(failure); result.set(value); }; }
    private Runnable take() throws Exception { Runnable next = callbacks.poll(5, TimeUnit.SECONDS); assertNotNull(next); return next; }
    private void callback() throws Exception { take().run(); nanos.addAndGet(PlayerRequestGate.TOKEN_NANOS); }
    private void move(Path source, Path target) throws IOException { Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
    }
    private Inventory inventory() { return (Inventory) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Inventory.class}, (proxy, method, args) -> { throw new AssertionError(method); }); }
    private Player player() {
        var pdc = (PersistentDataContainer) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{PersistentDataContainer.class},
                (proxy, method, args) -> { assertSame(playerThread, Thread.currentThread()); return legacy.get(((NamespacedKey) args[0]).getKey()); });
        var view = (InventoryView) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{InventoryView.class}, (proxy, method, args) -> {
            assertSame(playerThread, Thread.currentThread()); if (method.getName().equals("getTopInventory")) return inventory; throw new AssertionError(method);
        });
        return (Player) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Player.class}, (proxy, method, args) -> {
            assertSame(playerThread, Thread.currentThread(), "Bukkit access escaped player thread");
            return switch (method.getName()) {
                case "getUniqueId" -> OWNER;
                case "getPersistentDataContainer" -> pdc;
                case "getOpenInventory" -> view;
                default -> throw new AssertionError("Unexpected player access: " + method.getName());
            };
        });
    }
}
