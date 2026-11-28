package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignKind;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.Program;
import dev.stargenesis.design.ProgramEditorSession;
import dev.stargenesis.design.TypedProgram;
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

/** One serial owner for editor, saved-program, clone and export transactions. */
final class ProgramPlayerStore {
    private static final String DRAFT = "program-editor-checkpoint-v1", SAVED = "program-saved-v1";
    private static final int MAX_FIELD = ProgramEditorSession.MAX_CHECKPOINT_BYTES;
    private static final int MAX_RECORD = 2 * MAX_FIELD;
    private final PlayerStateStore stateStore;
    private final PlayerStorageWorker worker;
    private final PlayerCallbacks callbacks;
    private final DesignCodec codec = new DesignCodec();
    private final Map<UUID, Connection> connections = new ConcurrentHashMap<>();

    ProgramPlayerStore(JavaPlugin plugin, PlayerStateFileStore files) {
        this(plugin.getName().toLowerCase(java.util.Locale.ROOT), files,
                (player, work, retired) -> player.getScheduler().execute(plugin, work, retired, 1L),
                (message, failure) -> plugin.getLogger().log(java.util.logging.Level.WARNING, message, failure), System::nanoTime);
    }

    ProgramPlayerStore(String namespace, PlayerStateFileStore files, PlayerCallbacks callbacks,
                       BiConsumer<String, Throwable> warning, LongSupplier nanos) {
        this.callbacks = callbacks;
        stateStore = new PlayerStateStore(files, "program", new NamespacedKey(namespace, DRAFT), new NamespacedKey(namespace, SAVED));
        worker = new PlayerStorageWorker("program-player", "行为图", warning, nanos);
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

    void saved(Player player, BiConsumer<Program, RuntimeException> result) {
        submit(player, 0, (snapshot, fields) -> decodeSaved(snapshot.owner(), fields.get(SAVED)), result);
    }

    void edit(Player player, ProgramDraftEdit edit, BiConsumer<State, RuntimeException> result) {
        submit(player, DesignCodec.MAX_DOCUMENT_BYTES, (snapshot, fields) -> {
            var session = editor(snapshot.owner(), fields, false);
            edit.apply(session);
            return commit(snapshot, fields, session, null);
        }, result);
    }

    void change(Player player, State expected, Edit edit, BiConsumer<Change, RuntimeException> result) {
        if (!player.getUniqueId().equals(expected.owner)) throw new SecurityException("行为图界面属于另一位玩家。");
        submit(player, expected.retainedBytes(), (snapshot, fields) -> {
            var session = editor(snapshot.owner(), fields, false);
            if (!Arrays.equals(fields.get(DRAFT), expected.encoded) || !Arrays.equals(fields.get(SAVED), expected.saved))
                return new Change(commit(snapshot, fields, session, null), null, false, "行为图状态已变化，界面已刷新，请重新选择。");
            TypedProgram preview = null;
            byte[] saved = null;
            switch (edit.action) {
                case APPEND -> session.append(edit.operation, edit.inputs);
                case REMOVE -> session.remove(edit.node);
                case PARAMETER -> session.cycleParameters();
                case UNDO -> session.undo();
                case PREVIEW -> preview = session.preview();
                case SAVE -> saved = session.save(codec).getBytes(StandardCharsets.UTF_8);
            }
            return new Change(commit(snapshot, fields, session, saved), preview, edit.action == Action.SAVE, null);
        }, result);
    }

    void prepareClone(Player player, DesignCloneService service, String artifactHash, BiConsumer<Clone, RuntimeException> result) {
        submitCaptured(player, 0, snapshot -> {
            // Reject inaccessible sources before a personal read can migrate even an empty legacy record.
            var prepared = service.prepare(snapshot.owner(), artifactHash, DesignKind.PROGRAM);
            var fields = stateStore.get(snapshot);
            return new Clone(prepared, new DesignCloneService.Confirmation(snapshot.owner(), artifactHash, DesignKind.PROGRAM,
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
            var prepared = service.prepare(snapshot.owner(), saved, DesignKind.PROGRAM, request);
            return new Export(prepared, new DesignExportService.Confirmation(snapshot.owner(), DesignKind.PROGRAM, request, saved));
        }, result);
    }

    void export(Player player, DesignExportService service, Export export, BiConsumer<DesignExportStore.Exported, RuntimeException> result) {
        submit(player, 3 * DesignCodec.MAX_DOCUMENT_BYTES, (snapshot, fields) ->
                export.confirmation.apply(snapshot.owner(), service, fields.get(SAVED)), result);
    }

    private ProgramEditorSession editor(UUID owner, Map<String, byte[]> fields, boolean reset) {
        if (reset) return ProgramEditorSession.create(owner);
        byte[] encoded = fields.get(DRAFT);
        if (encoded != null) return ProgramEditorSession.resume(owner, encoded, codec);
        Program saved = decodeSaved(owner, fields.get(SAVED));
        return saved == null ? ProgramEditorSession.create(owner) : ProgramEditorSession.edit(owner, saved);
    }

    private Program decodeSaved(UUID owner, byte[] stored) {
        if (stored == null) return null;
        String json = new String(stored, StandardCharsets.UTF_8);
        if (!Arrays.equals(stored, json.getBytes(StandardCharsets.UTF_8)))
            throw new IllegalArgumentException("Saved program contains invalid UTF-8");
        if (!(codec.load(json) instanceof Program program)) throw new IllegalArgumentException("Saved design is not a program");
        if (!program.metadata().author().equals(owner)) throw new SecurityException("Saved program belongs to another player");
        return program;
    }

    private State commit(PlayerStateStore.Snapshot snapshot, Map<String, byte[]> fields, ProgramEditorSession session, byte[] saved) {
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

    private <T> void submit(Player player, int retainedBytes, Transaction<T> operation, BiConsumer<T, RuntimeException> result) {
        submitCaptured(player, retainedBytes, snapshot -> operation.apply(snapshot, stateStore.get(snapshot)), result);
    }

    private <T> void submitCaptured(Player player, int retainedBytes, CapturedTransaction<T> operation, BiConsumer<T, RuntimeException> result) {
        Connection connection = connections.get(player.getUniqueId());
        if (connection == null || connection.player != player || !connection.active.get()) return;
        if (!worker.submit(player.getUniqueId(), connection.active::get, MAX_RECORD + retainedBytes, () -> {
            var snapshot = stateStore.capture(player, MAX_FIELD);
            return new PlayerStorageWorker.Prepared<>(snapshot.bytes() + retainedBytes, () -> {
                try { return operation.apply(snapshot); }
                catch (IOException failure) { throw new IllegalStateException(failure.getMessage(), failure); }
            });
        }, (work, retired) -> callbacks.execute(player, work, retired),
                value -> result.accept(value, null), failure -> result.accept(null, failure), () -> { }))
            result.accept(null, new IllegalStateException(PlayerStorageWorker.busy("行为图")));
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

    /** The mutable session is sealed here: consumers can only read its immutable program and view values. */
    static final class State {
        private final UUID owner;
        private final byte[] encoded, saved;
        private final ProgramEditorSession session;
        private State(UUID owner, byte[] encoded, byte[] saved, ProgramEditorSession session) {
            this.owner = owner; this.encoded = encoded; this.saved = saved; this.session = session;
        }
        Program draft() { return session.draft(); }
        boolean canUndo() { return session.canUndo(); }
        int parameterChoice() { return session.parameterChoice(); }
        List<Program.Operation> operations() { return session.operations(); }
        int inputCount(Program.Operation operation) { return session.inputCount(operation); }
        private int retainedBytes() { return encoded.length + (saved == null ? 0 : saved.length); }
    }

    enum Action { APPEND, REMOVE, PARAMETER, UNDO, PREVIEW, SAVE }
    record Edit(Action action, Program.Operation operation, List<String> inputs, String node) {
        Edit { java.util.Objects.requireNonNull(action); inputs = List.copyOf(inputs); }
        static Edit simple(Action action) { return new Edit(action, null, List.of(), null); }
    }
    record Change(State state, TypedProgram preview, boolean saved, String message) { }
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
    @FunctionalInterface private interface CapturedTransaction<T> { T apply(PlayerStateStore.Snapshot snapshot) throws IOException; }
    @FunctionalInterface private interface Transaction<T> { T apply(PlayerStateStore.Snapshot snapshot, Map<String, byte[]> fields) throws IOException; }
    @FunctionalInterface interface PlayerCallbacks { boolean execute(Player player, Runnable work, Runnable retired); }
}
