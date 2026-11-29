package dev.stargenesis.paper;

import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.sim.ProtocolMailboxHub;
import dev.stargenesis.sim.ProtocolMessage;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class ProtocolLocalDeliveryTest {
    private static final UUID OWNER = new UUID(0, 1), SENDER = new UUID(0, 2), SESSION = new UUID(0, 3);
    private static final String PROTOCOL = ProtocolChipState.STARTER_PROTOCOL_ID;
    private static final NamespacedKey CHIP = new NamespacedKey("stargenesis", "protocol-chips-v1");
    private static final NamespacedKey INBOX = new NamespacedKey("stargenesis", "protocol-inbox-v1");
    @TempDir Path directory;
    private final Thread playerThread = Thread.currentThread();
    private final AtomicLong nanos = new AtomicLong();
    private final BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
    private final BlockingQueue<Outcome> outcomes = new LinkedBlockingQueue<>();
    private final List<ProtocolPlayerStore> stores = new ArrayList<>();
    private final Player player = player();

    @AfterEach void close() { stores.forEach(store -> assertTrue(store.close())); }

    @Test void committedDeliverySettlesAfterDisconnectAndClearCannotResurrectIt() throws Exception {
        var ordinary = new PlayerStateFileStore(directory);
        save(ordinary, ProtocolInboxCheckpoint.empty(OWNER));
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var moved = new AtomicBoolean();
        var files = new PlayerStateFileStore(directory, (temporary, target) -> {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            moved.set(true);
        }, path -> {
            if (moved.getAndSet(false)) { entered.countDown(); await(release); }
            PlayerStateFileStore.forceDirectory(path);
        });
        var store = store(files);
        var sender = new AgentId(SENDER); var recipient = new AgentId(OWNER);
        var queue = new ProtocolMailboxHub(Set.of(sender, recipient), Map.of(sender, Set.of(PROTOCOL), recipient, Set.of(PROTOCOL)));
        var message = queue.send(sender, recipient, PROTOCOL, "payload", 100).message();
        var entry = new ProtocolInboxEntry(message, "Sender", SESSION);
        try {
            append(store, player, List.of(entry));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(outcomes.isEmpty(), "Success must wait for the final directory barrier");
            store.disconnected(player);
            Player current = player(); store.connected(current); store.disconnected(player);
            release.countDown();
            Outcome result = outcome();
            assertFalse(result.abandoned(), "A committed message lost its queue acknowledgement on disconnect");
            assertNull(result.failure()); assertEquals(List.of(entry), result.state().entries());
            queue.acknowledgePersisted(recipient, List.of(message));
            store.changeInbox(current, ProtocolInboxCheckpoint::clearMessages, this::completed, this::abandoned);
            assertTrue(outcome().state().entries().isEmpty());
            assertTrue(queue.pendingMessages(recipient).isEmpty(), "Cleared delivery must not remain queued for replay");
            assertTrue(read(ordinary).entries().isEmpty());
            assertTrue(store.isConnected(current)); assertTrue(outcomes.isEmpty()); assertTrue(callbacks.isEmpty());
        } finally { release.countDown(); }
    }

    @Test void deliveryCompletionDoesNotRequireAnAvailablePlayerSchedulerOrHoldItsPermits() throws Exception {
        var files = new PlayerStateFileStore(directory);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var store = store(files, (owner, work, retired) -> { attempts.incrementAndGet(); retired.run(); return false; });
        for (int sequence = 0; sequence < 12; sequence++) {
            append(store, player, List.of(entry(sequence)));
            Outcome result = outcome();
            assertFalse(result.abandoned()); assertNull(result.failure());
            assertEquals(sequence + 1, result.state().entries().size());
            nanos.addAndGet(PlayerRequestGate.TOKEN_NANOS);
        }
        assertEquals(0, attempts.get()); assertEquals(12, read(files).entries().size());
        assertTrue(outcomes.isEmpty());
    }

    @Test void disconnectedQueuedDeliveryDoesNotStartStorageAndIsAbandonedOnce() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var ordinary = new PlayerStateFileStore(directory); save(ordinary, ProtocolInboxCheckpoint.empty(OWNER));
        byte[] before = Files.readAllBytes(ordinary.path(OWNER, "protocol-inbox"));
        var files = new PlayerStateFileStore(directory, (temporary, target) -> fail("Disconnected delivery wrote a file"), path -> {
            if (path.getFileName().toString().equals(OWNER.toString())) { entered.countDown(); await(release); }
            PlayerStateFileStore.forceDirectory(path);
        });
        var store = store(files);
        try {
            store.loadInbox(player, (state, failure) -> { });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            append(store, player, List.of(entry(1)));
            store.disconnected(player); release.countDown();
            assertTrue(outcome().abandoned());
            assertTrue(store.close()); callbacks.forEach(Runnable::run);
            assertTrue(outcomes.isEmpty());
            assertArrayEquals(before, Files.readAllBytes(ordinary.path(OWNER, "protocol-inbox")));
        } finally { release.countDown(); }
    }

    @Test void expiredQueuedDeliveryReportsFailureWithoutWritingAndCanRetry() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var block = new AtomicBoolean(true);
        var ordinary = new PlayerStateFileStore(directory); save(ordinary, ProtocolInboxCheckpoint.empty(OWNER));
        byte[] before = Files.readAllBytes(ordinary.path(OWNER, "protocol-inbox"));
        var files = new PlayerStateFileStore(directory, (temporary, target) ->
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING), path -> {
            if (path.getFileName().toString().equals(OWNER.toString()) && block.getAndSet(false)) {
                entered.countDown(); await(release);
            }
            PlayerStateFileStore.forceDirectory(path);
        });
        var store = store(files);
        try {
            store.loadInbox(player, (state, failure) -> { });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            append(store, player, List.of(entry(1)));
            nanos.set(TimeUnit.SECONDS.toNanos(31)); release.countDown();
            Outcome result = outcome();
            assertFalse(result.abandoned()); assertNull(result.state());
            assertEquals(ProtocolPlayerStore.EXPIRED, result.failure().getMessage());
            assertArrayEquals(before, Files.readAllBytes(ordinary.path(OWNER, "protocol-inbox")));
            append(store, player, List.of(entry(1)));
            assertEquals(List.of(entry(1)), outcome().state().entries());
        } finally { release.countDown(); }
    }

    @Test void uncertainCommitAfterDisconnectCannotPublishSuccessOrBypassTheStorageFence() throws Exception {
        var ordinary = new PlayerStateFileStore(directory); save(ordinary, ProtocolInboxCheckpoint.empty(OWNER));
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var moved = new AtomicBoolean();
        var files = new PlayerStateFileStore(directory, (temporary, target) -> {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); moved.set(true);
        }, path -> {
            if (moved.get()) { entered.countDown(); await(release); throw new IOException("Uncertain final barrier"); }
            PlayerStateFileStore.forceDirectory(path);
        });
        var store = store(files);
        try {
            append(store, player, List.of(entry(1)));
            assertTrue(entered.await(5, TimeUnit.SECONDS)); assertTrue(outcomes.isEmpty());
            store.disconnected(player); release.countDown();
            Outcome result = outcome();
            assertFalse(result.abandoned()); assertNull(result.state());
            assertInstanceOf(PlayerStateStore.UnavailableException.class, result.failure());
            Player current = player(); store.connected(current);
            append(store, current, List.of(entry(2)));
            assertInstanceOf(PlayerStateStore.UnavailableException.class, outcome().failure());
            assertEquals(List.of(entry(1)), read(ordinary).entries());
        } finally { release.countDown(); }
    }

    @Test void shutdownStillAbandonsAnAdmittedDeliveryOnlyOnceWhileItsCommitFinishes() throws Exception {
        var ordinary = new PlayerStateFileStore(directory); save(ordinary, ProtocolInboxCheckpoint.empty(OWNER));
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var files = new PlayerStateFileStore(directory, (temporary, target) -> {
            entered.countDown(); await(release);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        });
        var store = store(files);
        var closed = new AtomicBoolean(); Thread closer = null;
        try {
            append(store, player, List.of(entry(1)));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            store.disconnected(player); // Entity-owned bookkeeping precedes worker shutdown.
            closer = Thread.ofPlatform().start(() -> closed.set(store.close()));
            assertTrue(outcome().abandoned()); release.countDown(); closer.join(5_000);
            assertFalse(closer.isAlive()); assertTrue(closed.get());
            callbacks.forEach(Runnable::run); assertTrue(outcomes.isEmpty());
            assertEquals(List.of(entry(1)), read(ordinary).entries());
        } finally { release.countDown(); if (closer != null) closer.join(5_000); }
    }

    private ProtocolPlayerStore store(PlayerStateFileStore files) {
        return store(files, (owner, work, retired) -> { callbacks.add(work); return true; });
    }
    private ProtocolPlayerStore store(PlayerStateFileStore files, ProtocolPlayerStore.PlayerCallbacks scheduler) {
        var store = new ProtocolPlayerStore(CHIP, INBOX, files, scheduler,
                (message, failure) -> fail(message, failure), nanos::get, () -> 1_000);
        stores.add(store); store.connected(player); return store;
    }
    private void append(ProtocolPlayerStore store, Player owner, List<ProtocolInboxEntry> entries) {
        store.append(owner, entries, this::completed, this::abandoned);
    }
    private void completed(ProtocolInboxCheckpoint state, RuntimeException failure) { outcomes.add(new Outcome(state, failure, false)); }
    private void abandoned() { outcomes.add(new Outcome(null, null, true)); }
    private Outcome outcome() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Outcome result = outcomes.poll(); if (result != null) return result;
            Runnable callback = callbacks.poll(10, TimeUnit.MILLISECONDS); if (callback != null) callback.run();
        }
        return fail("Delivery did not settle");
    }
    private Player player() {
        var pdc = (PersistentDataContainer) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {PersistentDataContainer.class},
                (proxy, method, args) -> { assertSame(playerThread, Thread.currentThread()); return null; });
        return (Player) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Player.class}, (proxy, method, args) -> {
            assertSame(playerThread, Thread.currentThread(), "Bukkit accessed from worker");
            return switch (method.getName()) {
                case "getUniqueId" -> OWNER;
                case "getPersistentDataContainer" -> pdc;
                default -> throw new AssertionError("Unexpected player method " + method.getName());
            };
        });
    }
    private ProtocolInboxEntry entry(long sequence) {
        return new ProtocolInboxEntry(new ProtocolMessage(sequence, 0, 100, new AgentId(SENDER), new AgentId(OWNER), PROTOCOL, "payload"), "Sender", SESSION);
    }
    private void save(PlayerStateFileStore files, ProtocolInboxCheckpoint state) throws IOException {
        files.save(OWNER, "protocol-inbox", Map.of(INBOX.getKey(), ProtocolInboxCheckpointCodec.encode(state)));
    }
    private ProtocolInboxCheckpoint read(PlayerStateFileStore files) throws IOException {
        return ProtocolInboxCheckpointCodec.decode(files.load(OWNER, "protocol-inbox").orElseThrow().get(INBOX.getKey()), OWNER);
    }
    private static void await(CountDownLatch latch) throws IOException {
        try { if (!latch.await(10, TimeUnit.SECONDS)) throw new IOException("Latch timeout"); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IOException(failure); }
    }
    private record Outcome(ProtocolInboxCheckpoint state, RuntimeException failure, boolean abandoned) { }
}
