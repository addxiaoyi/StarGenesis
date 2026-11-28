package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignKind;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.Blueprint;
import dev.stargenesis.design.BlueprintEditorSession;
import dev.stargenesis.design.BlueprintPreview;
import dev.stargenesis.design.BlueprintAssemblySession;
import dev.stargenesis.design.BlueprintAnalyzer;
import dev.stargenesis.design.BlueprintBudget;
import dev.stargenesis.design.ModuleCatalog;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;

/** One serial owner for editor, saved-blueprint, clone and export transactions. */
final class BlueprintPlayerStore {
    private static final String DRAFT = "blueprint-editor-checkpoint-v1", SAVED = "blueprint-saved-v1";
    private static final int MAX_FIELD = 1_048_576;
    private static final int MAX_RECORD = 2 * MAX_FIELD;
    private static final String ASSEMBLY = "blueprint-assembly-checkpoint-v1";
    private final PlayerStateStore stateStore, assemblyStore;
    private final ModuleCatalog catalog = ModuleCatalog.standard();
    private final BlueprintBudget budget = BlueprintBudget.standard();
    private final PlayerStorageWorker worker;
    private final PlayerCallbacks callbacks;
    private final DesignCodec codec = new DesignCodec();
    private final Map<UUID, Connection> connections = new ConcurrentHashMap<>();

    BlueprintPlayerStore(JavaPlugin plugin, PlayerStateFileStore files) {
        this(plugin.getName().toLowerCase(java.util.Locale.ROOT), files,
                (player, work, retired) -> player.getScheduler().execute(plugin, work, retired, 1L),
                (message, failure) -> plugin.getLogger().log(java.util.logging.Level.WARNING, message, failure), System::nanoTime);
    }

    BlueprintPlayerStore(String namespace, PlayerStateFileStore files, PlayerCallbacks callbacks,
                       BiConsumer<String, Throwable> warning, LongSupplier nanos) {
        this.callbacks = callbacks;
        stateStore = new PlayerStateStore(files, "blueprint", new NamespacedKey(namespace, DRAFT), new NamespacedKey(namespace, SAVED));
        assemblyStore = new PlayerStateStore(files, "assembly", new NamespacedKey(namespace, ASSEMBLY));
        worker = new PlayerStorageWorker("blueprint-player", "蓝图", warning, nanos);
    }

    void connected(Player player) {
        Connection previous = connections.put(player.getUniqueId(), new Connection(player));
        if (previous != null) previous.active.set(false);
    }

    void disconnected(Player player) {
        connections.computeIfPresent(player.getUniqueId(), (id, connection) -> {
            if (connection.player != player) return connection;
            connection.active.set(false); return null;
        });
    }

    void load(Player player, boolean reset, BiConsumer<State, RuntimeException> result) {
        submit(player, 0, (snapshot, fields) -> commit(snapshot, fields, editor(snapshot.owner(), fields, reset), null), result);
    }

    void saved(Player player, BiConsumer<Blueprint, RuntimeException> result) {
        submit(player, 0, (snapshot, fields) -> decodeSaved(snapshot.owner(), fields.get(SAVED)), result);
    }

    void change(Player player, State expected, Edit edit, BiConsumer<Change, RuntimeException> result) {
        if (!player.getUniqueId().equals(expected.owner)) throw new SecurityException("蓝图界面属于另一位玩家。");
        submit(player, expected.retainedBytes(), (snapshot, fields) -> {
            var session = editor(snapshot.owner(), fields, false);
            if (!Arrays.equals(fields.get(DRAFT), expected.encoded) || !Arrays.equals(fields.get(SAVED), expected.saved))
                return new Change(commit(snapshot, fields, session, null), null, false, "蓝图状态已变化，界面已刷新，请重新选择。", null);
            BlueprintPreview preview = null;
            byte[] saved = null;
            String selected = edit.component;
            switch (edit.action) {
                case PLACE -> selected = session.place(edit.type, edit.x, edit.y, edit.z).id();
                case MOVE -> { session.move(edit.component, edit.x, edit.y, edit.z); selected = null; }
                case CONNECT -> { session.connect(edit.component, edit.target); selected = null; }
                case DISCONNECT -> { session.disconnect(edit.component, edit.target); selected = null; }
                case ROTATE -> session.rotate(edit.component);
                case REMOVE -> { session.remove(edit.component); selected = null; }
                case UNDO -> { session.undo(); selected = null; }
                case PREVIEW -> preview = session.preview();
                case SAVE -> saved = session.save(codec).getBytes(StandardCharsets.UTF_8);
            }
            return new Change(commit(snapshot, fields, session, saved), preview, edit.action == Action.SAVE, null, selected);
        }, result);
    }

