package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignKind;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.ArenaRulesetEditorSession;
import dev.stargenesis.design.ArenaRulesetValidator;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;

/** One serial owner for arena drafts, saves, published edit/clone and export transactions. */
final class ArenaPlayerStore {
    private static final String DRAFT = "arena-editor-checkpoint-v1", SAVED = "arena-ruleset-saved-v1";
    private static final int MAX_FIELD = ArenaRulesetEditorSession.MAX_CHECKPOINT_BYTES;
    private static final int MAX_RECORD = 2 * MAX_FIELD;
    private final PlayerStateStore stateStore;
    private final PlayerStorageWorker worker;
    private final PlayerMenuRequests menus;
    private final PlayerCallbacks callbacks;
    private final PublishedDesignStore releases;
    private final ArenaEditService edits;
    private final ArenaCloneService clones;
    private final ArenaReviewQueue reviews;
    private final ArenaRuleset starter;
    private final DesignCodec codec = new DesignCodec();
    private final Map<UUID, Connection> connections = new ConcurrentHashMap<>();

    ArenaPlayerStore(JavaPlugin plugin, PlayerStateFileStore files, PublishedDesignStore releases, ArenaReviewQueue reviews, ArenaRuleset starter, PlayerMenuRequests menus) {
        this(plugin.getName().toLowerCase(java.util.Locale.ROOT), files, releases, reviews, starter,
                (player, work, retired) -> player.getScheduler().execute(plugin, work, retired, 1L),
                (message, failure) -> plugin.getLogger().log(java.util.logging.Level.WARNING, message, failure), System::nanoTime, menus);
    }

    ArenaPlayerStore(String namespace, PlayerStateFileStore files, PublishedDesignStore releases, ArenaReviewQueue reviews,
                     ArenaRuleset starter, PlayerCallbacks callbacks,
                       BiConsumer<String, Throwable> warning, LongSupplier nanos) {
        this(namespace, files, releases, reviews, starter, callbacks, warning, nanos, new PlayerMenuRequests());
    }

    ArenaPlayerStore(String namespace, PlayerStateFileStore files, PublishedDesignStore releases, ArenaReviewQueue reviews,
                     ArenaRuleset starter, PlayerCallbacks callbacks,
                       BiConsumer<String, Throwable> warning, LongSupplier nanos, PlayerMenuRequests menus) {
        this.menus = java.util.Objects.requireNonNull(menus);
        this.callbacks = callbacks;
        this.releases = releases; this.reviews = reviews; this.starter = starter;
        edits = new ArenaEditService(releases); clones = new ArenaCloneService(releases);
        stateStore = new PlayerStateStore(files, "arena", new NamespacedKey(namespace, DRAFT), new NamespacedKey(namespace, SAVED));
        worker = new PlayerStorageWorker("arena-player", "竞技规则", warning, nanos);
    }

    void connected(Player player) {
        Connection previous = connections.put(player.getUniqueId(), new Connection(player));
        if (previous != null) { previous.active.set(false); menus.cancel(previous.player); }
    }

    void disconnected(Player player) {
        connections.computeIfPresent(player.getUniqueId(), (id, connection) -> {
            if (connection.player != player) return connection;
            connection.active.set(false); menus.cancel(player); return null;
        });
    }

    void load(Player player, boolean reset, BiConsumer<State, RuntimeException> result) {
        submit(player, 0, (snapshot, fields) -> commit(snapshot, fields, editor(snapshot.owner(), fields, reset), null), result);
    }

    void saved(Player player, BiConsumer<ArenaRuleset, RuntimeException> result) {
        submit(player, 0, (snapshot, fields) -> editableSaved(snapshot.owner(), fields.get(SAVED)), result);
    }

    void editSpawn(Player player, ArenaSpawnEdit edit, BiConsumer<State, RuntimeException> result) {
        submit(player, 0, (snapshot, fields) -> {
            var session = editor(snapshot.owner(), fields, false);
            edit.apply(session);
            return commit(snapshot, fields, session, null);
        }, result);
    }

    void changeEditor(Player player, UUID editor, boolean grant, BiConsumer<State, RuntimeException> result) {
        submit(player, 0, (snapshot, fields) -> {
            if (decodeSaved(fields.get(SAVED)) == null) throw new IllegalStateException("请先保存你的竞技规则集草稿");
            // A personal copy can coexist with a collaborator's older outer save.
            var session = editor(snapshot.owner(), fields, false);
            if (grant) session.grantEditor(editor); else session.revokeEditor(editor);
            session.preview();
            byte[] saved = session.save(codec).getBytes(StandardCharsets.UTF_8);
            return commit(snapshot, fields, session, saved);
        }, result);
    }

