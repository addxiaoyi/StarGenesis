package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignId;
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
class EcologyPlayerStoreTest {
    private static final UUID OWNER = new UUID(0, 91);
    private static final String KEY = "ecosystem-checkpoint-v4";
    @TempDir Path directory;
    private final Thread playerThread = Thread.currentThread();
    private final BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
    private final Map<String, byte[]> legacy = new HashMap<>();
    private final List<EcologyPlayerStore> stores = new ArrayList<>();
    private final AtomicLong nanos = new AtomicLong();
    private final Player player = player();

    @AfterEach void close() { stores.forEach(store -> assertTrue(store.close())); }

    @Test void slowLegacyImportUsesCapturedBytesAndPublishesOnlyAfterCommit() throws Exception {
        byte[] original = EcologySession.start(OWNER).encodeCheckpoint(OWNER); legacy.put(KEY, original.clone());
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var files = new PlayerStateFileStore(directory, (temporary, target) -> {
            assertEquals("StarGenesis-ecology-player-storage", Thread.currentThread().getName());
            entered.countDown(); await(release); move(temporary, target);
        });
        var store = store(files); var result = new AtomicReference<EcologyPlayerStore.State>();
        try {
            store.load(player, false, success(result));
            assertTrue(entered.await(5, TimeUnit.SECONDS)); legacy.get(KEY)[0] = 0;
            assertTrue(callbacks.isEmpty()); release.countDown(); callback();
            assertArrayEquals(original, saved(files)); assertEquals(0, result.get().snapshot().tick());
            assertThrows(UnsupportedOperationException.class, () -> result.get().snapshot().organisms().clear());
        } finally { release.countDown(); }
    }

