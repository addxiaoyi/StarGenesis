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
class ProgramPlayerStoreTest {
    private static final UUID OWNER = new UUID(0, 94), AUTHOR = new UUID(0, 95);
    private static final String DRAFT = "program-editor-checkpoint-v1", SAVED = "program-saved-v1";
    @TempDir Path directory;
    private final DesignCodec codec = new DesignCodec();
    private final Thread playerThread = Thread.currentThread();
    private final BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
    private final Map<String, byte[]> legacy = new HashMap<>();
    private final List<ProgramPlayerStore> stores = new ArrayList<>();
    private final AtomicLong nanos = new AtomicLong();
    private Inventory inventory = inventory();
    private final Player player = player();

    @AfterEach void close() { stores.forEach(store -> assertTrue(store.close())); }

    @Test void migrationCapturesLegacyOnPlayerAndPublishesOnlyAfterWorkerCommit() throws Exception {
        byte[] original = ProgramEditorSession.create(OWNER).encodeCheckpoint(codec); legacy.put(DRAFT, original.clone());
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var files = new PlayerStateFileStore(directory, (temporary, target) -> {
            assertEquals("StarGenesis-program-player-storage", Thread.currentThread().getName());
            entered.countDown(); await(release); move(temporary, target);
        });
        var store = store(files); var result = new AtomicReference<ProgramPlayerStore.State>();
        try {
            store.load(player, false, success(result)); assertTrue(entered.await(5, TimeUnit.SECONDS));
            legacy.get(DRAFT)[0] = 0; assertTrue(callbacks.isEmpty()); release.countDown(); callback();
            assertArrayEquals(original, fields(files).get(DRAFT));
            assertThrows(UnsupportedOperationException.class, () -> result.get().draft().nodes().clear());
        } finally { release.countDown(); }
    }

