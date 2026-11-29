package dev.stargenesis.paper;

import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.design.Protocol;
import dev.stargenesis.design.ProtocolPayloadCodec;
import dev.stargenesis.sim.ProtocolMessage;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.function.BooleanSupplier;

/** One serial owner for chip changes and inbox transactions, including authenticated relay receipts. */
final class ProtocolPlayerStore {
    static final String BUSY = PlayerStorageWorker.busy("协议");
    static final String EXPIRED = PlayerStorageWorker.expired("协议");
    private static final int MAX_CHIP_BYTES = 16_384;
    private final PlayerCallbacks callbacks;
    private final PlayerStorageWorker worker;
    private final PlayerMenuRequests menus;
    private final PlayerStateStore chips;
    private final NamespacedKey chipKey;
    private final ProtocolInboxStore inbox;
    private final LongSupplier millis;
    private final Map<UUID, Connection> connections = new ConcurrentHashMap<>();

    ProtocolPlayerStore(JavaPlugin plugin, PlayerStateFileStore files, PlayerMenuRequests menus) {
        this(new NamespacedKey(plugin, "protocol-chips-v1"), new NamespacedKey(plugin, "protocol-inbox-v1"), files,
                (player, work, retired) -> player.getScheduler().execute(plugin, work, retired, 1L),
                (message, failure) -> plugin.getLogger().log(java.util.logging.Level.WARNING, message, failure),
                System::nanoTime, System::currentTimeMillis, menus);
    }

    ProtocolPlayerStore(NamespacedKey chipKey, NamespacedKey inboxKey, PlayerStateFileStore files,
                        PlayerCallbacks callbacks, BiConsumer<String, Throwable> warning,
                        LongSupplier nanos, LongSupplier millis) {
        this(chipKey, inboxKey, files, callbacks, warning, nanos, millis, new PlayerMenuRequests());
    }

    ProtocolPlayerStore(NamespacedKey chipKey, NamespacedKey inboxKey, PlayerStateFileStore files,
                        PlayerCallbacks callbacks, BiConsumer<String, Throwable> warning,
                        LongSupplier nanos, LongSupplier millis, PlayerMenuRequests menus) {
        this.menus = java.util.Objects.requireNonNull(menus);
        this.callbacks = callbacks;
        this.chipKey = chipKey;
        chips = new PlayerStateStore(files, "protocol-chips", chipKey);
        inbox = new ProtocolInboxStore(inboxKey, files);
        this.millis = millis;
        worker = new PlayerStorageWorker("protocol-player", "协议", warning, nanos);
    }

    void connected(Player player) {
        Connection current = new Connection(player);
        Connection previous = connections.put(player.getUniqueId(), current);
        if (previous != null) { previous.active.set(false); menus.cancel(previous.player); }
    }

    void disconnected(Player player) {
        connections.computeIfPresent(player.getUniqueId(), (id, connection) -> {
            if (connection.player != player) return connection;
            connection.active.set(false); menus.cancel(player);
            return null;
        });
    }

    boolean isConnected(Player player) {
        Connection connection = connections.get(player.getUniqueId());
        return connection != null && connection.player == player && connection.active.get();
    }

    void loadChip(Player player, BiConsumer<ProtocolChipState, RuntimeException> result, Runnable abandoned) {
        loadChip(player, () -> true, result, abandoned);
    }

    void loadChip(Player player, BooleanSupplier admitted, BiConsumer<ProtocolChipState, RuntimeException> result, Runnable abandoned) {
        submit(player, MAX_CHIP_BYTES, () -> {
            var snapshot = chips.capture(player, MAX_CHIP_BYTES);
            return new PlayerStorageWorker.Prepared<>(snapshot.bytes(), () -> {
                if (!admitted.getAsBoolean()) throw new IllegalStateException(ProtocolPlayerStore.EXPIRED);
                return loadChip(snapshot);
            });
        }, result, abandoned);
    }

    private ProtocolChipState loadChip(PlayerStateStore.Snapshot snapshot) {
        return chips.update(snapshot, chipKey, ProtocolChipStateCodec::decode,
                state -> state == null ? ProtocolChipState.empty(snapshot.owner()) : state, ProtocolChipStateCodec::encode);
    }