    void change(Player player, State expected, Edit edit, BiConsumer<Change, RuntimeException> result) {
        if (!player.getUniqueId().equals(expected.owner)) throw new SecurityException("竞技规则界面属于另一位玩家。");
        submit(player, expected.retainedBytes(), (snapshot, fields) -> {
            var session = editor(snapshot.owner(), fields, false);
            if (!Arrays.equals(fields.get(DRAFT), expected.encoded) || !Arrays.equals(fields.get(SAVED), expected.savedBytes))
                return new Change(commit(snapshot, fields, session, null), null, false, null, null,
                        "竞技规则状态已变化，界面已刷新，请重新选择。");
            ArenaRulesetValidator.Analysis preview = null;
            byte[] saved = null;
            switch (edit.action) {
                case WIDTH -> session.adjustWidth(edit.delta);
                case HEIGHT -> session.adjustHeight(edit.delta);
                case DURATION -> session.adjustDuration(edit.delta);
                case UNITS -> session.adjustUnitBudget(edit.delta);
                case PUBLIC_READ, ALLOW_CLONE -> {
                    var permissions = session.draft().metadata().permissions();
                    session.setSharing(edit.action == Action.PUBLIC_READ ? !permissions.publicRead() : permissions.publicRead(),
                            edit.action == Action.ALLOW_CLONE ? !permissions.allowClone() : permissions.allowClone());
                }
                case UNDO -> session.undo();
                case VERSION -> session.bumpPatchVersion();
                case UPGRADE -> session.upgrade(codec);
                case VICTORY_MODE -> session.setVictoryMode(session.draft().victory().combination() == ArenaRuleset.Combination.ANY
                        ? ArenaRuleset.Combination.ALL : ArenaRuleset.Combination.ANY);
                case CONTROLLED -> adjustVictory(session, ArenaRuleset.Metric.CONTROLLED_OBJECTIVES, edit.delta);
                case POINTS -> adjustVictory(session, ArenaRuleset.Metric.OBJECTIVE_POINTS, edit.delta);
                case MAP -> edit.tool.apply(session, edit.cell);
                case PREVIEW -> preview = session.preview();
                case SAVE, PUBLISH -> {
                    // A failed review submission must be retryable without another preview or save.
                    if (edit.action != Action.PUBLISH || session.hasUnsavedChanges()
                            || !session.saved().equals(decodeSaved(fields.get(SAVED))))
                        saved = session.save(codec).getBytes(StandardCharsets.UTF_8);
                }
            }
            State committed = commit(snapshot, fields, session, saved);
            ArenaRuleset submitted = null;
            RuntimeException reviewFailure = null;
            if (edit.action == Action.PUBLISH) {
                try { submitted = reviews.submit(session.saved(), snapshot.owner()); }
                catch (IOException failure) { reviewFailure = new IllegalStateException(failure.getMessage(), failure); }
                catch (IllegalArgumentException | IllegalStateException | SecurityException failure) { reviewFailure = failure; }
            }
            return new Change(committed, preview, saved != null, submitted, reviewFailure, null);
        }, result);
    }

    void publishSaved(Player player, BiConsumer<ArenaRuleset, RuntimeException> result) {
        submit(player, 0, (snapshot, fields) -> {
            var saved = editableSaved(snapshot.owner(), fields.get(SAVED));
            if (saved == null) throw new IllegalStateException("请先在 /genesis arena 中预览并保存规则集。");
            return reviews.submit(saved, snapshot.owner());
        }, result);
    }

    void preparePublishedEdit(Player player, String id, String version, BiConsumer<PublishedEdit, RuntimeException> result) {
        submit(player, 0, (snapshot, fields) -> {
            var prepared = edits.prepare(snapshot.owner(), id, version);
            return new PublishedEdit(prepared, new ArenaEditService.Confirmation(snapshot.owner(), prepared.source(),
                    fields.get(DRAFT), fields.get(SAVED)));
        }, result);
    }