    @Test void staleMenuCannotOverwriteNewCommandAndSavedReadsFollowSave() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files); var initial = load(store);
        var edited = new AtomicReference<ProgramPlayerStore.State>();
        store.edit(player, new ProgramDraftEdit("sense_resource", Map.of("field", "resource_north"), List.of(), false), success(edited));
        var stale = new AtomicReference<ProgramPlayerStore.Change>();
        store.change(player, initial, ProgramPlayerStore.Edit.simple(ProgramPlayerStore.Action.PARAMETER), success(stale));
        callback(); callback();
        assertNotNull(stale.get().message()); assertEquals(0, stale.get().state().parameterChoice());
        assertEquals("resource_north", stale.get().state().draft().nodes().getFirst().parameters().get("field"));
        var preview = change(store, edited.get(), ProgramPlayerStore.Action.PREVIEW);
        var save = new AtomicReference<ProgramPlayerStore.Change>(); var saved = new AtomicReference<Program>();
        store.change(player, preview.state(), ProgramPlayerStore.Edit.simple(ProgramPlayerStore.Action.SAVE), success(save));
        store.saved(player, success(saved)); callback(); callback();
        assertTrue(save.get().saved()); assertEquals(save.get().state().draft(), saved.get());
        assertEquals(initial.draft().nodes().getFirst().parameters().get("field"), "resource_here");
    }

    @Test void failedSaveKeepsPreviewAndBothFieldsForRetry() throws Exception {
        var deny = new AtomicBoolean();
        var files = new PlayerStateFileStore(directory, (source, target) -> {
            if (deny.get()) throw new AtomicMoveNotSupportedException(source.toString(), target.toString(), "refused before move");
            move(source, target);
        });
        var store = store(files); var preview = change(store, load(store), ProgramPlayerStore.Action.PREVIEW).state();
        byte[] before = fields(files).get(DRAFT); var failure = new AtomicReference<RuntimeException>();
        deny.set(true); store.change(player, preview, ProgramPlayerStore.Edit.simple(ProgramPlayerStore.Action.SAVE), (value, problem) -> failure.set(problem)); callback();
        assertInstanceOf(PlayerStateStore.UnavailableException.class, failure.get()); deny.set(false);
        assertArrayEquals(before, fields(files).get(DRAFT)); assertFalse(fields(files).containsKey(SAVED));
        assertTrue(change(store, preview, ProgramPlayerStore.Action.SAVE).saved());
        var editor = ProgramEditorSession.resume(OWNER, fields(files).get(DRAFT), codec);
        assertEquals(editor.draft(), codec.load(new String(fields(files).get(SAVED), StandardCharsets.UTF_8)));
    }

    @Test void currentRecordWinsOverBadLegacyAndUnchangedReadsDoNotWrite() throws Exception {
        var ordinary = new PlayerStateFileStore(directory); var seed = store(ordinary); load(seed); assertTrue(seed.close());
        legacy.put(DRAFT, new byte[]{0}); var reads = new AtomicInteger();
        var files = new PlayerStateFileStore(directory, (source, target) -> fail("Unchanged read wrote"), path -> {
            if (path.getFileName().toString().equals(OWNER.toString())) reads.incrementAndGet();
            PlayerStateFileStore.forceDirectory(path);
        });
        var store = store(files); load(store); load(store); assertEquals(2, reads.get());
    }

    @Test void missingDraftUsesSavedProgramAndInvalidDraftNeedsExplicitReset() throws Exception {
        var files = new PlayerStateFileStore(directory); byte[] saved = savedProgram(OWNER);
        files.save(OWNER, "program", Map.of(SAVED, saved)); var store = store(files);
        assertEquals(codec.load(new String(saved, StandardCharsets.UTF_8)), load(store).draft());
        files.save(OWNER, "program", Map.of(SAVED, saved, DRAFT, new byte[]{0}));
        var failure = new AtomicReference<RuntimeException>(); store.load(player, false, (value, problem) -> failure.set(problem)); callback();
        assertInstanceOf(IllegalArgumentException.class, failure.get()); assertArrayEquals(new byte[]{0}, fields(files).get(DRAFT));
        store.load(player, true, success(new AtomicReference<>())); callback(); assertArrayEquals(saved, fields(files).get(SAVED));
    }

    @Test void foreignSavedProgramDoesNotSuspendWorker() throws Exception {
        var files = new PlayerStateFileStore(directory); files.save(OWNER, "program", Map.of(SAVED, savedProgram(AUTHOR)));
        var store = store(files); var failure = new AtomicReference<RuntimeException>();
        store.saved(player, (value, problem) -> failure.set(problem)); callback(); assertInstanceOf(SecurityException.class, failure.get());
        store.load(player, true, success(new AtomicReference<>())); callback();
        assertEquals(OWNER, load(store).draft().metadata().author());
    }

    @Test void cloneConfirmRejectsInterveningEditAndPreservesSavedProgram() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files); var state = saved(store); byte[] saved = fields(files).get(SAVED);
        var fixture = cloneFixture(); var clone = prepareClone(store, fixture);
        state = change(store, state, ProgramPlayerStore.Action.PARAMETER).state();
        var failure = new AtomicReference<RuntimeException>();
        store.cloneDraft(player, fixture.service, clone, (value, problem) -> failure.set(problem)); callback();
        assertTrue(failure.get().getMessage().contains("已变化")); assertEquals(1, load(store).parameterChoice());
        clone = prepareClone(store, fixture); store.cloneDraft(player, fixture.service, clone, success(new AtomicReference<>())); callback();
        var cloned = load(store); assertEquals(1, cloned.draft().nodes().size()); assertEquals(1, cloned.draft().metadata().dependencies().size());
        assertArrayEquals(saved, fields(files).get(SAVED)); assertFalse(cloned.canUndo());
        store.change(player, state, ProgramPlayerStore.Edit.simple(ProgramPlayerStore.Action.SAVE), (value, problem) -> {
            assertNull(problem); assertNotNull(value.message()); assertFalse(value.saved());
        }); callback(); assertArrayEquals(saved, fields(files).get(SAVED));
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
        var edited = new AtomicReference<ProgramPlayerStore.State>();
        store.edit(player, new ProgramDraftEdit("sense_resource", Map.of("field", "resource_south"), List.of(), false), success(edited)); callback();
        state = change(store, edited.get(), ProgramPlayerStore.Action.PREVIEW).state();
        store.change(player, state, ProgramPlayerStore.Edit.simple(ProgramPlayerStore.Action.SAVE), success(new AtomicReference<>()));
        var failure = new AtomicReference<RuntimeException>(); store.export(player, service, export, (value, problem) -> failure.set(problem)); callback(); callback();
        assertTrue(failure.get().getMessage().contains("发生变化")); assertFalse(Files.exists(directory.resolve("design-exports")));
        export = prepareExport(store, service); var result = new AtomicReference<DesignExportStore.Exported>();
        store.export(player, service, export, success(result)); callback();
        var document = (Program) codec.load(Files.readString(directory.resolve("design-exports").resolve(result.get().fileName())));
        assertEquals("resource_south", document.nodes().getFirst().parameters().get("field"));
        store.export(player, service, export, (value, problem) -> failure.set(problem)); callback(); assertTrue(failure.get().getMessage().contains("已经完成"));
    }

    @Test void exportCanRetryFilesystemRefusalWithoutChangingProgram() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files); saved(store);
        var service = new DesignExportService(new DesignExportStore(directory)); var export = prepareExport(store, service);
        byte[] before = fields(files).get(DRAFT); Files.writeString(directory.resolve("design-exports"), "blocked");
        var failure = new AtomicReference<RuntimeException>(); store.export(player, service, export, (value, problem) -> failure.set(problem)); callback();
        assertNotNull(failure.get()); assertArrayEquals(before, fields(files).get(DRAFT));
        Files.delete(directory.resolve("design-exports")); store.export(player, service, export, success(new AtomicReference<>())); callback();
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
            store.change(player, initial, ProgramPlayerStore.Edit.simple(ProgramPlayerStore.Action.PARAMETER), (value, problem) -> failure.set(problem));
            nanos.addAndGet(PlayerRequestGate.MAX_QUEUE_NANOS); release.countDown(); callback(); callback();
            assertEquals(PlayerStorageWorker.expired("行为图"), failure.get().getMessage());
            store.load(player, false, (value, problem) -> fail("Old callback published")); var old = take();
            Player fresh = player(); store.connected(fresh); store.disconnected(player); old.run();
            var result = new AtomicReference<ProgramPlayerStore.State>(); store.load(fresh, false, success(result)); callback(); assertEquals(0, result.get().parameterChoice());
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

    @Test void uncertainCommitFencesResetAndOtherDomains() throws Exception {
        var ordinary = new PlayerStateFileStore(directory); var seed = store(ordinary); load(seed); assertTrue(seed.close());
        var files = new PlayerStateFileStore(directory, (source, target) -> { move(source, target); throw new IOException("after move"); });
        var store = store(files); var initial = load(store); var failure = new AtomicReference<RuntimeException>();
        store.change(player, initial, ProgramPlayerStore.Edit.simple(ProgramPlayerStore.Action.PARAMETER), (value, problem) -> failure.set(problem)); callback();
        assertInstanceOf(PlayerStateFileStore.CommitUncertainException.class, failure.get().getCause());
        assertEquals(1, ProgramEditorSession.resume(OWNER, fields(ordinary).get(DRAFT), codec).parameterChoice());
        store.load(player, true, (value, problem) -> failure.set(problem)); callback(); assertInstanceOf(PlayerStateFileStore.CommitUncertainException.class, failure.get().getCause());
        assertThrows(PlayerStateFileStore.CommitUncertainException.class, () -> files.load(OWNER, "laboratory"));
    }

    private ProgramPlayerStore store(PlayerStateFileStore files) {
        var store = new ProgramPlayerStore("stargenesis", files, (player, work, retired) -> { callbacks.add(work); return true; },
                (message, failure) -> fail(message, failure), nanos::get);
        stores.add(store); store.connected(player); return store;
    }
    private ProgramPlayerStore.State load(ProgramPlayerStore store) throws Exception {
        var result = new AtomicReference<ProgramPlayerStore.State>(); store.load(player, false, success(result)); callback(); return result.get();
    }
    private ProgramPlayerStore.Change change(ProgramPlayerStore store, ProgramPlayerStore.State state, ProgramPlayerStore.Action action) throws Exception {
        var result = new AtomicReference<ProgramPlayerStore.Change>(); store.change(player, state, ProgramPlayerStore.Edit.simple(action), success(result)); callback(); return result.get();
    }
    private ProgramPlayerStore.State saved(ProgramPlayerStore store) throws Exception {
        return change(store, change(store, load(store), ProgramPlayerStore.Action.PREVIEW).state(), ProgramPlayerStore.Action.SAVE).state();
    }
    private Map<String, byte[]> fields(PlayerStateFileStore files) throws IOException { return files.load(OWNER, "program").orElseThrow(); }
    private byte[] savedProgram(UUID owner) {
        var editor = ProgramEditorSession.create(owner); editor.preview(); return editor.save(codec).getBytes(StandardCharsets.UTF_8);
    }
    @Test void rejectedCloneDoesNotInitializePersonalState() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files);
        for (var permissions : List.of(new DesignPermissions(false, true, Set.of()), new DesignPermissions(true, false, Set.of()))) {
            var fixture = cloneFixture(permissions); var failure = new AtomicReference<RuntimeException>();
            store.prepareClone(player, fixture.service, fixture.hash, (value, problem) -> { assertNull(value); failure.set(problem); });
            callback(); assertInstanceOf(SecurityException.class, failure.get());
            assertTrue(files.load(OWNER, "program").isEmpty(), "Denied clone created a personal record");
        }
    }

    @Test void revokedCloneDoesNotMigrateLegacyUntilAuthorizedRetry() throws Exception {
        byte[] original = ProgramEditorSession.create(OWNER).encodeCheckpoint(codec); legacy.put(DRAFT, original);
        var files = new PlayerStateFileStore(directory); var store = store(files); var fixture = cloneFixture();
        fixture.trust.revoke(AUTHOR); var failure = new AtomicReference<RuntimeException>();
        store.prepareClone(player, fixture.service, fixture.hash, (value, problem) -> { assertNull(value); failure.set(problem); });
        callback(); assertInstanceOf(SecurityException.class, failure.get());
        assertTrue(files.load(OWNER, "program").isEmpty());
        fixture.trust.trust(AUTHOR, fixture.publicKey); assertNotNull(prepareClone(store, fixture));
        assertArrayEquals(original, fields(files).get(DRAFT));
    }

    private CloneFixture cloneFixture() throws Exception {
        return cloneFixture(new DesignPermissions(true, true, Set.of()));
    }
    private CloneFixture cloneFixture(DesignPermissions permissions) throws Exception {
        var key = DesignExchange.newSigningKey(); var trust = new DesignSigningTrustFileStore(directory); trust.trust(AUTHOR, key.getPublic().getEncoded());
        var meta = new DesignMetadata(new DesignId("author:sample"), 1, "1.0.0", AUTHOR, "test", List.of(), "", permissions);
        var source = new Program(meta, List.of(new Program.Node("wait", Program.Operation.WAIT, Program.ValueType.NONE, Program.ValueType.NONE, Map.of())), List.of(), 64);
        var exchange = new DesignExchange(codec); var archive = new SignedDesignArchiveStore(directory, exchange);
        String hash = archive.importSigned(exchange.sign(codec.writeEdited(source, AUTHOR), key).encode(), trust).artifactHash();
        return new CloneFixture(new DesignCloneService(archive, trust, 64), hash, trust, key.getPublic().getEncoded());
    }
    private ProgramPlayerStore.Clone prepareClone(ProgramPlayerStore store, CloneFixture fixture) throws Exception {
        var result = new AtomicReference<ProgramPlayerStore.Clone>(); store.prepareClone(player, fixture.service, fixture.hash, success(result)); callback(); return result.get();
    }
    private ProgramPlayerStore.Export prepareExport(ProgramPlayerStore store, DesignExportService service) throws Exception {
        var result = new AtomicReference<ProgramPlayerStore.Export>();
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