    void resetChip(Player player, BiConsumer<ProtocolChipState, RuntimeException> result) {
        submit(player, MAX_CHIP_BYTES, () -> {
            var snapshot = chips.capture(player, MAX_CHIP_BYTES);
            return new PlayerStorageWorker.Prepared<>(snapshot.bytes(), () -> {
                var state = ProtocolChipState.empty(snapshot.owner());
                // Explicit repair can replace a malformed inner chip; the outer file must remain valid.
                chips.set(snapshot, chipKey, ProtocolChipStateCodec.encode(state));
                return state;
            });
        }, result, () -> { });
    }

    void changeChip(Player player, ProtocolChipState expected, UnaryOperator<ProtocolChipState> change,
                    BiConsumer<ChipChange, RuntimeException> result) {
        submit(player, MAX_CHIP_BYTES, () -> {
            var snapshot = chips.capture(player, MAX_CHIP_BYTES);
            return new PlayerStorageWorker.Prepared<>(snapshot.bytes(), () -> {
                boolean[] matched = {false};
                ProtocolChipState updated = chips.update(snapshot, chipKey, ProtocolChipStateCodec::decode, stored -> {
                        ProtocolChipState current = stored == null ? ProtocolChipState.empty(snapshot.owner()) : stored;
                        matched[0] = current.equals(expected);
                        return matched[0] ? change.apply(current) : current;
                    }, ProtocolChipStateCodec::encode);
                return new ChipChange(updated, matched[0]);
            });
        }, result, () -> { });
    }

    void loadInbox(Player player, BiConsumer<ProtocolInboxCheckpoint, RuntimeException> result) {
        submit(player, ProtocolInboxStore.MAX_LEGACY_BYTES, () -> {
            var snapshot = inbox.capture(player);
            return new PlayerStorageWorker.Prepared<>(snapshot.bytes(), () -> inbox.load(snapshot));
        }, result, () -> { });
    }

    void changeInbox(Player player, UnaryOperator<ProtocolInboxCheckpoint> change,
                     BiConsumer<ProtocolInboxCheckpoint, RuntimeException> result, Runnable abandoned) {
        submit(player, ProtocolInboxStore.MAX_LEGACY_BYTES, () -> {
            var snapshot = inbox.capture(player);
            return new PlayerStorageWorker.Prepared<>(snapshot.bytes(), () -> inbox.update(snapshot, change));
        }, result, abandoned);
    }

    /** Result belongs to the global delivery queue, not the player's UI; handlers only schedule that owner. */
    void append(Player player, List<ProtocolInboxEntry> entries,
                BiConsumer<ProtocolInboxCheckpoint, RuntimeException> result, Runnable abandoned) {
        List<ProtocolInboxEntry> captured = List.copyOf(entries);
        append(player, () -> captured, result, abandoned);
    }

    /** Admission runs on the worker after the latest inbox read and before its mutation. */
    void append(Player player, Supplier<List<ProtocolInboxEntry>> admission,
                BiConsumer<ProtocolInboxCheckpoint, RuntimeException> result, Runnable abandoned) {
        UUID actor = player.getUniqueId();
        Connection connection = connections.get(actor);
        if (connection == null || connection.player != player || !connection.active.get()) { abandoned.run(); return; }
        if (!worker.submitTransaction(actor, connection.active::get, ProtocolInboxStore.MAX_LEGACY_BYTES, () -> {
            var snapshot = inbox.capture(player);
            return new PlayerStorageWorker.Prepared<>(snapshot.bytes(), () -> inbox.update(snapshot, current -> current.append(admission.get())));
        }, value -> result.accept(value, null), failure -> result.accept(null, failure), abandoned))
            result.accept(null, new IllegalStateException(ProtocolPlayerStore.BUSY));
    }

    /** null is an indeterminate result: the source must retain its original packet for retry. */
    void receiveRelay(Player player, ProtocolRelayPacket packet, Protocol protocol, Consumer<Boolean> result) {
        receiveRelay(player, packet, protocol, () -> true, result);
    }

