package dev.stargenesis.paper;

import dev.stargenesis.api.sim.SimulationBudget;
import dev.stargenesis.api.sim.StepResult;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.Program;
import dev.stargenesis.sim.GridWorldReplayCheckpointCodec;
import dev.stargenesis.sim.GridWorldSnapshot;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Serial owner of laboratory replay validation, simulation and persistence. */
final class LaboratoryPlayerStore {
    private static final String KEY = "laboratory-checkpoint-v1";
    private static final int MAX_CHECKPOINT = GridWorldReplayCheckpointCodec.MAX_ENCODED_BYTES;
    private final PlayerStateStore stateStore;
    private final PlayerStorageWorker worker;
    private final PlayerMenuRequests menus;
    private final PlayerCallbacks callbacks;
    private final SimulationBudget budget;
    private final long stepDurationMillis;
    private final Map<UUID, Connection> connections = new ConcurrentHashMap<>();

    LaboratoryPlayerStore(JavaPlugin plugin, SimulationBudget budget, long stepDurationMillis, PlayerStateFileStore files, PlayerMenuRequests menus) {
        this(plugin.getName().toLowerCase(java.util.Locale.ROOT), budget, stepDurationMillis, files,
                (player, work, retired) -> player.getScheduler().execute(plugin, work, retired, 1L),
                (message, failure) -> plugin.getLogger().log(java.util.logging.Level.WARNING, message, failure),
                System::nanoTime, menus);
    }

    LaboratoryPlayerStore(String namespace, SimulationBudget budget, long stepDurationMillis, PlayerStateFileStore files,
                          PlayerCallbacks callbacks, BiConsumer<String, Throwable> warning, LongSupplier nanos) {
        this(namespace, budget, stepDurationMillis, files, callbacks, warning, nanos, new PlayerMenuRequests());
    }