    void applyPublishedEdit(Player player, PublishedEdit edit, BiConsumer<Boolean, RuntimeException> result) {
        submit(player, MAX_RECORD + MAX_FIELD + DesignCodec.MAX_DOCUMENT_BYTES, (snapshot, fields) -> {
            edit.confirmation.apply(snapshot.owner(), edits, fields.get(DRAFT), fields.get(SAVED), bytes -> {
                Map<String, byte[]> updated = new HashMap<>(fields); updated.put(DRAFT, bytes);
                persist(snapshot, fields, updated);
            });
            return true;
        }, result);
    }

    void prepareClone(Player player, String id, String version, BiConsumer<Clone, RuntimeException> result) {
        submit(player, 0, (snapshot, fields) -> {
            var prepared = clones.prepare(snapshot.owner(), id, version, fields.get(SAVED));
            return new Clone(prepared, new ArenaCloneService.Confirmation(snapshot.owner(), prepared,
                    fields.get(DRAFT), fields.get(SAVED)));
        }, result);
    }

    void cloneDraft(Player player, Clone clone, BiConsumer<Boolean, RuntimeException> result) {
        submit(player, MAX_RECORD + MAX_FIELD + DesignCodec.MAX_DOCUMENT_BYTES, (snapshot, fields) -> {
            clone.confirmation.apply(snapshot.owner(), clones, fields.get(DRAFT), fields.get(SAVED), bytes -> {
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
            var prepared = service.prepare(snapshot.owner(), saved, DesignKind.ARENA_RULESET, request);
            return new Export(prepared, new DesignExportService.Confirmation(snapshot.owner(), DesignKind.ARENA_RULESET, request, saved));
        }, result);
    }

    void export(Player player, DesignExportService service, Export export, BiConsumer<DesignExportStore.Exported, RuntimeException> result) {
        submit(player, 3 * DesignCodec.MAX_DOCUMENT_BYTES, (snapshot, fields) ->
                export.confirmation.apply(snapshot.owner(), service, fields.get(SAVED), export.prepared), result);
    }

    private ArenaRulesetEditorSession editor(UUID owner, Map<String, byte[]> fields, boolean reset) throws IOException {
        if (reset) return ArenaRulesetEditorSession.create(owner, starter, edits.personalPrevious(owner, decodeSaved(fields.get(SAVED))));
        byte[] encoded = fields.get(DRAFT);
        if (encoded != null) {
            try {
                var session = ArenaRulesetEditorSession.resume(owner, encoded, codec);
                releases.requireCanEdit(session.saved(), owner);
                return session;
            } catch (IllegalArgumentException | SecurityException failure) {
                throw new IllegalArgumentException("规则集编辑存档无效，请使用 /genesis arena reset 重建。", failure);
            }
        }
        ArenaRuleset saved = editableSaved(owner, fields.get(SAVED));
        return saved == null ? ArenaRulesetEditorSession.create(owner, starter) : ArenaRulesetEditorSession.edit(owner, saved);
    }

    private ArenaRuleset editableSaved(UUID owner, byte[] stored) throws IOException {
        ArenaRuleset saved = decodeSaved(stored);
        if (saved != null) {
            if (!saved.metadata().permissions().mayEdit(owner, saved.metadata().author()))
                throw new SecurityException("Saved arena ruleset is not editable by this player");
            releases.requireCanEdit(saved, owner);
        }
        return saved;
    }

    private ArenaRuleset decodeSaved(byte[] stored) {
        if (stored == null) return null;
        String json = new String(stored, StandardCharsets.UTF_8);
        if (!Arrays.equals(stored, json.getBytes(StandardCharsets.UTF_8)))
            throw new IllegalArgumentException("Saved arena ruleset contains invalid UTF-8");
        if (!(codec.load(json) instanceof ArenaRuleset ruleset)) throw new IllegalArgumentException("Saved design is not an arena ruleset");
        return ruleset;
    }

    private static void adjustVictory(ArenaRulesetEditorSession session, ArenaRuleset.Metric metric, int delta) {
        session.setVictoryThreshold(metric, adjustedVictoryThreshold(session.draft(), metric, delta));
    }

    static int adjustedVictoryThreshold(ArenaRuleset ruleset, ArenaRuleset.Metric metric, int delta) {
        int current = ruleset.victory().conditions().stream().filter(condition -> condition.metric() == metric)
                .mapToInt(condition -> condition.threshold()).findFirst().orElse(0);
        int maximum = metric == ArenaRuleset.Metric.CONTROLLED_OBJECTIVES ? ruleset.layout().objectives().size()
                : (int) Math.min(Integer.MAX_VALUE, ruleset.durationSteps() * Math.max(1, ruleset.layout().objectives().size()));
        return Math.max(0, Math.min(maximum, current + delta));
    }

    private State commit(PlayerStateStore.Snapshot snapshot, Map<String, byte[]> fields, ArenaRulesetEditorSession session, byte[] saved) {
        byte[] encoded = session.encodeCheckpoint(codec, saved);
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
        Connection connection = connections.get(player.getUniqueId());
        if (connection == null || connection.player != player || !connection.active.get()) return;
        if (!worker.submit(player.getUniqueId(), connection.active::get, MAX_RECORD + retainedBytes, () -> {
            var snapshot = stateStore.capture(player, MAX_FIELD);
            return new PlayerStorageWorker.Prepared<>(snapshot.bytes() + retainedBytes, () -> {
                try { return operation.apply(snapshot, stateStore.get(snapshot)); }
                catch (IOException failure) { throw new IllegalStateException(failure.getMessage(), failure); }
            });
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
        connections.values().forEach(connection -> { connection.active.set(false); menus.cancel(connection.player); }); connections.clear();
        return worker.close();
    }

    /** The session is sealed here; only immutable document and view values leave the worker. */
    static final class State {
        private final UUID owner;
        private final byte[] encoded, savedBytes;
        private final ArenaRulesetEditorSession session;
        private State(UUID owner, byte[] encoded, byte[] savedBytes, ArenaRulesetEditorSession session) {
            this.owner = owner; this.encoded = encoded; this.savedBytes = savedBytes; this.session = session;
        }
        ArenaRuleset draft() { return session.draft(); }
        ArenaRuleset saved() { return session.saved(); }
        boolean canUndo() { return session.canUndo(); }
        private int retainedBytes() { return encoded.length + (savedBytes == null ? 0 : savedBytes.length); }
    }

    enum Action { WIDTH, HEIGHT, DURATION, UNITS, PUBLIC_READ, ALLOW_CLONE, UNDO, VERSION, UPGRADE,
        VICTORY_MODE, CONTROLLED, POINTS, MAP, PREVIEW, SAVE, PUBLISH }
    record Edit(Action action, int delta, ArenaMapTool tool, ArenaRuleset.Cell cell) {
        Edit {
            java.util.Objects.requireNonNull(action);
            if (action == Action.MAP) { java.util.Objects.requireNonNull(tool); java.util.Objects.requireNonNull(cell); }
        }
        static Edit simple(Action action) { return adjust(action, 0); }
        static Edit adjust(Action action, int delta) { return new Edit(action, delta, null, null); }
    }
    record Change(State state, ArenaRulesetValidator.Analysis preview, boolean saved,
                  ArenaRuleset submitted, RuntimeException reviewFailure, String message) { }
    static final class PublishedEdit {
        private final ArenaEditService.Prepared prepared;
        private final ArenaEditService.Confirmation confirmation; // Worker only, including its applied flag.
        private PublishedEdit(ArenaEditService.Prepared prepared, ArenaEditService.Confirmation confirmation) {
            this.prepared = prepared; this.confirmation = confirmation;
        }
        ArenaEditService.Prepared prepared() { return prepared; }
    }
    static final class Clone {
        private final ArenaCloneService.Prepared prepared;
        private final ArenaCloneService.Confirmation confirmation; // Worker only.
        private Clone(ArenaCloneService.Prepared prepared, ArenaCloneService.Confirmation confirmation) {
            this.prepared = prepared; this.confirmation = confirmation;
        }
        ArenaCloneService.Prepared prepared() { return prepared; }
    }
    static final class Export {
        private final DesignExportService.Prepared prepared;
        private final DesignExportService.Confirmation confirmation; // Worker only.
        private Export(DesignExportService.Prepared prepared, DesignExportService.Confirmation confirmation) {
            this.prepared = prepared; this.confirmation = confirmation;
        }
        DesignExportService.Prepared prepared() { return prepared; }
    }
    private static final class Connection {
        private final Player player;
        private final AtomicBoolean active = new AtomicBoolean(true);
        private Connection(Player player) { this.player = player; }
    }
    @FunctionalInterface private interface Transaction<T> { T apply(PlayerStateStore.Snapshot snapshot, Map<String, byte[]> fields) throws IOException; }
    @FunctionalInterface interface PlayerCallbacks { boolean execute(Player player, Runnable work, Runnable retired); }
}
