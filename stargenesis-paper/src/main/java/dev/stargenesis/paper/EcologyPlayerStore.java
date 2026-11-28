package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.sim.EcologyCheckpointCodec;
import dev.stargenesis.sim.EcologySettings;
import dev.stargenesis.sim.EcologySnapshot;
import dev.stargenesis.sim.MatterReactionNetwork;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Serial owner of personal ecology computation and persistence. Menus receive immutable committed views. */
final class EcologyPlayerStore {
    static final String BUSY = PlayerStorageWorker.busy("生态");
    private static final int MAX_CHECKPOINT = EcologyCheckpointCodec.MAX_ENCODED_BYTES;
    private static final String CURRENT = "ecosystem-checkpoint-v4";
    private final PlayerStateStore stateStore;
    private final PlayerStorageWorker worker;
    private final PlayerMenuRequests menus;
    private final PlayerCallbacks callbacks;
    private final Map<UUID, Connection> connections = new ConcurrentHashMap<>();

    EcologyPlayerStore(JavaPlugin plugin, PlayerStateFileStore files, PlayerMenuRequests menus) {
        this(plugin.getName().toLowerCase(java.util.Locale.ROOT), files,
                (player, work, retired) -> player.getScheduler().execute(plugin, work, retired, 1L),
                (message, failure) -> plugin.getLogger().log(java.util.logging.Level.WARNING, message, failure),
                System::nanoTime, menus);
    }

    EcologyPlayerStore(String namespace, PlayerStateFileStore files, PlayerCallbacks callbacks,
                       BiConsumer<String, Throwable> warning, LongSupplier nanos) {
        this(namespace, files, callbacks, warning, nanos, new PlayerMenuRequests());
    }

    EcologyPlayerStore(String namespace, PlayerStateFileStore files, PlayerCallbacks callbacks,
                       BiConsumer<String, Throwable> warning, LongSupplier nanos, PlayerMenuRequests menus) {
        this.menus = java.util.Objects.requireNonNull(menus);
        NamespacedKey[] keys = java.util.stream.IntStream.iterate(4, version -> version >= 1, version -> version - 1)
                .mapToObj(version -> new NamespacedKey(namespace, "ecosystem-checkpoint-v" + version)).toArray(NamespacedKey[]::new);
        stateStore = new PlayerStateStore(files, "ecology", keys);
        this.callbacks = callbacks;
        worker = new PlayerStorageWorker("ecology-player", "生态", warning, nanos);
    }

    void connected(Player player) {
        Connection previous = connections.put(player.getUniqueId(), new Connection(player));
        if (previous != null) { previous.active.set(false); menus.cancel(previous.player); }
    }

    void disconnected(Player player) {
        connections.computeIfPresent(player.getUniqueId(), (id, connection) -> {
            if (connection.player != player) return connection;
            connection.active.set(false); menus.cancel(player);
            return null;
        });
    }

    void load(Player player, boolean reset, BiConsumer<State, RuntimeException> result) {
        submit(player, 0, snapshot -> () -> {
            Map<String, byte[]> fields = stateStore.get(snapshot);
            EcologySession session = session(snapshot.owner(), fields, reset);
            State state = state(snapshot.owner(), session);
            persist(snapshot, fields, state);
            return state;
        }, result);
    }

    void step(Player player, State expected, BiConsumer<Change, RuntimeException> result) {
        change(player, expected, session -> {
            var step = session.step(expected.owner);
            return step.terminal() ? "生态步 " + step.tick() + " 已结束：" + step.terminalReason() : null;
        }, result);
    }

    void editGenome(Player player, State expected, long organism, int trait, int direction,
                    BiConsumer<Change, RuntimeException> result) {
        change(player, expected, session -> { session.editGenome(expected.owner, organism, trait, direction); return null; }, result);
    }

    void addRecipe(Player player, State expected, List<EcologyRecipeDraft.Ingredient> input,
                   List<EcologyRecipeDraft.Ingredient> output, int maxFirings, BiConsumer<Change, RuntimeException> result) {
        // Draft terms can contain empty slots; capture values before leaving the player thread.
        List<EcologyRecipeDraft.Ingredient> inputs = Collections.unmodifiableList(new ArrayList<>(input));
        List<EcologyRecipeDraft.Ingredient> outputs = Collections.unmodifiableList(new ArrayList<>(output));
        change(player, expected, session -> {
            var settings = session.settings(expected.owner);
            DesignId id = java.util.stream.IntStream.rangeClosed(1, MatterReactionNetwork.MAX_REACTIONS)
                    .mapToObj(index -> new DesignId("player:recipe-" + (index < 10 ? "0" : "") + index))
                    .filter(candidate -> settings.matterReactions().stream().noneMatch(reaction -> reaction.id().equals(candidate)))
                    .findFirst().orElseThrow(() -> new IllegalStateException("反应网络已达到上限。"));
            session.addReaction(expected.owner, EcologyRecipeDraft.build(id, settings.reactionSpecies(), inputs, outputs, maxFirings));
            return "已保存配方 " + id.value();
        }, result);
    }