    LaboratoryPlayerStore(String namespace, SimulationBudget budget, long stepDurationMillis, PlayerStateFileStore files,
                          PlayerCallbacks callbacks, BiConsumer<String, Throwable> warning, LongSupplier nanos, PlayerMenuRequests menus) {
        this.menus = java.util.Objects.requireNonNull(menus);
        this.budget = budget;
        this.stepDurationMillis = stepDurationMillis;
        this.callbacks = callbacks;
        stateStore = new PlayerStateStore(files, "laboratory", new NamespacedKey(namespace, KEY));
        worker = new PlayerStorageWorker("laboratory-player", "实验室", warning, nanos);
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
            State state = state(snapshot.owner(), session(snapshot.owner(), fields, reset));
            persist(snapshot, fields, state.encoded);
            return state;
        }, result);
    }

    void act(Player player, State expected, String action, Map<String, Long> arguments,
             BiConsumer<Change, RuntimeException> result) {
        if (!player.getUniqueId().equals(expected.owner)) throw new IllegalArgumentException("Laboratory view belongs to another player");
        Map<String, Long> captured = Map.copyOf(arguments);
        submit(player, expected.encoded.length, snapshot -> () -> {
            Map<String, byte[]> fields = stateStore.get(snapshot);
            LaboratorySession session = session(snapshot.owner(), fields, false);
            byte[] current = session.encodeCheckpoint();
            if (!Arrays.equals(current, expected.encoded))
                return new Change(state(snapshot.owner(), session, current), null, "实验室状态已变化，界面已刷新，请重新选择。");
            if (session.snapshot().tick() >= budget.maxSteps())
                throw new IllegalStateException("实验步数预算已用完。使用 /genesis lab reset 开始新实验。");
            Map<String, Long> actual = action.equals("deposit")
                    ? Map.of("amount", Math.max(1, session.snapshot().agents().getFirst().inventory())) : captured;
            LaboratorySession.ActionRun run = session.actAndEncode(action, actual);
            State updated = state(snapshot.owner(), session, run.checkpoint());
            persist(snapshot, fields, updated.encoded);
            return new Change(updated, run.step(), null);
        }, result);
    }

    void run(Player player, Program program, BiConsumer<Run, RuntimeException> result) {
        submit(player, DesignCodec.MAX_DOCUMENT_BYTES, snapshot -> () -> {
            Map<String, byte[]> fields = stateStore.get(snapshot);
            LaboratorySession session = session(snapshot.owner(), fields, false);
            LaboratorySession.ProgramRun run = session.run(program);
            State updated = state(snapshot.owner(), session, run.checkpoint());
            persist(snapshot, fields, updated.encoded);
            return new Run(updated, run);
        }, result);
    }

    /** The newly created debugger is handed to the player thread and never accessed by this worker again. */
    void debug(Player player, Program program, BiConsumer<ProgramDebugSession, RuntimeException> result) {
        submit(player, DesignCodec.MAX_DOCUMENT_BYTES, snapshot -> () -> {
            Map<String, byte[]> fields = stateStore.get(snapshot);
            LaboratorySession session = session(snapshot.owner(), fields, false);
            LaboratorySession.DebugStart start = session.debugAndEncode(program);
            persist(snapshot, fields, start.checkpoint());
            return start.debug();
        }, result);
    }

    void apply(Player player, ProgramDebugSession.Application application, BiConsumer<Run, RuntimeException> result) {
        submit(player, application.retainedBytes(), snapshot -> () -> {
            Map<String, byte[]> fields = stateStore.get(snapshot);
            LaboratorySession session = session(snapshot.owner(), fields, false);
            LaboratorySession.ProgramRun run = session.apply(application, bytes -> persist(snapshot, fields, bytes));
            return new Run(state(snapshot.owner(), session, run.checkpoint()), run);
        }, result);
    }

    private LaboratorySession session(UUID owner, Map<String, byte[]> fields, boolean reset) {
        byte[] encoded = fields.get(KEY);
        if (reset || encoded == null) return LaboratorySession.start(owner, budget, stepDurationMillis);
        try { return LaboratorySession.resume(owner, encoded, budget, stepDurationMillis); }
        catch (IllegalArgumentException invalid) {
            throw new IllegalStateException("实验室存档无效或配置已变化。使用 /genesis lab reset 创建新实验。", invalid);
        }
    }

    private static State state(UUID owner, LaboratorySession session) {
        return state(owner, session, session.encodeCheckpoint());
    }

    private static State state(UUID owner, LaboratorySession session, byte[] encoded) {
        return new State(owner, encoded, session.snapshot());
    }

    private void persist(PlayerStateStore.Snapshot snapshot, Map<String, byte[]> fields, byte[] encoded) {
        if (!Arrays.equals(fields.get(KEY), encoded)) stateStore.set(snapshot, Map.of(KEY, encoded));
    }

    private <T> void submit(Player player, int retainedBytes,
                           Function<PlayerStateStore.Snapshot, Supplier<T>> operation, BiConsumer<T, RuntimeException> result) {
        Connection connection = connections.get(player.getUniqueId());
        if (connection == null || connection.player != player || !connection.active.get()) return;
        if (!worker.submit(player.getUniqueId(), connection.active::get, MAX_CHECKPOINT + retainedBytes, () -> {
            var snapshot = stateStore.capture(player, MAX_CHECKPOINT);
            return new PlayerStorageWorker.Prepared<>(snapshot.bytes() + retainedBytes, operation.apply(snapshot));
        }, (work, retired) -> callbacks.execute(player, work, retired),
                value -> result.accept(value, null), failure -> result.accept(null, failure), () -> { }))
            result.accept(null, new IllegalStateException(worker.rejectionMessage()));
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
        private final GridWorldSnapshot snapshot;
        private State(UUID owner, byte[] encoded, GridWorldSnapshot snapshot) {
            this.owner = owner; this.encoded = encoded; this.snapshot = snapshot;
        }
        GridWorldSnapshot snapshot() { return snapshot; }
    }

    record Change(State state, StepResult step, String message) { }
    record Run(State state, LaboratorySession.ProgramRun run) { }

    private static final class Connection {
        final Player player;
        final AtomicBoolean active = new AtomicBoolean(true);
        Connection(Player player) { this.player = player; }
    }

    @FunctionalInterface interface PlayerCallbacks { boolean execute(Player player, Runnable work, Runnable retired); }
}