    void prepareClone(Player player, DesignCloneService service, String artifactHash, BiConsumer<Clone, RuntimeException> result) {
        submitCaptured(player, 0, false, (snapshot, ignoredAssembly) -> {
            // Reject inaccessible sources before a personal read can migrate even an empty legacy record.
            var prepared = service.prepare(snapshot.owner(), artifactHash, DesignKind.BLUEPRINT);
            var fields = stateStore.get(snapshot);
            return new Clone(prepared, new DesignCloneService.Confirmation(snapshot.owner(), artifactHash, DesignKind.BLUEPRINT,
                    fields.get(DRAFT), fields.get(SAVED)));
        }, result);
    }

    void cloneDraft(Player player, DesignCloneService service, Clone clone, BiConsumer<Boolean, RuntimeException> result) {
        submit(player, MAX_RECORD + MAX_FIELD + DesignCodec.MAX_DOCUMENT_BYTES, (snapshot, fields) -> {
            clone.confirmation.apply(snapshot.owner(), service, fields.get(DRAFT), fields.get(SAVED), bytes -> {
                Map<String, byte[]> updated = new HashMap<>(fields); updated.put(DRAFT, bytes);
                persist(snapshot, fields, updated);
            });
            return true;
        }, result);
    }

    void prepareExport(Player player, DesignExportService service, DesignExportService.Request request,
                       BiConsumer<Export, RuntimeException> result) {
        submit(player, 0, (snapshot, fields) -> {
            byte[] saved = fields.get(SAVED);
            var prepared = service.prepare(snapshot.owner(), saved, DesignKind.BLUEPRINT, request);
            return new Export(prepared, new DesignExportService.Confirmation(snapshot.owner(), DesignKind.BLUEPRINT, request, saved));
        }, result);
    }

    void export(Player player, DesignExportService service, Export export, BiConsumer<DesignExportStore.Exported, RuntimeException> result) {
        submit(player, 3 * DesignCodec.MAX_DOCUMENT_BYTES, (snapshot, fields) ->
                export.confirmation.apply(snapshot.owner(), service, fields.get(SAVED)), result);
    }