    @Test void staleStepOrGeneEditRefreshesWithoutOverwritingNewCommit() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files); var initial = load(store);
        var first = new AtomicReference<EcologyPlayerStore.Change>(); var second = new AtomicReference<EcologyPlayerStore.Change>();
        store.step(player, initial, success(first));
        store.editGenome(player, initial, initial.snapshot().organisms().getFirst().id(), 0, 1, success(second));
        callback(); callback();
        assertTrue(first.get().applied()); assertFalse(second.get().applied());
        assertEquals(first.get().state().snapshot(), second.get().state().snapshot());
        assertEquals(1, EcologySession.resume(OWNER, saved(files)).snapshot(OWNER).tick());
        assertEquals(0, initial.snapshot().tick());
    }

    @Test void failedWriteKeepsExpectedStateAndCanRetryExactlyOneStep() throws Exception {
        var deny = new AtomicBoolean();
        var files = new PlayerStateFileStore(directory, this::move, path -> {
            if (deny.get()) throw new IOException("directory unavailable");
            PlayerStateFileStore.forceDirectory(path);
        });
        var store = store(files); var initial = load(store); byte[] before = saved(files);
        deny.set(true); var failure = new AtomicReference<RuntimeException>();
        store.step(player, initial, (state, problem) -> failure.set(problem)); callback();
        assertInstanceOf(PlayerStateStore.UnavailableException.class, failure.get());
        deny.set(false); assertArrayEquals(before, saved(files));
        var result = new AtomicReference<EcologyPlayerStore.Change>(); store.step(player, initial, success(result)); callback();
        assertEquals(1, result.get().state().snapshot().tick()); assertEquals(0, initial.snapshot().tick());
    }

    @Test void currentFieldWinsAndRepeatedLoadAndBoundaryEditDoNotWrite() throws Exception {
        var ordinary = new PlayerStateFileStore(directory); var session = EcologySession.start(OWNER);
        long organism = session.snapshot(OWNER).organisms().getFirst().id(); session.editGenome(OWNER, organism, 0, 1);
        ordinary.save(OWNER, "ecology", Map.of(KEY, session.encodeCheckpoint(OWNER), "ecosystem-checkpoint-v1", new byte[] {0}));
        var reads = new AtomicInteger();
        var files = new PlayerStateFileStore(directory, (temporary, target) -> fail("Unchanged data was written"), path -> {
            if (path.getFileName().toString().equals(OWNER.toString())) reads.incrementAndGet();
            PlayerStateFileStore.forceDirectory(path);
        });
        var store = store(files); var initial = load(store); assertEquals(1, reads.get());
        var result = new AtomicReference<EcologyPlayerStore.Change>();
        store.editGenome(player, initial, organism, 0, 1, success(result)); callback();
        assertEquals(initial.snapshot(), result.get().state().snapshot()); assertEquals(2, reads.get());
    }

    @Test void malformedCurrentDoesNotFallBackAndOnlyExplicitResetRepairsIt() throws Exception {
        var files = new PlayerStateFileStore(directory);
        files.save(OWNER, "ecology", Map.of(KEY, new byte[] {0}, "ecosystem-checkpoint-v3", EcologySession.start(OWNER).encodeCheckpoint(OWNER)));
        var store = store(files); var failure = new AtomicReference<RuntimeException>();
        store.load(player, false, (state, problem) -> failure.set(problem)); callback();
        assertTrue(failure.get().getMessage().contains("生态实验存档无效")); assertArrayEquals(new byte[] {0}, saved(files));
        var result = new AtomicReference<EcologyPlayerStore.State>(); store.load(player, true, success(result)); callback();
        assertEquals(0, EcologySession.resume(OWNER, saved(files)).snapshot(OWNER).tick());
        Files.write(files.path(OWNER, "ecology"), new byte[] {0}); failure.set(null);
        store.load(player, true, (state, problem) -> failure.set(problem)); callback();
        assertInstanceOf(PlayerStateStore.UnavailableException.class, failure.get());
    }

    @Test void recipesUseCapturedDraftAndStaleRemovalDoesNotOverwriteLatestStep() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files); var initial = load(store);
        var input = new ArrayList<>(List.of(new EcologyRecipeDraft.Ingredient(new DesignId("ecology:biomass"), 1)));
        var output = new ArrayList<>(List.of(new EcologyRecipeDraft.Ingredient(new DesignId("ecology:nutrient"), 2)));
        var added = new AtomicReference<EcologyPlayerStore.Change>();
        store.addRecipe(player, initial, input, output, 16, success(added)); input.clear(); output.clear(); callback();
        assertEquals(1, added.get().state().settings().matterReactions().size());
        var step = new AtomicReference<EcologyPlayerStore.Change>(); var removed = new AtomicReference<EcologyPlayerStore.Change>();
        store.step(player, added.get().state(), success(step));
        store.removeRecipe(player, added.get().state(), new DesignId("player:recipe-01"), success(removed));
        callback(); callback(); assertFalse(removed.get().applied());
        assertEquals(1, removed.get().state().settings().matterReactions().size());
        store.removeRecipe(player, removed.get().state(), new DesignId("player:recipe-01"), success(removed)); callback();
        assertTrue(removed.get().state().settings().matterReactions().isEmpty()); assertEquals(1, removed.get().state().snapshot().tick());
    }

    @Test void queuedExpiryAndDisconnectDoNotApplyLateMutations() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var slow = new AtomicBoolean();
        var files = new PlayerStateFileStore(directory, this::move, path -> {
            if (slow.compareAndSet(true, false)) { entered.countDown(); await(release); }
            PlayerStateFileStore.forceDirectory(path);
        });
        var store = store(files); var initial = load(store); var failure = new AtomicReference<RuntimeException>();
        try {
            slow.set(true); store.load(player, false, success(new AtomicReference<>())); assertTrue(entered.await(5, TimeUnit.SECONDS));
            store.step(player, initial, (state, problem) -> failure.set(problem)); nanos.set(PlayerRequestGate.MAX_QUEUE_NANOS);
            release.countDown(); callback(); callback(); assertEquals(PlayerStorageWorker.expired("生态"), failure.get().getMessage());
            assertEquals(0, EcologySession.resume(OWNER, saved(files)).snapshot(OWNER).tick());
            store.load(player, true, (state, problem) -> fail("Old connection published"));
            store.disconnected(player); assertTrue(store.close()); callbacks.forEach(Runnable::run);
        } finally { release.countDown(); }
    }

    @Test void oldQuitDoesNotRetireNewConnectionAndOldCompletionCannotPublish() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files);
        store.load(player, false, (state, failure) -> fail("Old callback published"));
        Runnable old = take(); Player fresh = player(); store.connected(fresh); store.disconnected(player); old.run();
        var result = new AtomicReference<EcologyPlayerStore.State>(); store.load(fresh, false, success(result)); callback();
        assertEquals(0, result.get().snapshot().tick());
    }

    @Test void uncertainCommitFencesResetAndOtherPersonalDomainsUntilRestart() throws Exception {
        var ordinary = new PlayerStateFileStore(directory); ordinary.save(OWNER, "ecology", Map.of(KEY, EcologySession.start(OWNER).encodeCheckpoint(OWNER)));
        var files = new PlayerStateFileStore(directory, (temporary, target) -> { move(temporary, target); throw new IOException("after move"); });
        var store = store(files); var initial = load(store); var failure = new AtomicReference<RuntimeException>();
        store.step(player, initial, (state, problem) -> failure.set(problem)); callback();
        assertInstanceOf(PlayerStateFileStore.CommitUncertainException.class, failure.get().getCause());
        assertEquals(1, EcologySession.resume(OWNER, saved(ordinary)).snapshot(OWNER).tick());
        store.load(player, true, (state, problem) -> failure.set(problem)); callback();
        assertInstanceOf(PlayerStateFileStore.CommitUncertainException.class, failure.get().getCause());
        assertThrows(PlayerStateFileStore.CommitUncertainException.class, () -> files.load(OWNER, "program"));
    }

    private EcologyPlayerStore store(PlayerStateFileStore files) {
        var store = new EcologyPlayerStore("stargenesis", files, (player, work, retired) -> { callbacks.add(work); return true; },
                (message, failure) -> fail(message, failure), nanos::get);
        stores.add(store); store.connected(player); return store;
    }
    private EcologyPlayerStore.State load(EcologyPlayerStore store) throws Exception {
        var result = new AtomicReference<EcologyPlayerStore.State>(); store.load(player, false, success(result)); callback(); return result.get();
    }
    private byte[] saved(PlayerStateFileStore files) throws IOException { return files.load(OWNER, "ecology").orElseThrow().get(KEY); }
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