    void removeRecipe(Player player, State expected, DesignId selected, BiConsumer<Change, RuntimeException> result) {
        change(player, expected, session -> {
            session.removeReaction(expected.owner, selected);
            return "已删除配方 " + selected.value();
        }, result);
    }

    private void change(Player player, State expected, Function<EcologySession, String> operation,
                        BiConsumer<Change, RuntimeException> result) {
        if (!player.getUniqueId().equals(expected.owner)) throw new IllegalArgumentException("Ecology view belongs to another player");
        submit(player, expected.encoded.length, snapshot -> () -> {
            Map<String, byte[]> fields = stateStore.get(snapshot);
            EcologySession session = session(snapshot.owner(), fields, false);
            byte[] current = session.encodeCheckpoint(snapshot.owner());
            boolean matched = Arrays.equals(current, expected.encoded);
            String message = matched ? operation.apply(session) : "生态状态已变化，界面已刷新，请重新选择。";
            State updated = state(snapshot.owner(), session);
            persist(snapshot, fields, updated);
            return new Change(updated, matched, message);
        }, result);
    }

    private EcologySession session(UUID owner, Map<String, byte[]> fields, boolean reset) {
        if (reset) return EcologySession.start(owner);
        byte[] encoded = null;
        for (int version = 4; version >= 1 && encoded == null; version--) encoded = fields.get("ecosystem-checkpoint-v" + version);
        if (encoded == null) return EcologySession.start(owner);
        try { return EcologySession.resume(owner, encoded); }
        catch (IllegalArgumentException invalid) {
            throw new IllegalStateException("生态实验存档无效。使用 /genesis ecosystem reset 创建新生态。", invalid);
        }
    }

    private static State state(UUID owner, EcologySession session) {
        return new State(owner, session.encodeCheckpoint(owner), session.snapshot(owner), session.settings(owner));
    }

    private void persist(PlayerStateStore.Snapshot snapshot, Map<String, byte[]> fields, State state) {
        if (Arrays.equals(fields.get(CURRENT), state.encoded)) return;
        Map<String, byte[]> saved = new HashMap<>(fields);
        saved.put(CURRENT, state.encoded);
        stateStore.set(snapshot, saved);
    }

    private <T> void submit(Player player, int retainedBytes,
                           Function<PlayerStateStore.Snapshot, Supplier<T>> operation, BiConsumer<T, RuntimeException> result) {
        Connection connection = connections.get(player.getUniqueId());
        if (connection == null || connection.player != player || !connection.active.get()) return;
        if (!worker.submit(player.getUniqueId(), connection.active::get, 4 * MAX_CHECKPOINT + retainedBytes, () -> {
            var snapshot = stateStore.capture(player, MAX_CHECKPOINT);
            return new PlayerStorageWorker.Prepared<>(snapshot.bytes() + retainedBytes, operation.apply(snapshot));
        }, (work, retired) -> callbacks.execute(player, work, retired),
                value -> result.accept(value, null), failure -> result.accept(null, failure), () -> { }))
            result.accept(null, new IllegalStateException(BUSY));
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

    static final class State {
        private final UUID owner;
        private final byte[] encoded;
        private final EcologySnapshot snapshot;
        private final EcologySettings settings;
        private State(UUID owner, byte[] encoded, EcologySnapshot snapshot, EcologySettings settings) {
            this.owner = owner; this.encoded = encoded; this.snapshot = snapshot; this.settings = settings;
        }
        EcologySnapshot snapshot() { return snapshot; }
        EcologySettings settings() { return settings; }
    }

    record Change(State state, boolean applied, String message) { }

    private static final class Connection {
        final Player player;
        final AtomicBoolean active = new AtomicBoolean(true);
        Connection(Player player) { this.player = player; }
    }

    @FunctionalInterface interface PlayerCallbacks { boolean execute(Player player, Runnable work, Runnable retired); }
}
