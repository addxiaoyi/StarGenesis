package dev.stargenesis.paper;

import dev.stargenesis.api.sim.SimulationBudget;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.Program;
import dev.stargenesis.design.ProgramEditorSession;
import dev.stargenesis.sim.GridWorldReplayCheckpointCodec;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataContainer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class LaboratoryPlayerStoreTest {
    private static final UUID OWNER = new UUID(0, 92);
    private static final String KEY = "laboratory-checkpoint-v1";
    private static final SimulationBudget BUDGET = SimulationBudget.defaults();
    @TempDir Path directory;
    private final Thread playerThread = Thread.currentThread();
    private final BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
    private final Map<String, byte[]> legacy = new HashMap<>();
    private final List<LaboratoryPlayerStore> stores = new ArrayList<>();
    private final AtomicLong nanos = new AtomicLong();
    private final Player player = player();

    @AfterEach void close() { stores.forEach(store -> assertTrue(store.close())); }

    @Test void legacyImportCapturesPlayerDataAndPublishesOnlyAfterBackgroundCommit() throws Exception {
        byte[] original = LaboratorySession.start(OWNER, BUDGET, 100).encodeCheckpoint(); legacy.put(KEY, original.clone());
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var files = new PlayerStateFileStore(directory, (temporary, target) -> {
            assertEquals("StarGenesis-laboratory-player-storage", Thread.currentThread().getName());
            entered.countDown(); await(release); move(temporary, target);
        });
        var store = store(files); var result = new AtomicReference<LaboratoryPlayerStore.State>();
        try {
            store.load(player, false, success(result)); assertTrue(entered.await(5, TimeUnit.SECONDS));
            legacy.get(KEY)[0] = 0; assertTrue(callbacks.isEmpty()); release.countDown(); callback();
            assertArrayEquals(original, saved(files)); assertEquals(0, result.get().snapshot().tick());
            assertThrows(UnsupportedOperationException.class, () -> result.get().snapshot().cells().clear());
        } finally { release.countDown(); }
    }

    @Test void staleActionRefreshesWithoutApplyingAgainstAChangedWorld() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files); var initial = load(store);
        var first = new AtomicReference<LaboratoryPlayerStore.Change>(); var stale = new AtomicReference<LaboratoryPlayerStore.Change>();
        store.act(player, initial, "wait", Map.of(), success(first));
        store.act(player, initial, "move", Map.of("dx", 1L, "dy", 0L), success(stale));
        callback(); callback();
        assertNotNull(first.get().step()); assertNull(stale.get().step()); assertTrue(stale.get().message().contains("状态已变化"));
        assertEquals(first.get().state().snapshot(), stale.get().state().snapshot());
        assertEquals(1, GridWorldReplayCheckpointCodec.decode(saved(files)).inputs().size());
        assertEquals(0, initial.snapshot().tick());
    }

    @Test void failedWriteRetainsViewAndRetryCommitsExactlyOneAction() throws Exception {
        var deny = new AtomicBoolean();
        var files = new PlayerStateFileStore(directory, this::move, path -> {
            if (deny.get()) throw new IOException("directory unavailable");
            PlayerStateFileStore.forceDirectory(path);
        });
        var store = store(files); var initial = load(store); byte[] before = saved(files);
        deny.set(true); var failure = new AtomicReference<RuntimeException>();
        store.act(player, initial, "wait", Map.of(), (state, problem) -> failure.set(problem)); callback();
        assertInstanceOf(PlayerStateStore.UnavailableException.class, failure.get());
        deny.set(false); assertArrayEquals(before, saved(files));
        var result = new AtomicReference<LaboratoryPlayerStore.Change>(); store.act(player, initial, "wait", Map.of(), success(result)); callback();
        assertEquals(1, result.get().state().snapshot().tick()); assertEquals(0, initial.snapshot().tick());
    }

    @Test void currentFileIgnoresBadLegacyAndRepeatedReadDoesNotWrite() throws Exception {
        var ordinary = new PlayerStateFileStore(directory);
        ordinary.save(OWNER, "laboratory", Map.of(KEY, LaboratorySession.start(OWNER, BUDGET, 100).encodeCheckpoint()));
        legacy.put(KEY, new byte[] {0}); var reads = new AtomicInteger();
        var files = new PlayerStateFileStore(directory, (temporary, target) -> fail("Unchanged read wrote"), path -> {
            if (path.getFileName().toString().equals(OWNER.toString())) reads.incrementAndGet();
            PlayerStateFileStore.forceDirectory(path);
        });
        var store = store(files); load(store); load(store); assertEquals(2, reads.get());
    }

    @Test void legacyPlainCheckpointIsMigratedOnceBeforePublishing() throws Exception {
        byte[] replay = LaboratorySession.start(OWNER, BUDGET, 100).encodeCheckpoint();
        byte[] plain = dev.stargenesis.sim.GridWorldCheckpointCodec.encode(GridWorldReplayCheckpointCodec.decode(replay).current());
        var writes = new AtomicInteger();
        var files = new PlayerStateFileStore(directory, (temporary, target) -> { writes.incrementAndGet(); move(temporary, target); });
        files.save(OWNER, "laboratory", Map.of(KEY, plain)); writes.set(0);
        var store = store(files); var state = load(store); assertEquals(1, writes.get());
        assertArrayEquals(replay, saved(files)); assertEquals(0, state.snapshot().tick());
        load(store); assertEquals(1, writes.get());
    }

    @Test void failedProgramExecutionReadsOnceAndDoesNotRewriteUnchangedReplay() throws Exception {
        var ordinary = new PlayerStateFileStore(directory); byte[] before = LaboratorySession.start(OWNER, BUDGET, 100).encodeCheckpoint();
        ordinary.save(OWNER, "laboratory", Map.of(KEY, before));
        var reads = new AtomicInteger();
        var files = new PlayerStateFileStore(directory, (temporary, target) -> fail("Failed execution wrote unchanged state"), path -> {
            if (path.getFileName().toString().equals(OWNER.toString())) reads.incrementAndGet();
            PlayerStateFileStore.forceDirectory(path);
        });
        Program starter = program(OWNER); var codec = new DesignCodec();
        Program limited = (Program) codec.load(codec.writeEdited(new Program(starter.metadata(), starter.nodes(), starter.edges(), 1), OWNER));
        var store = store(files); var result = new AtomicReference<LaboratoryPlayerStore.Run>();
        store.run(player, limited, success(result)); callback();
        assertEquals("INSTRUCTION_BUDGET_EXHAUSTED", result.get().run().execution().status());
        assertTrue(result.get().run().execution().commands().isEmpty()); assertNull(result.get().run().step());
        assertEquals(1, reads.get()); assertEquals(0, result.get().state().snapshot().tick());
        assertArrayEquals(before, saved(ordinary));
    }

    @Test void damagedInnerStateRequiresExplicitResetAndBadOuterRecordCannotReset() throws Exception {
        var files = new PlayerStateFileStore(directory); files.save(OWNER, "laboratory", Map.of(KEY, new byte[] {0}));
        var store = store(files); var failure = new AtomicReference<RuntimeException>();
        store.load(player, false, (state, problem) -> failure.set(problem)); callback();
        assertTrue(failure.get().getMessage().contains("实验室存档无效")); assertArrayEquals(new byte[] {0}, saved(files));
        store.load(player, true, success(new AtomicReference<>())); callback();
        assertEquals(0, GridWorldReplayCheckpointCodec.decode(saved(files)).current().snapshot().tick());
        Files.write(files.path(OWNER, "laboratory"), new byte[] {0});
        store.load(player, true, (state, problem) -> failure.set(problem)); callback();
        assertInstanceOf(PlayerStateStore.UnavailableException.class, failure.get());
    }

    @Test void debugUsesImmutableApplicationAndFailedCommitCanRetryWithoutSharingMutableDebugger() throws Exception {
        var deny = new AtomicBoolean();
        var files = new PlayerStateFileStore(directory, (temporary, target) -> {
            if (deny.get()) throw new java.nio.file.AtomicMoveNotSupportedException(temporary.toString(), target.toString(), "unsupported replacement");
            move(temporary, target);
        });
        var store = store(files); load(store); var debug = new AtomicReference<ProgramDebugSession>();
        store.debug(player, program(OWNER), success(debug)); callback(); debug.get().continueExecution();
        byte[] before = saved(files); var application = debug.get().prepareApplication(OWNER);
        var failure = new AtomicReference<RuntimeException>();
        // A pre-move write failure is known not to have committed and keeps the application retryable.
        deny.set(true); store.apply(player, application, (run, problem) -> failure.set(problem)); callback();
        assertInstanceOf(PlayerStateStore.UnavailableException.class, failure.get());
        deny.set(false); assertArrayEquals(before, saved(files)); assertTrue(debug.get().canApply());
        var run = new AtomicReference<LaboratoryPlayerStore.Run>(); store.apply(player, application, success(run)); callback();
        assertEquals(1, run.get().state().snapshot().tick()); assertFalse(debug.get().applied());
        store.apply(player, application, (value, problem) -> failure.set(problem)); callback();
        assertTrue(failure.get().getMessage().contains("实验室状态已变化"));
        assertEquals(1, GridWorldReplayCheckpointCodec.decode(saved(files)).inputs().size());
    }

    @Test void normalProgramRunInvalidatesOldDebugAndPermissionDenialDoesNotSuspendStore() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files); load(store);
        var debug = new AtomicReference<ProgramDebugSession>(); store.debug(player, program(OWNER), success(debug)); callback();
        debug.get().continueExecution(); var application = debug.get().prepareApplication(OWNER);
        var failure = new AtomicReference<RuntimeException>();
        store.run(player, program(new UUID(0, 93)), (run, problem) -> failure.set(problem)); callback();
        assertInstanceOf(SecurityException.class, failure.get());
        var run = new AtomicReference<LaboratoryPlayerStore.Run>(); store.run(player, program(OWNER), success(run)); callback();
        assertEquals(1, run.get().state().snapshot().tick());
        store.apply(player, application, (value, problem) -> failure.set(problem)); callback();
        assertTrue(failure.get().getMessage().contains("实验室状态已变化"));
    }

    @Test void expiryAndDisconnectSkipQueuedMutationsAndOldQuitKeepsNewConnection() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var slow = new AtomicBoolean();
        var files = new PlayerStateFileStore(directory, this::move, path -> {
            if (slow.compareAndSet(true, false)) { entered.countDown(); await(release); }
            PlayerStateFileStore.forceDirectory(path);
        });
        var store = store(files); var initial = load(store); var failure = new AtomicReference<RuntimeException>();
        try {
            slow.set(true); store.load(player, false, success(new AtomicReference<>())); assertTrue(entered.await(5, TimeUnit.SECONDS));
            store.act(player, initial, "wait", Map.of(), (state, problem) -> failure.set(problem));
            nanos.set(PlayerRequestGate.MAX_QUEUE_NANOS); release.countDown(); callback(); callback();
            assertEquals(PlayerStorageWorker.expired("实验室"), failure.get().getMessage());
            store.load(player, false, (state, problem) -> fail("Old connection published")); Runnable old = take();
            Player fresh = player(); store.connected(fresh); store.disconnected(player); old.run();
            var result = new AtomicReference<LaboratoryPlayerStore.State>(); store.load(fresh, false, success(result)); callback();
            assertEquals(0, result.get().snapshot().tick());
            store.load(fresh, true, (state, problem) -> fail("Disconnected callback published"));
            store.disconnected(fresh); assertTrue(store.close()); callbacks.forEach(Runnable::run);
        } finally { release.countDown(); }
    }

    @Test void uncertainCommitFencesResetAndOtherDomainsUntilRestart() throws Exception {
        var ordinary = new PlayerStateFileStore(directory);
        ordinary.save(OWNER, "laboratory", Map.of(KEY, LaboratorySession.start(OWNER, BUDGET, 100).encodeCheckpoint()));
        var files = new PlayerStateFileStore(directory, (temporary, target) -> { move(temporary, target); throw new IOException("after move"); });
        var store = store(files); var initial = load(store); var failure = new AtomicReference<RuntimeException>();
        store.act(player, initial, "wait", Map.of(), (state, problem) -> failure.set(problem)); callback();
        assertInstanceOf(PlayerStateFileStore.CommitUncertainException.class, failure.get().getCause());
        assertEquals(1, GridWorldReplayCheckpointCodec.decode(saved(ordinary)).current().snapshot().tick());
        store.load(player, true, (state, problem) -> failure.set(problem)); callback();
        assertInstanceOf(PlayerStateFileStore.CommitUncertainException.class, failure.get().getCause());
        assertThrows(PlayerStateFileStore.CommitUncertainException.class, () -> files.load(OWNER, "ecology"));
    }

    private LaboratoryPlayerStore store(PlayerStateFileStore files) {
        var store = new LaboratoryPlayerStore("stargenesis", BUDGET, 100, files,
                (player, work, retired) -> { callbacks.add(work); return true; }, (message, failure) -> fail(message, failure), nanos::get);
        stores.add(store); store.connected(player); return store;
    }
    private LaboratoryPlayerStore.State load(LaboratoryPlayerStore store) throws Exception {
        var result = new AtomicReference<LaboratoryPlayerStore.State>(); store.load(player, false, success(result)); callback(); return result.get();
    }
    private byte[] saved(PlayerStateFileStore files) throws IOException { return files.load(OWNER, "laboratory").orElseThrow().get(KEY); }
    private static Program program(UUID owner) {
        var editor = ProgramEditorSession.create(owner); var codec = new DesignCodec(); editor.preview();
        return (Program) codec.load(editor.save(codec));
    }
    private <T> BiConsumer<T, RuntimeException> success(AtomicReference<T> result) { return (value, failure) -> { assertNull(failure); result.set(value); }; }
    private Runnable take() throws Exception { Runnable next = callbacks.poll(5, TimeUnit.SECONDS); assertNotNull(next); return next; }
    private void callback() throws Exception { take().run(); }
    private void move(Path source, Path target) throws IOException { Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
    }
    private Player player() {
        var pdc = (PersistentDataContainer) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {PersistentDataContainer.class},
                (proxy, method, args) -> { assertSame(playerThread, Thread.currentThread()); return legacy.get(((NamespacedKey) args[0]).getKey()); });
        return (Player) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Player.class}, (proxy, method, args) -> {
            assertSame(playerThread, Thread.currentThread(), "Bukkit access escaped player thread");
            return switch (method.getName()) {
                case "getUniqueId" -> OWNER;
                case "getPersistentDataContainer" -> pdc;
                default -> throw new AssertionError("Unexpected player access: " + method.getName());
            };
        });
    }
}
