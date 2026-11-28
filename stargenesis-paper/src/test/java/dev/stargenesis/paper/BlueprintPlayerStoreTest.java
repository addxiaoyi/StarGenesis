package dev.stargenesis.paper;

import dev.stargenesis.api.design.*;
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

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class BlueprintPlayerStoreTest {
    private static final UUID OWNER = new UUID(0, 96), AUTHOR = new UUID(0, 97);
    private static final String DRAFT = "blueprint-editor-checkpoint-v1", SAVED = "blueprint-saved-v1";
    private static final String ASSEMBLY = "blueprint-assembly-checkpoint-v1";
    private final ModuleCatalog catalog = ModuleCatalog.standard();
    private final BlueprintBudget budget = BlueprintBudget.standard();
    @TempDir Path directory;
    private final DesignCodec codec = new DesignCodec();
    private final Thread playerThread = Thread.currentThread();
    private final BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
    private final Map<String, byte[]> legacy = new HashMap<>();
    private final List<BlueprintPlayerStore> stores = new ArrayList<>();
    private final AtomicLong nanos = new AtomicLong();
    private Inventory inventory = inventory();
    private final Player player = player();

    @AfterEach void close() { stores.forEach(store -> assertTrue(store.close())); }

    @Test void migrationCapturesLegacyOnPlayerAndPublishesOnlyAfterWorkerCommit() throws Exception {
        byte[] original = starter(OWNER).encodeCheckpoint(codec); legacy.put(DRAFT, original.clone());
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var files = new PlayerStateFileStore(directory, (temporary, target) -> {
            assertEquals("StarGenesis-blueprint-player-storage", Thread.currentThread().getName());
            entered.countDown(); await(release); move(temporary, target);
        });
        var store = store(files); var result = new AtomicReference<BlueprintPlayerStore.State>();
        try {
            store.load(player, false, success(result)); assertTrue(entered.await(5, TimeUnit.SECONDS));
            legacy.get(DRAFT)[0] = 0; assertTrue(callbacks.isEmpty()); release.countDown(); callback();
            assertArrayEquals(original, fields(files).get(DRAFT));
            assertThrows(UnsupportedOperationException.class, () -> result.get().draft().components().clear());
            var component = result.get().draft().components().getFirst();
            assertEquals(component, result.get().componentAt(component.x(), component.y(), component.z()));
            assertNull(result.get().componentAt(16, 16, 16));
        } finally { release.countDown(); }
    }

    @Test void staleEditorCannotOverwriteNewEditAndSavedReadsFollowSave() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files); var initial = load(store);
        var edited = rotate(store, initial);
        var stale = change(store, initial, BlueprintPlayerStore.Action.UNDO);
        assertNotNull(stale.message()); assertEquals(edited.draft().components(), stale.state().draft().components());
        var preview = change(store, edited, BlueprintPlayerStore.Action.PREVIEW);
        var save = new AtomicReference<BlueprintPlayerStore.Change>(); var saved = new AtomicReference<Blueprint>();
        store.change(player, preview.state(), BlueprintPlayerStore.Edit.simple(BlueprintPlayerStore.Action.SAVE, null), success(save));
        store.saved(player, success(saved)); callback(); callback();
        assertTrue(save.get().saved()); assertEquals(save.get().state().draft(), saved.get());
        assertNotEquals(initial.draft().components(), edited.draft().components());
    }

    @Test void savedOnlyChangeInvalidatesEditorEvenWhenDraftBytesMatch() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files); var state = saved(store);
        var other = starter(OWNER); other.rotate(other.draft().components().getFirst().id()); other.preview();
        byte[] current = other.save(codec).getBytes(StandardCharsets.UTF_8);
        byte[] draft = fields(files).get(DRAFT); files.save(OWNER, "blueprint", Map.of(DRAFT, draft, SAVED, current));
        var change = change(store, state, BlueprintPlayerStore.Action.UNDO);
        assertNotNull(change.message()); assertArrayEquals(draft, fields(files).get(DRAFT)); assertArrayEquals(current, fields(files).get(SAVED));
    }

    @Test void failedSaveKeepsPreviewAndBothFieldsForRetry() throws Exception {
        var deny = new AtomicBoolean();
        var files = new PlayerStateFileStore(directory, (source, target) -> {
            if (deny.get()) throw new AtomicMoveNotSupportedException(source.toString(), target.toString(), "refused before move");
            move(source, target);
        });
        var store = store(files); var preview = change(store, load(store), BlueprintPlayerStore.Action.PREVIEW).state();
        byte[] before = fields(files).get(DRAFT); var failure = new AtomicReference<RuntimeException>();
        deny.set(true); store.change(player, preview, BlueprintPlayerStore.Edit.simple(BlueprintPlayerStore.Action.SAVE, null), (value, problem) -> failure.set(problem)); callback();
        assertInstanceOf(PlayerStateStore.UnavailableException.class, failure.get()); deny.set(false);
        assertArrayEquals(before, fields(files).get(DRAFT)); assertFalse(fields(files).containsKey(SAVED));
        assertTrue(change(store, preview, BlueprintPlayerStore.Action.SAVE).saved());
        var editor = BlueprintEditorSession.restoreCheckpoint(OWNER, fields(files).get(DRAFT), codec, catalog, budget);
        assertEquals(editor.draft(), codec.load(new String(fields(files).get(SAVED), StandardCharsets.UTF_8)));
    }

    @Test void currentRecordWinsOverBadLegacyAndUnchangedReadsDoNotWrite() throws Exception {
        var ordinary = new PlayerStateFileStore(directory); var seed = store(ordinary); saved(seed); assembly(seed, false); assertTrue(seed.close());
        legacy.put(DRAFT, new byte[]{0}); legacy.put(ASSEMBLY, new byte[]{0}); var reads = new AtomicInteger();
        var files = new PlayerStateFileStore(directory, (source, target) -> fail("Unchanged read wrote"), path -> {
            if (path.getFileName().toString().equals(OWNER.toString())) reads.incrementAndGet();
            PlayerStateFileStore.forceDirectory(path);
        });
        var store = store(files); load(store); assertEquals(1, reads.get());
        assembly(store, false); assertEquals(3, reads.get(), "One read per involved domain");
    }

    @Test void invalidDraftNeedsExplicitResetWhichPreservesSavedBlueprint() throws Exception {
        var files = new PlayerStateFileStore(directory); byte[] saved = savedBlueprint(OWNER);
        files.save(OWNER, "blueprint", Map.of(SAVED, saved, DRAFT, new byte[]{0})); var store = store(files);
        var failure = new AtomicReference<RuntimeException>(); store.load(player, false, (value, problem) -> failure.set(problem)); callback();
        assertTrue(failure.get().getMessage().contains("reset")); assertArrayEquals(new byte[]{0}, fields(files).get(DRAFT));
        store.load(player, true, success(new AtomicReference<>())); callback(); assertArrayEquals(saved, fields(files).get(SAVED));
    }

    @Test void missingDraftUsesStarterAndForeignSavedBlueprintCannotAssemble() throws Exception {
        var files = new PlayerStateFileStore(directory); files.save(OWNER, "blueprint", Map.of(SAVED, savedBlueprint(AUTHOR)));
        var store = store(files); assertEquals(OWNER, load(store).draft().metadata().author());
        var failure = new AtomicReference<RuntimeException>();
        store.saved(player, (value, problem) -> failure.set(problem)); callback(); assertInstanceOf(SecurityException.class, failure.get());
        store.assembly(player, true, (value, problem) -> failure.set(problem)); callback(); assertInstanceOf(SecurityException.class, failure.get());
        assertTrue(files.load(OWNER, "assembly").orElse(Map.of()).isEmpty());
        assertEquals(OWNER, load(store).draft().metadata().author());
    }

    @Test void cloneConfirmRejectsInterveningEditAndPreservesSavedBlueprint() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files); var state = saved(store); byte[] saved = fields(files).get(SAVED);
        var fixture = cloneFixture(); var clone = prepareClone(store, fixture); state = rotate(store, state);
        var failure = new AtomicReference<RuntimeException>();
        store.cloneDraft(player, fixture.service, clone, (value, problem) -> failure.set(problem)); callback();
        assertTrue(failure.get().getMessage().contains("已变化"));
        clone = prepareClone(store, fixture); store.cloneDraft(player, fixture.service, clone, success(new AtomicReference<>())); callback();
        var cloned = load(store); assertEquals(1, cloned.draft().components().size()); assertEquals(1, cloned.draft().metadata().dependencies().size());
        assertArrayEquals(saved, fields(files).get(SAVED)); assertFalse(cloned.canUndo());
        assertNotNull(change(store, state, BlueprintPlayerStore.Action.SAVE).message()); assertArrayEquals(saved, fields(files).get(SAVED));
    }

    @Test void cloneRechecksTrustAndCanRetrySafeWriteFailureButCannotApplyTwice() throws Exception {
        var deny = new AtomicBoolean(); var files = new PlayerStateFileStore(directory, (source, target) -> {
            if (deny.get()) throw new AtomicMoveNotSupportedException(source.toString(), target.toString(), "refused"); move(source, target);
        });
        var store = store(files); load(store); var fixture = cloneFixture(); var clone = prepareClone(store, fixture);
        fixture.trust.revoke(AUTHOR); var failure = new AtomicReference<RuntimeException>();
        store.cloneDraft(player, fixture.service, clone, (value, problem) -> failure.set(problem)); callback(); assertInstanceOf(SecurityException.class, failure.get());
        fixture.trust.trust(AUTHOR, fixture.publicKey); deny.set(true);
        store.cloneDraft(player, fixture.service, clone, (value, problem) -> failure.set(problem)); callback(); assertInstanceOf(PlayerStateStore.UnavailableException.class, failure.get());
        deny.set(false); store.cloneDraft(player, fixture.service, clone, success(new AtomicReference<>())); callback();
        store.cloneDraft(player, fixture.service, clone, (value, problem) -> failure.set(problem)); callback(); assertTrue(failure.get().getMessage().contains("已经完成"));
    }

    @Test void exportReadsCommittedSaveAndStaleConfirmationCannotExportNewContent() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files); var state = saved(store);
        var service = new DesignExportService(new DesignExportStore(directory)); var export = prepareExport(store, service);
        state = change(store, rotate(store, state), BlueprintPlayerStore.Action.PREVIEW).state();
        store.change(player, state, BlueprintPlayerStore.Edit.simple(BlueprintPlayerStore.Action.SAVE, null), success(new AtomicReference<>()));
        var failure = new AtomicReference<RuntimeException>(); store.export(player, service, export, (value, problem) -> failure.set(problem)); callback(); callback();
        assertTrue(failure.get().getMessage().contains("发生变化")); assertFalse(Files.exists(directory.resolve("design-exports")));
        export = prepareExport(store, service); var result = new AtomicReference<DesignExportStore.Exported>();
        store.export(player, service, export, success(result)); callback();
        var document = (Blueprint) codec.load(Files.readString(directory.resolve("design-exports").resolve(result.get().fileName())));
        assertEquals(state.draft().components(), document.components());
        store.export(player, service, export, (value, problem) -> failure.set(problem)); callback(); assertTrue(failure.get().getMessage().contains("已经完成"));
    }

    @Test void exportCanRetryFilesystemRefusalWithoutChangingBlueprint() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files); saved(store);
        var service = new DesignExportService(new DesignExportStore(directory)); var export = prepareExport(store, service);
        byte[] before = fields(files).get(DRAFT); Files.writeString(directory.resolve("design-exports"), "blocked");
        var failure = new AtomicReference<RuntimeException>(); store.export(player, service, export, (value, problem) -> failure.set(problem)); callback();
        assertNotNull(failure.get()); assertArrayEquals(before, fields(files).get(DRAFT));
        Files.delete(directory.resolve("design-exports")); store.export(player, service, export, success(new AtomicReference<>())); callback();
    }

    @Test void assemblyRechecksSavedBlueprintOnEveryPlacementAndResetBindsNewestSave() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files); var editor = saved(store); var state = assembly(store, false);
        byte[] before = progress(files); editor = change(store, rotate(store, editor), BlueprintPlayerStore.Action.PREVIEW).state();
        store.change(player, editor, BlueprintPlayerStore.Edit.simple(BlueprintPlayerStore.Action.SAVE, null), success(new AtomicReference<>()));
        var next = state.nextComponent(); var failure = new AtomicReference<RuntimeException>();
        store.place(player, state, next.x(), next.y(), next.z(), (value, problem) -> failure.set(problem)); callback(); callback();
        assertTrue(failure.get().getMessage().contains("蓝图已变化")); assertArrayEquals(before, progress(files));
        state = assembly(store, true); assertEquals(editor.draft().components(), state.blueprint().components());
        assertEquals(0, state.placedCount()); assertEquals(1, place(store, state).state().placedCount());
    }

    @Test void staleAssemblyRefreshesWithoutAdvancingNewProgressAndCompletionIsImmutable() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files); saved(store); var initial = assembly(store, false);
        var current = place(store, initial).state(); byte[] before = progress(files);
        var stale = place(store, initial); assertNotNull(stale.message()); assertEquals(1, stale.state().placedCount()); assertArrayEquals(before, progress(files));
        assertEquals(0, initial.placedCount()); var placed = current.placedComponents();
        assertThrows(UnsupportedOperationException.class, placed::clear);
        while (!current.complete()) current = place(store, current).state();
        assertEquals(current.totalComponents(), current.placedCount()); assertEquals(current.blueprint().connections().size(), current.completedConnections().size());
        assertThrows(UnsupportedOperationException.class, () -> initial.completedConnections().clear());
        assertEquals(new BlueprintAnalyzer(catalog, budget).analyze(current.blueprint()).shapeHash(), current.shapeHash());
        assertEquals(current.placedCount(), assembly(store, false).placedCount());
    }

    @Test void failedAssemblyWriteLeavesProgressAndCanRetryOriginalState() throws Exception {
        var deny = new AtomicBoolean(); var files = new PlayerStateFileStore(directory, (source, target) -> {
            if (deny.get()) throw new AtomicMoveNotSupportedException(source.toString(), target.toString(), "refused"); move(source, target);
        });
        var store = store(files); saved(store); var state = assembly(store, false); byte[] before = progress(files);
        var next = state.nextComponent(); var failure = new AtomicReference<RuntimeException>(); deny.set(true);
        store.place(player, state, next.x(), next.y(), next.z(), (value, problem) -> failure.set(problem)); callback();
        assertInstanceOf(PlayerStateStore.UnavailableException.class, failure.get()); assertArrayEquals(before, progress(files));
        deny.set(false); assertEquals(1, place(store, state).state().placedCount());
    }

    @Test void expiryAndDisconnectSkipQueuedWorkAndOldQuitKeepsNewConnection() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var slow = new AtomicBoolean();
        var files = new PlayerStateFileStore(directory, this::move, path -> {
            if (slow.compareAndSet(true, false)) { entered.countDown(); await(release); }
            PlayerStateFileStore.forceDirectory(path);
        });
        var store = store(files); var initial = load(store); var failure = new AtomicReference<RuntimeException>();
        try {
            slow.set(true); store.load(player, false, success(new AtomicReference<>())); assertTrue(entered.await(5, TimeUnit.SECONDS));
            store.change(player, initial, BlueprintPlayerStore.Edit.simple(BlueprintPlayerStore.Action.UNDO, null), (value, problem) -> failure.set(problem));
            nanos.addAndGet(PlayerRequestGate.MAX_QUEUE_NANOS); release.countDown(); callback(); callback();
            assertEquals(PlayerStorageWorker.expired("蓝图"), failure.get().getMessage());
            store.load(player, false, (value, problem) -> fail("Old callback published")); var old = take();
            Player fresh = player(); store.connected(fresh); store.disconnected(player); old.run();
            var result = new AtomicReference<BlueprintPlayerStore.State>(); store.load(fresh, false, success(result)); callback(); assertFalse(result.get().canUndo());
            store.load(fresh, true, (value, problem) -> fail("Disconnected callback published"));
            store.disconnected(fresh); assertTrue(store.close()); callbacks.forEach(Runnable::run);
        } finally { release.countDown(); }
    }

    @Test void sharedViewsRequireLatestRequestConnectionAndOriginalInventory() throws Exception {
        var store = store(new PlayerStateFileStore(directory)); var first = store.beginView(player); var next = store.beginView(player);
        assertFalse(store.takeView(player, first)); assertTrue(store.takeView(player, next)); assertFalse(store.takeView(player, next));
        first = store.beginView(player); inventory = inventory(); assertFalse(store.takeView(player, first));
        first = store.beginView(player); store.cancelView(player); assertFalse(store.takeView(player, first));
        first = store.beginView(player); Player fresh = player(); store.connected(fresh); store.disconnected(player); assertFalse(store.takeView(fresh, first));
        assertTrue(store.takeView(fresh, store.beginView(fresh)));
    }

    @Test void uncertainCommitFencesResetAndAssembly() throws Exception {
        var ordinary = new PlayerStateFileStore(directory); var seed = store(ordinary); saved(seed); assembly(seed, false); assertTrue(seed.close());
        var files = new PlayerStateFileStore(directory, (source, target) -> { move(source, target); throw new IOException("after move"); });
        var store = store(files); var initial = load(store); var failure = new AtomicReference<RuntimeException>();
        store.change(player, initial, BlueprintPlayerStore.Edit.simple(BlueprintPlayerStore.Action.ROTATE, initial.draft().components().getFirst().id()), (value, problem) -> failure.set(problem)); callback();
        assertInstanceOf(PlayerStateFileStore.CommitUncertainException.class, failure.get().getCause());
        var committed = BlueprintEditorSession.restoreCheckpoint(OWNER, fields(ordinary).get(DRAFT), codec, catalog, budget);
        assertNotEquals(initial.draft().components(), committed.draft().components());
        store.load(player, true, (value, problem) -> failure.set(problem)); callback(); assertInstanceOf(PlayerStateFileStore.CommitUncertainException.class, failure.get().getCause());
        store.assembly(player, true, (value, problem) -> failure.set(problem)); callback(); assertInstanceOf(PlayerStateFileStore.CommitUncertainException.class, failure.get().getCause());
    }
    private BlueprintPlayerStore store(PlayerStateFileStore files) {
        var store = new BlueprintPlayerStore("stargenesis", files, (player, work, retired) -> { callbacks.add(work); return true; },
                (message, failure) -> fail(message, failure), nanos::get);
        stores.add(store); store.connected(player); return store;
    }
    private BlueprintPlayerStore.State load(BlueprintPlayerStore store) throws Exception {
        var result = new AtomicReference<BlueprintPlayerStore.State>(); store.load(player, false, success(result)); callback(); return result.get();
    }
    private BlueprintPlayerStore.Change change(BlueprintPlayerStore store, BlueprintPlayerStore.State state, BlueprintPlayerStore.Action action) throws Exception {
        var result = new AtomicReference<BlueprintPlayerStore.Change>(); store.change(player, state, BlueprintPlayerStore.Edit.simple(action, null), success(result)); callback(); return result.get();
    }
    private BlueprintPlayerStore.State saved(BlueprintPlayerStore store) throws Exception {
        return change(store, change(store, load(store), BlueprintPlayerStore.Action.PREVIEW).state(), BlueprintPlayerStore.Action.SAVE).state();
    }
    private Map<String, byte[]> fields(PlayerStateFileStore files) throws IOException { return files.load(OWNER, "blueprint").orElseThrow(); }
    private BlueprintEditorSession starter(UUID owner) throws Exception {
        try (var input = getClass().getResourceAsStream("/examples/blueprint.json")) {
            return BlueprintEditorSession.cloneFor(owner, (Blueprint) codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8)), catalog, budget);
        }
    }
    private byte[] savedBlueprint(UUID owner) throws Exception {
        var editor = starter(owner); editor.preview(); return editor.save(codec).getBytes(StandardCharsets.UTF_8);
    }
    @Test void rejectedCloneDoesNotInitializePersonalState() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files);
        for (var permissions : List.of(new DesignPermissions(false, true, Set.of()), new DesignPermissions(true, false, Set.of()))) {
            var fixture = cloneFixture(permissions); var failure = new AtomicReference<RuntimeException>();
            store.prepareClone(player, fixture.service, fixture.hash, (value, problem) -> { assertNull(value); failure.set(problem); });
            callback(); assertInstanceOf(SecurityException.class, failure.get());
            assertTrue(files.load(OWNER, "blueprint").isEmpty(), "Denied clone created a personal record");
        }
    }

    @Test void revokedCloneDoesNotMigrateLegacyUntilAuthorizedRetry() throws Exception {
        byte[] original = starter(OWNER).encodeCheckpoint(codec); legacy.put(DRAFT, original);
        var files = new PlayerStateFileStore(directory); var store = store(files); var fixture = cloneFixture();
        fixture.trust.revoke(AUTHOR); var failure = new AtomicReference<RuntimeException>();
        store.prepareClone(player, fixture.service, fixture.hash, (value, problem) -> { assertNull(value); failure.set(problem); });
        callback(); assertInstanceOf(SecurityException.class, failure.get());
        assertTrue(files.load(OWNER, "blueprint").isEmpty());
        fixture.trust.trust(AUTHOR, fixture.publicKey); assertNotNull(prepareClone(store, fixture));
        assertArrayEquals(original, fields(files).get(DRAFT));
    }

    private CloneFixture cloneFixture() throws Exception {
        return cloneFixture(new DesignPermissions(true, true, Set.of()));
    }
    private CloneFixture cloneFixture(DesignPermissions permissions) throws Exception {
        var key = DesignExchange.newSigningKey(); var trust = new DesignSigningTrustFileStore(directory); trust.trust(AUTHOR, key.getPublic().getEncoded());
        var meta = new DesignMetadata(new DesignId("author:sample"), 1, "1.0.0", AUTHOR, "test", List.of(), "", permissions);
        var source = new Blueprint(meta, List.of(new Blueprint.Component("core", ModuleCatalog.CORE_TYPE, 0, 0, 0, 0)), List.of());
        var exchange = new DesignExchange(codec); var archive = new SignedDesignArchiveStore(directory, exchange);
        String hash = archive.importSigned(exchange.sign(codec.writeEdited(source, AUTHOR), key).encode(), trust).artifactHash();
        return new CloneFixture(new DesignCloneService(archive, trust, 64), hash, trust, key.getPublic().getEncoded());
    }
    private BlueprintPlayerStore.State rotate(BlueprintPlayerStore store, BlueprintPlayerStore.State state) throws Exception {
        var result = new AtomicReference<BlueprintPlayerStore.Change>();
        store.change(player, state, BlueprintPlayerStore.Edit.simple(BlueprintPlayerStore.Action.ROTATE, state.draft().components().getFirst().id()), success(result));
        callback(); return result.get().state();
    }
    private BlueprintPlayerStore.AssemblyState assembly(BlueprintPlayerStore store, boolean reset) throws Exception {
        var result = new AtomicReference<BlueprintPlayerStore.AssemblyState>(); store.assembly(player, reset, success(result)); callback(); return result.get();
    }
    private BlueprintPlayerStore.AssemblyChange place(BlueprintPlayerStore store, BlueprintPlayerStore.AssemblyState state) throws Exception {
        var next = state.nextComponent(); var result = new AtomicReference<BlueprintPlayerStore.AssemblyChange>();
        store.place(player, state, next.x(), next.y(), next.z(), success(result)); callback(); return result.get();
    }
    private byte[] progress(PlayerStateFileStore files) throws IOException { return files.load(OWNER, "assembly").orElseThrow().get(ASSEMBLY); }
    private BlueprintPlayerStore.Clone prepareClone(BlueprintPlayerStore store, CloneFixture fixture) throws Exception {
        var result = new AtomicReference<BlueprintPlayerStore.Clone>(); store.prepareClone(player, fixture.service, fixture.hash, success(result)); callback(); return result.get();
    }
    private BlueprintPlayerStore.Export prepareExport(BlueprintPlayerStore store, DesignExportService service) throws Exception {
        var result = new AtomicReference<BlueprintPlayerStore.Export>();
        store.prepareExport(player, service, DesignExportService.Request.parse("author:export", "2.0.0", "cloneable"), success(result)); callback(); return result.get();
    }
    private record CloneFixture(DesignCloneService service, String hash, DesignSigningTrustFileStore trust, byte[] publicKey) { }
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