    void receiveRelay(Player player, ProtocolRelayPacket packet, Protocol protocol, BooleanSupplier admitted, Consumer<Boolean> result) {
        if (!player.getUniqueId().equals(packet.recipientId())) { result.accept(false); return; }
        boolean permitted = player.hasPermission("stargenesis.protocol")
                && protocol.metadata().id().value().equals(packet.protocolId());
        submit(player, MAX_CHIP_BYTES + ProtocolInboxStore.MAX_LEGACY_BYTES, () -> {
            var chip = permitted ? chips.capture(player, MAX_CHIP_BYTES) : null;
            var mailbox = inbox.capture(player);
            return new PlayerStorageWorker.Prepared<>((chip == null ? 0 : chip.bytes()) + mailbox.bytes(), () -> {
                if (!admitted.getAsBoolean()) throw new ExpiredRelay();
                if (packet.expiresAtMillis() <= millis.getAsLong()) return null;
                boolean[] accepted = {false};
                inbox.update(mailbox, current -> {
                    long now = millis.getAsLong();
                    if (packet.expiresAtMillis() <= now) throw new ExpiredRelay();
                    // A durable delivery result survives later permission/chip changes and message deletion.
                    if (current.relayReceipts().getOrDefault(packet.messageId(), 0L) > now) {
                        accepted[0] = true;
                        return current;
                    }
                    if (!permitted) return current;
                    ProtocolChipState state = loadChip(chip);
                    // Recheck after both potentially slow records have been read, before any inbox mutation.
                    now = millis.getAsLong();
                    if (packet.expiresAtMillis() <= now) throw new ExpiredRelay();
                    if (!state.equippedProtocolId().equals(packet.protocolId())) return current;
                    new ProtocolPayloadCodec().decode(protocol, packet.payload());
                    var entry = new ProtocolInboxEntry(new ProtocolMessage(packet.messageId().getLeastSignificantBits() & Long.MAX_VALUE,
                            packet.createdAtMillis(), packet.expiresAtMillis(), new AgentId(packet.senderId()),
                            new AgentId(packet.recipientId()), packet.protocolId(), packet.payload()), packet.senderName(), packet.messageId());
                    try {
                        ProtocolInboxCheckpoint updated = current.appendRelay(entry, packet.messageId(), packet.expiresAtMillis(), now);
                        accepted[0] = true;
                        return updated;
                    }
                    catch (IllegalArgumentException | IllegalStateException rejected) { throw new InboxRejectedException(rejected); }
                });
                return accepted[0];
            });
        }, (accepted, failure) -> {
            if (failure == null) result.accept(accepted);
            else if (failure instanceof PlayerStateStore.UnavailableException || failure instanceof ExpiredRelay) result.accept(null);
            else if (failure instanceof IllegalArgumentException || failure instanceof InboxRejectedException) result.accept(false);
            else result.accept(null);
        }, () -> result.accept(null));
    }

    private <T> void submit(Player player, int maximumBytes, Supplier<PlayerStorageWorker.Prepared<T>> capture,
                            BiConsumer<T, RuntimeException> result, Runnable abandoned) {
        Connection connection = connections.get(player.getUniqueId());
        if (connection == null || connection.player != player || !connection.active.get()) { abandoned.run(); return; }
        if (!worker.submit(player.getUniqueId(), connection.active::get, maximumBytes, capture,
                (work, retired) -> callbacks.execute(player, work, retired),
                value -> result.accept(value, null), failure -> result.accept(null, failure), abandoned))
            result.accept(null, new IllegalStateException(ProtocolPlayerStore.BUSY));
    }

    PlayerMenuRequests.Request beginView(Player player) {
        Connection connection = connections.get(player.getUniqueId());
        if (connection == null || connection.player != player || !connection.active.get()) return null;
        return menus.begin(player);
    }

    boolean takeView(Player player, PlayerMenuRequests.Request request) {
        Connection connection = connections.get(player.getUniqueId());
        if (connection == null || connection.player != player || !connection.active.get()) return false;
        return menus.take(player, request);
    }

    boolean currentView(Player player, PlayerMenuRequests.Request request) {
        Connection connection = connections.get(player.getUniqueId());
        return connection != null && connection.player == player && connection.active.get() && menus.current(player, request);
    }

    void cancelView(Player player) { menus.cancel(player); }

    boolean close() {
        connections.values().forEach(connection -> { connection.active.set(false); menus.cancel(connection.player); });
        connections.clear();
        return worker.close();
    }

    private static final class Connection {
        final Player player;
        final AtomicBoolean active = new AtomicBoolean(true);
        Connection(Player player) { this.player = player; }
    }

    private static final class ExpiredRelay extends IllegalStateException { }
    private static final class InboxRejectedException extends IllegalStateException {
        InboxRejectedException(RuntimeException cause) { super(cause); }
    }

    record ChipChange(ProtocolChipState state, boolean applied) { }

    @FunctionalInterface interface PlayerCallbacks {
        boolean execute(Player player, Runnable work, Runnable retired);
    }
}