    private BlueprintEditorSession editor(UUID owner, Map<String, byte[]> fields, boolean reset) {
        byte[] encoded = fields.get(DRAFT);
        if (!reset && encoded != null) {
            try { return BlueprintEditorSession.restoreCheckpoint(owner, encoded, codec, catalog, budget); }
            catch (IllegalArgumentException | SecurityException failure) {
                throw new IllegalStateException("蓝图存档无效。使用 /genesis blueprint reset 创建新蓝图。", failure);
            }
        }
        try (var input = getClass().getResourceAsStream("/examples/blueprint.json")) {
            if (input == null) throw new IllegalStateException("Bundled starter blueprint is missing");
            if (!(codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8)) instanceof Blueprint starter))
                throw new IllegalStateException("Starter design is not a blueprint");
            return BlueprintEditorSession.cloneFor(owner, starter, catalog, budget);
        } catch (IOException failure) { throw new IllegalStateException("Cannot load the starter blueprint", failure); }
    }

    private Blueprint decodeSaved(UUID owner, byte[] stored) {
        if (stored == null) return null;
        String json = new String(stored, StandardCharsets.UTF_8);
        if (!Arrays.equals(stored, json.getBytes(StandardCharsets.UTF_8)))
            throw new IllegalArgumentException("Saved blueprint contains invalid UTF-8");
        if (!(codec.load(json) instanceof Blueprint blueprint)) throw new IllegalArgumentException("Saved design is not a blueprint");
        if (!blueprint.metadata().author().equals(owner)) throw new SecurityException("Saved blueprint belongs to another player");
        new BlueprintAnalyzer(catalog, budget).requireValid(blueprint);
        return blueprint;
    }

    private State commit(PlayerStateStore.Snapshot snapshot, Map<String, byte[]> fields, BlueprintEditorSession session, byte[] saved) {
        byte[] encoded = session.encodeCheckpoint(codec);
        Map<String, byte[]> updated = new HashMap<>(fields); updated.put(DRAFT, encoded);
        if (saved != null) updated.put(SAVED, saved);
        persist(snapshot, fields, updated);
        return new State(snapshot.owner(), encoded, updated.get(SAVED), session);
    }

    private void persist(PlayerStateStore.Snapshot snapshot, Map<String, byte[]> before, Map<String, byte[]> after) {
        if (!before.keySet().equals(after.keySet()) || after.entrySet().stream().anyMatch(e -> !Arrays.equals(before.get(e.getKey()), e.getValue())))
            stateStore.set(snapshot, after);
    }

    void assembly(Player player, boolean reset, BiConsumer<AssemblyState, RuntimeException> result) {
        submit(player, 0, true, (snapshot, fields, assemblySnapshot, assemblyFields) -> {
            Blueprint saved = requireSaved(snapshot.owner(), fields);
            byte[] current = assemblyFields.get(ASSEMBLY);
            var session = reset || current == null ? BlueprintAssemblySession.start(snapshot.owner(), saved, catalog, budget)
                    : resumeAssembly(snapshot.owner(), current, saved);
            return commitAssembly(assemblySnapshot, assemblyFields, session);
        }, result);
    }

    void place(Player player, AssemblyState expected, int x, int y, int z, BiConsumer<AssemblyChange, RuntimeException> result) {
        if (!player.getUniqueId().equals(expected.owner)) throw new SecurityException("装配界面属于另一位玩家。");
        submit(player, expected.encoded.length, true, (snapshot, fields, assemblySnapshot, assemblyFields) -> {
            Blueprint saved = requireSaved(snapshot.owner(), fields);
            byte[] current = assemblyFields.get(ASSEMBLY);
            if (current == null) throw new IllegalStateException("装配进度已变化，请重启装配。");
            var session = resumeAssembly(snapshot.owner(), current, saved);
            if (!Arrays.equals(current, expected.encoded))
                return new AssemblyChange(commitAssembly(assemblySnapshot, assemblyFields, session), "装配进度已变化，界面已刷新，请重新选择。");
            session.placeNextAt(x, y, z);
            return new AssemblyChange(commitAssembly(assemblySnapshot, assemblyFields, session), null);
        }, result);
    }

    private Blueprint requireSaved(UUID owner, Map<String, byte[]> fields) {
        Blueprint saved = decodeSaved(owner, fields.get(SAVED));
        if (saved == null) throw new IllegalStateException("请先在 /genesis blueprint 中验证并保存蓝图。");
        return saved;
    }

    private BlueprintAssemblySession resumeAssembly(UUID owner, byte[] current, Blueprint saved) {
        var session = BlueprintAssemblySession.resume(owner, current, codec, catalog, budget);
        if (!saved.equals(session.blueprint())) throw new IllegalArgumentException("保存的蓝图已变化，请重启装配");
        return session;
    }

    private AssemblyState commitAssembly(PlayerStateStore.Snapshot snapshot, Map<String, byte[]> fields, BlueprintAssemblySession session) {
        byte[] encoded = session.encodeCheckpoint(codec);
        if (!Arrays.equals(fields.get(ASSEMBLY), encoded)) assemblyStore.set(snapshot, Map.of(ASSEMBLY, encoded));
        return new AssemblyState(session, encoded, new BlueprintAnalyzer(catalog, budget).analyze(session.blueprint()).shapeHash());
    }

    private <T> void submit(Player player, int retainedBytes, Transaction<T> operation, BiConsumer<T, RuntimeException> result) {
        submit(player, retainedBytes, false, (snapshot, fields, ignoredSnapshot, ignoredFields) -> operation.apply(snapshot, fields), result);
    }

    private <T> void submit(Player player, int retainedBytes, boolean assembly, CombinedTransaction<T> operation,
                            BiConsumer<T, RuntimeException> result) {
        submitCaptured(player, retainedBytes, assembly, (snapshot, assemblySnapshot) -> {
            var fields = stateStore.get(snapshot);
            return operation.apply(snapshot, fields, assemblySnapshot, assembly ? assemblyStore.get(assemblySnapshot) : Map.of());
        }, result);
    }

    private <T> void submitCaptured(Player player, int retainedBytes, boolean assembly, CapturedTransaction<T> operation,
                                    BiConsumer<T, RuntimeException> result) {
        Connection connection = connections.get(player.getUniqueId());
        if (connection == null || connection.player != player || !connection.active.get()) return;
        if (!worker.submit(player.getUniqueId(), connection.active::get, MAX_RECORD + (assembly ? MAX_FIELD : 0) + retainedBytes, () -> {
            var snapshot = stateStore.capture(player, MAX_FIELD);
            var assemblySnapshot = assembly ? assemblyStore.capture(player, MAX_FIELD) : null;
            return new PlayerStorageWorker.Prepared<>(snapshot.bytes() + (assembly ? assemblySnapshot.bytes() : 0) + retainedBytes, () -> {
                try {
                    return operation.apply(snapshot, assemblySnapshot);
                } catch (IOException failure) { throw new IllegalStateException(failure.getMessage(), failure); }
            });
        }, (work, retired) -> callbacks.execute(player, work, retired),
                value -> result.accept(value, null), failure -> result.accept(null, failure), () -> { }))
            result.accept(null, new IllegalStateException(PlayerStorageWorker.busy("蓝图")));
    }

    ViewRequest beginView(Player player) {
        Connection connection = connections.get(player.getUniqueId());
        if (connection == null || connection.player != player || !connection.active.get()) return null;
        var request = new ViewRequest(connection, player.getOpenInventory().getTopInventory());
        connection.view = request; return request;
    }

    boolean takeView(Player player, ViewRequest request) {
        boolean current = currentView(player, request);
        if (request != null && request.connection.view == request) request.connection.view = null;
        return current;
    }

    boolean currentView(Player player, ViewRequest request) {
        return request != null && request.connection.view == request
                && connections.get(player.getUniqueId()) == request.connection && request.connection.active.get()
                && player.getOpenInventory().getTopInventory() == request.origin;
    }

    void cancelView(Player player) {
        Connection connection = connections.get(player.getUniqueId());
        if (connection != null && connection.player == player) connection.view = null;
    }

    boolean close() {
        connections.values().forEach(connection -> connection.active.set(false)); connections.clear();
        return worker.close();
    }

    /** Contains only immutable values, with no live editor or assembly session. */
    static final class State {
        private final UUID owner;
        private final byte[] encoded, saved;
        private final Blueprint draft;
        private final boolean canUndo;
        private final Map<Position, Blueprint.Component> components;
        private State(UUID owner, byte[] encoded, byte[] saved, BlueprintEditorSession session) {
            this.owner = owner; this.encoded = encoded; this.saved = saved;
            draft = session.draft(); canUndo = session.canUndo(); components = index(draft);
        }
        Blueprint draft() { return draft; }
        boolean canUndo() { return canUndo; }
        Blueprint.Component componentAt(int x, int y, int z) { return components.get(new Position(x, y, z)); }
        private int retainedBytes() { return encoded.length + (saved == null ? 0 : saved.length); }
    }

    static final class AssemblyState {
        private final UUID owner;
        private final byte[] encoded;
        private final Blueprint blueprint;
        private final List<Blueprint.Component> placed;
        private final List<Blueprint.Connection> connections;
        private final Blueprint.Component next;
        private final String shapeHash;
        private final Map<Position, Blueprint.Component> components;
        private AssemblyState(BlueprintAssemblySession session, byte[] encoded, String shapeHash) {
            owner = session.owner(); this.encoded = encoded; blueprint = session.blueprint(); placed = session.placedComponents();
            connections = session.completedConnections(); next = session.nextComponent(); this.shapeHash = shapeHash; components = index(blueprint);
        }
        Blueprint blueprint() { return blueprint; }
        List<Blueprint.Component> placedComponents() { return placed; }
        List<Blueprint.Connection> completedConnections() { return connections; }
        Blueprint.Component nextComponent() { return next; }
        int placedCount() { return placed.size(); }
        int totalComponents() { return blueprint.components().size(); }
        boolean complete() { return next == null; }
        String shapeHash() { return shapeHash; }
        Blueprint.Component componentAt(int x, int y, int z) { return components.get(new Position(x, y, z)); }
    }

    private record Position(int x, int y, int z) { }
    private static Map<Position, Blueprint.Component> index(Blueprint blueprint) {
        Map<Position, Blueprint.Component> result = new HashMap<>();
        blueprint.components().forEach(c -> result.putIfAbsent(new Position(c.x(), c.y(), c.z()), c));
        return Map.copyOf(result);
    }
    enum Action { PLACE, MOVE, CONNECT, DISCONNECT, ROTATE, REMOVE, UNDO, PREVIEW, SAVE }
    record Edit(Action action, String component, String target, String type, int x, int y, int z) {
        Edit { java.util.Objects.requireNonNull(action); }
        static Edit simple(Action action, String component) { return new Edit(action, component, null, null, 0, 0, 0); }
    }
    record Change(State state, BlueprintPreview preview, boolean saved, String message, String selected) { }
    record AssemblyChange(AssemblyState state, String message) { }
    static final class Clone {
        private final DesignCloneService.Prepared prepared;
        private final DesignCloneService.Confirmation confirmation; // Worker only, including its applied flag.
        private Clone(DesignCloneService.Prepared prepared, DesignCloneService.Confirmation confirmation) {
            this.prepared = prepared; this.confirmation = confirmation;
        }
        DesignCloneService.Prepared prepared() { return prepared; }
    }
    static final class Export {
        private final DesignExportService.Prepared prepared;
        private final DesignExportService.Confirmation confirmation; // Worker only.
        private Export(DesignExportService.Prepared prepared, DesignExportService.Confirmation confirmation) {
            this.prepared = prepared; this.confirmation = confirmation;
        }
        DesignExportService.Prepared prepared() { return prepared; }
    }
    static final class ViewRequest {
        private final Connection connection;
        private final Inventory origin;
        private ViewRequest(Connection connection, Inventory origin) { this.connection = connection; this.origin = origin; }
    }
    private static final class Connection {
        private final Player player;
        private final AtomicBoolean active = new AtomicBoolean(true);
        private ViewRequest view; // Player thread only.
        private Connection(Player player) { this.player = player; }
    }
    @FunctionalInterface private interface CapturedTransaction<T> { T apply(PlayerStateStore.Snapshot snapshot, PlayerStateStore.Snapshot assemblySnapshot) throws IOException; }
    @FunctionalInterface private interface Transaction<T> { T apply(PlayerStateStore.Snapshot snapshot, Map<String, byte[]> fields) throws IOException; }
    @FunctionalInterface private interface CombinedTransaction<T> { T apply(PlayerStateStore.Snapshot snapshot, Map<String, byte[]> fields, PlayerStateStore.Snapshot assemblySnapshot, Map<String, byte[]> assemblyFields) throws IOException; }
    @FunctionalInterface interface PlayerCallbacks { boolean execute(Player player, Runnable work, Runnable retired); }
}
