package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignDependency;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.sim.ArenaMatchWorld;
import dev.stargenesis.sim.ArenaMatchWorld.Action;
import dev.stargenesis.sim.ArenaMatchWorld.Outcome;
import dev.stargenesis.sim.ArenaMatchWorld.Snapshot;
import net.kyori.adventure.text.Component;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.logging.Logger;

/** Serializes room, roster and turn changes and publishes them only after durable storage succeeds. */
final class ArenaMatchService {
    static final int ROOMS_PER_PAGE = 8;
    static final int MAX_ROOM_PAGES = Math.ceilDiv(ArenaRoomStore.MAX_ROOMS, ROOMS_PER_PAGE);
    static final int SEATS_PER_PAGE = 8;
    static final int MAX_ROSTER_PAGES = 8; // The ruleset unit budget is at most 64.
    private final Environment environment;
    private final PublishedDesignStore releases;
    private final ArenaRoomStore store;
    private final ArenaNetworkPolicy networkPolicy;
    private final ArenaClusterStore cluster;
    private final PlayerRequestGate requests;
    private final java.util.concurrent.ThreadPoolExecutor worker;
    private final java.util.Set<PlayerRequestGate.Permit> pendingRequests = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Object lifecycle = new Object();
    private final java.util.concurrent.atomic.AtomicBoolean maintenanceQueued = new java.util.concurrent.atomic.AtomicBoolean();
    private long lastClusterWarning;
    private final Map<UUID, ArenaRoom> rooms = new HashMap<>();
    private volatile String restoreError;
    private volatile boolean restored;
    private volatile boolean closing;
    private volatile boolean cleanupComplete;
    private boolean started;
    private int runningCallbacks;
    private volatile java.util.function.BiConsumer<UUID, String> remoteNotifications = (player, message) -> { };

    ArenaMatchService(JavaPlugin plugin, PublishedDesignStore releases, ArenaNetworkPolicy networkPolicy) {
        this(plugin, releases, networkPolicy, null);
    }

    ArenaMatchService(JavaPlugin plugin, PublishedDesignStore releases, ArenaNetworkPolicy networkPolicy,
                      ArenaClusterSettings clusterSettings) {
        this(releases, new ArenaRoomStore(plugin.getDataFolder().toPath()), networkPolicy,
                clusterSettings, Environment.forPlugin(plugin, clusterSettings != null));
    }

    ArenaMatchService(PublishedDesignStore releases, ArenaRoomStore store, ArenaNetworkPolicy networkPolicy,
                      ArenaClusterSettings clusterSettings, Environment environment) {
        this.environment = Objects.requireNonNull(environment, "environment");
        this.releases = Objects.requireNonNull(releases, "releases");
        this.store = Objects.requireNonNull(store, "store");
        requests = new PlayerRequestGate(environment.clock());
        this.networkPolicy = Objects.requireNonNull(networkPolicy);
        cluster = clusterSettings == null ? null : new ArenaClusterStore(clusterSettings);
        worker = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0,
                java.util.concurrent.TimeUnit.MILLISECONDS, new java.util.concurrent.ArrayBlockingQueue<>(256),
                Thread.ofPlatform().daemon().name(cluster == null ? "StarGenesis-arena-storage" : "StarGenesis-arena-cluster").factory(),
                new java.util.concurrent.ThreadPoolExecutor.AbortPolicy()) {
            @Override protected void terminated() {
                try {
                    if (cluster != null) {
                        networkPolicy.updateCluster("", false);
                        cluster.close();
                    }
                    rooms.clear();
                    cleanupComplete = true;
                } catch (RuntimeException failure) {
                    environment.logger().log(java.util.logging.Level.SEVERE, "Arena worker cleanup failed", failure);
                }
            }
        };
    }

    void start() {
        synchronized (lifecycle) {
            if (started || closing) return;
            started = true;
            executeWorker(() -> {
                if (closing) return;
                if (cluster != null) {
                    try { networkPolicy.requireStoredRoomsAllowed(store.loadAll().size()); restored = true; }
                    catch (IOException | IllegalArgumentException | IllegalStateException failure) {
                        restoreError = failure.getMessage(); restored = true;
                        environment.logger().severe("Cannot enable arena cluster with local room state: " + restoreError);
                    }
                } else {
                    try { restore(readPendingRooms(), null); }
                    catch (RuntimeException failure) { restore(null, failure); }
                }
            });
        }
        environment.maintenance().accept(() -> {
            if (closing || !maintenanceQueued.compareAndSet(false, true)) return;
            try { executeWorker(() -> {
                try {
                    if (restoreError == null && !closing) {
                        if (cluster != null) refreshCluster();
                        expireTurns();
                    }
                } catch (IOException failure) { clusterUnavailable(failure); }
                finally { maintenanceQueued.set(false); }
            }); } catch (java.util.concurrent.RejectedExecutionException ignored) { maintenanceQueued.set(false); }
        });
    }

    private void executeWorker(Runnable work) {
        worker.execute(() -> {
            try { work.run(); }
            catch (RuntimeException | LinkageError failure) {
                // Replacing this thread would invalidate every world's owner. Keep it alive and fence further work.
                workerFailed(failure);
            }
        });
    }

    private void workerFailed(Throwable failure) {
        restoreError = "Arena worker failed; restart and inspect the saved rooms";
        restored = true;
        if (cluster != null) {
            cluster.abandon();
            networkPolicy.updateCluster("", false);
        }
        environment.logger().log(java.util.logging.Level.SEVERE, restoreError, failure);
    }

    void setRemoteNotifications(java.util.function.BiConsumer<UUID, String> notifications) {
        remoteNotifications = Objects.requireNonNull(notifications);
    }

    void createRoom(UUID host, DesignDependency reference, Consumer<String> reply) {
        createRoom(ArenaCommandActor.trusted(host), reference, reply);
    }

    void createRoom(ArenaCommandActor actor, DesignDependency reference, Consumer<String> reply) {
        UUID host = actor.id();
        execute(actor, reply, () -> {
            requireNoActiveRoom(host);
            ArenaRuleset published = releases.findExact(reference)
                    .filter(ArenaRuleset.class::isInstance).map(ArenaRuleset.class::cast)
                    .orElseThrow(() -> new IllegalArgumentException("先发布此精确版本的竞技规则集，再创建公开对局"));
            if (!published.metadata().permissions().publicRead())
                throw new SecurityException("此竞技版本不允许加入公开对局");
            if (published.layout() == null)
                throw new IllegalArgumentException("创建房间需要 schema 2 竞技规则集");
            if (rooms.size() >= ArenaRoomStore.MAX_ROOMS)
                throw new IllegalStateException("服务器竞技房间达到存档上限，请先停止已结束的房间");
            ArenaRoom room = new ArenaRoom(UUID.randomUUID(), host, published);
            saveRoom(room);
            rooms.put(room.id(), room);
            return "竞技房间已创建 " + room.id() + "，规则 " + reference.id().value() + "@"
                    + reference.version() + "。使用 /genesis arena roster " + room.id() + " 查看空闲席位。";
        });
    }

    void join(UUID roomId, UUID player, String slot, Consumer<String> reply) {
        join(roomId, ArenaCommandActor.trusted(player), slot, reply);
    }

    void join(UUID roomId, ArenaCommandActor actor, String slot, Consumer<String> reply) {
        execute(actor, reply, () -> joinNow(roomId, actor.id(), slot));
    }

    private String joinNow(UUID roomId, UUID player, String slot) throws IOException {
        requireNoActiveRoom(player, roomId);
        ArenaRoom room = requireRoom(roomId);
        ArenaRoom updated = player.equals(room.occupant(slot)) ? room : room.copy();
        updated.join(player, slot);
        if (updated.revision() != room.revision()) persist(updated);
        return "已加入竞技房间 " + roomId + " 的 " + slot + "。";
    }

    void leave(UUID roomId, UUID player, Consumer<String> reply) {
        leave(roomId, ArenaCommandActor.trusted(player), reply);
    }

    void leave(UUID roomId, ArenaCommandActor actor, Consumer<String> reply) {
        execute(actor, reply, () -> leaveNow(roomId, actor.id()));
    }

    private String leaveNow(UUID roomId, UUID player) throws IOException {
        ArenaRoom room = requireRoom(roomId);
        if (room.host().equals(player)) {
            if (room.started()) throw new IllegalStateException("房主需等待对局结束，或使用 stop 停止对局");
            deleteRoom(roomId);
            rooms.remove(roomId);
            return "房间已关闭。";
        }
        ArenaRoom updated = room.copy();
        updated.leave(player);
        persist(updated);
        return "已离开竞技房间 " + roomId + "。";
    }

    void kick(UUID roomId, UUID host, UUID target, Consumer<String> reply) {
        kick(roomId, ArenaCommandActor.trusted(host), target, reply);
    }

    void kick(UUID roomId, ArenaCommandActor actor, UUID target, Consumer<String> reply) {
        execute(actor, reply, () -> kickNow(roomId, actor.id(), target));
    }

    private String kickNow(UUID roomId, UUID host, UUID target) throws IOException {
        ArenaRoom updated = requireRoom(roomId).copy();
        updated.kick(host, target);
        persist(updated);
        return "已移除玩家 " + target + " 的座位。";
    }

    void startRoom(UUID roomId, UUID host, Consumer<String> reply) {
        startRoom(roomId, ArenaCommandActor.trusted(host), reply);
    }

    void startRoom(UUID roomId, ArenaCommandActor actor, Consumer<String> reply) {
        execute(actor, reply, () -> startRoomNow(roomId, actor.id()));
    }

    private String startRoomNow(UUID roomId, UUID host) throws IOException {
        ArenaRoom updated = requireRoom(roomId).copy();
        updated.start(host, environment.clock().getAsLong());
        persist(updated);
        String message = "竞技对局开始。使用 /genesis arena act " + roomId + " " + updated.tick()
                + " wait 提交单位动作；未提交动作将在 30 秒后视为等待。";
        notifyParticipants(updated, host, message);
        return message;
    }

    void act(UUID roomId, UUID player, long expectedTick, Action action, Consumer<String> reply) {
        act(roomId, ArenaCommandActor.trusted(player), expectedTick, action, reply);
    }

    void act(UUID roomId, ArenaCommandActor actor, long expectedTick, Action action, Consumer<String> reply) {
        execute(actor, reply, () -> actNow(roomId, actor.id(), expectedTick, action));
    }

    private String actNow(UUID roomId, UUID player, long expectedTick, Action action) throws IOException {
        ArenaRoom room = requireRoom(roomId);
        Action previous = room.pendingFor(player);
        ArenaRoom updated = previous != null && previous == action ? room : room.copy();
        if (updated.submit(player, expectedTick, action, environment.clock().getAsLong())) persist(updated);
        Snapshot snapshot = updated.snapshot();
        String state = format(snapshot);
        if (snapshot.tick() != expectedTick) notifyParticipants(updated, player, format(updated, state));
        return snapshot.outcome() == Outcome.ACTIVE
                ? state + " | revision " + updated.revision() + " | 已提交本回合动作 " + updated.submittedCount() + "/" + updated.seatCount()
                : state;
    }

    void status(UUID roomId, UUID actor, Consumer<String> reply) {
        status(roomId, ArenaCommandActor.trusted(actor), reply);
    }

    void status(UUID roomId, ArenaCommandActor actor, Consumer<String> reply) {
        execute(actor, reply, () -> formatFor(requireRoom(roomId), actor.id()));
    }

    void roster(UUID roomId, UUID actor, int page, Consumer<String> reply) {
        roster(roomId, ArenaCommandActor.trusted(actor), page, reply);
    }

    void roster(UUID roomId, ArenaCommandActor actor, int page, Consumer<String> reply) {
        execute(actor, reply, () -> formatRoster(requireRoom(roomId), page));
    }

    void spectate(UUID roomId, UUID actor, Consumer<String> reply) {
        spectate(roomId, ArenaCommandActor.trusted(actor), reply);
    }

    void spectate(UUID roomId, ArenaCommandActor actor, Consumer<String> reply) {
        execute(actor, reply, () -> formatSpectator(requireRoom(roomId)));
    }

    void spectate(UUID roomId, UUID actor, int x, int y, Consumer<String> reply) {
        spectate(roomId, ArenaCommandActor.trusted(actor), x, y, reply);
    }

    void spectate(UUID roomId, ArenaCommandActor actor, int x, int y, Consumer<String> reply) {
        execute(actor, reply, () -> formatSpectator(requireRoom(roomId), x, y));
    }

    void listRooms(UUID actor, int page, Consumer<String> reply) {
        listRooms(ArenaCommandActor.trusted(actor), page, reply);
    }

    void listRooms(ArenaCommandActor actor, int page, Consumer<String> reply) {
        execute(actor, reply, () -> listRoomsNow(page));
    }

    private String listRoomsNow(int page) throws IOException {
        return formatRooms(rooms.values(), page);
    }

    static String formatRooms(Collection<ArenaRoom> rooms, int page) {
        List<ArenaRoom> ordered = new ArrayList<>(rooms);
        ordered.sort((first, second) -> RelayRetryTiming.compareIds(first.id(), second.id()));
        int pages = Math.max(1, Math.ceilDiv(ordered.size(), ROOMS_PER_PAGE));
        if (page < 1 || page > pages) throw new IllegalArgumentException("房间页码须为 1.." + pages);
        // A fixed small page and summary rows keep all room IDs within the relay byte limit,
        // including maximum-length design/team names and completed 64-unit matches.
        List<String> listed = ordered.stream().skip((long) (page - 1) * ROOMS_PER_PAGE).limit(ROOMS_PER_PAGE)
                .map(ArenaMatchService::formatLobby).toList();
        return listed.isEmpty() ? "当前没有竞技房间。"
                : "竞技房间 " + page + "/" + pages + "\n" + String.join("\n", listed);
    }

    void stop(UUID roomId, UUID host, Consumer<String> reply) {
        stop(roomId, ArenaCommandActor.trusted(host), reply);
    }

    void stop(UUID roomId, ArenaCommandActor actor, Consumer<String> reply) {
        execute(actor, reply, () -> stopNow(roomId, actor.id()));
    }

    private String stopNow(UUID roomId, UUID host) throws IOException {
        ArenaRoom room = requireRoom(roomId);
        room.requireHost(host);
        deleteRoom(roomId);
        rooms.remove(roomId);
        notifyParticipants(room, host, "竞技房间已停止。");
        return "竞技房间已停止并删除。";
    }

    boolean closeAll() {
        synchronized (lifecycle) {
            closing = true;
            requests.close();
            if (cluster != null) networkPolicy.updateCluster("", false);
            // Never interrupt an admitted commit. Queued operations observe closing before touching rooms.
            worker.shutdown();
            pendingRequests.forEach(this::release);
        }
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        try {
            if (worker.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS) && cleanupComplete) {
                synchronized (lifecycle) {
                    while (runningCallbacks != 0) {
                        long remaining = deadline - System.nanoTime();
                        if (remaining <= 0) break;
                        java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(lifecycle, remaining);
                    }
                    if (runningCallbacks == 0) return true;
                }
            }
            environment.logger().severe("Arena storage worker or callback exit was not confirmed; inspect saved rooms before restart");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            environment.logger().severe("Interrupted while waiting for the arena storage worker to stop");
        }
        return false;
    }

    private void refreshCluster() throws IOException {
        Map<UUID, ArenaRoom> pending = cluster.poll();
        if (pending != null) {
            Map<UUID, ArenaRoom> recovered = restoreRooms(pending, environment.clock().getAsLong());
            rooms.clear(); rooms.putAll(recovered);
            environment.logger().info("Arena cluster takeover | server=" + networkPolicy.serverId() + " | rooms=" + rooms.size());
        } else if (!cluster.ownsRooms()) rooms.clear();
        networkPolicy.updateCluster(closing ? "" : cluster.owner(), !closing && cluster.ownsRooms());
        restored = true;
    }

    private void clusterUnavailable(IOException failure) {
        cluster.abandon(); rooms.clear(); restored = false;
        networkPolicy.updateCluster("", false);
        if (environment.clock().getAsLong() - lastClusterWarning >= 10_000_000_000L) {
            environment.logger().warning("Arena cluster paused; ownership/state must be reloaded: " + failure.getMessage());
            lastClusterWarning = environment.clock().getAsLong();
        }
    }

    private void saveRoom(ArenaRoom room) throws IOException {
        if (cluster == null) store.save(room.checkpoint()); else cluster.save(room.checkpoint(), releases);
    }

    private void deleteRoom(UUID id) throws IOException {
        if (cluster == null) store.delete(id); else cluster.delete(id);
    }

    private List<PendingRoom> readPendingRooms() {
        try {
            List<PendingRoom> pending = new ArrayList<>();
            List<ArenaRoom.Data> saved = store.loadAll();
            networkPolicy.requireStoredRoomsAllowed(saved.size());
            for (ArenaRoom.Data data : saved) {
                ArenaRuleset ruleset = releases.findExact(data.release())
                        .filter(ArenaRuleset.class::isInstance).map(ArenaRuleset.class::cast)
                        .orElseThrow(() -> new IOException("Published arena release is missing: " + data.release().id()));
                pending.add(new PendingRoom(data, ruleset));
            }
            return List.copyOf(pending);
        } catch (IOException | IllegalStateException failure) {
            throw new CompletionException(failure);
        }
    }

    private void restore(List<PendingRoom> pending, Throwable loadFailure) {
        if (closing) return;
        try {
            if (loadFailure != null) {
                Throwable cause = loadFailure.getCause() == null ? loadFailure : loadFailure.getCause();
                throw new IllegalStateException(cause.getMessage(), cause);
            }
            rooms.putAll(restoreRooms(pending, environment.clock().getAsLong()));
        } catch (IOException | IllegalArgumentException | IllegalStateException failure) {
            restoreError = failure.getMessage();
            environment.logger().severe("Cannot restore arena rooms: " + restoreError);
        } finally {
            restored = true;
        }
    }

    static Map<UUID, ArenaRoom> restoreRooms(List<PendingRoom> pending, long now) throws IOException {
        Map<UUID, ArenaRoom> restoredRooms = new HashMap<>();
        var participants = new HashSet<UUID>();
        for (PendingRoom roomData : pending) {
            ArenaRoom room = ArenaRoom.restore(roomData.data(), roomData.ruleset(), now);
            if (restoredRooms.putIfAbsent(room.id(), room) != null)
                throw new IOException("Duplicate arena match ID");
            if (!room.finished()) {
                for (UUID player : room.participants()) {
                    if (!participants.add(player))
                        throw new IOException("A player was assigned to multiple active arena rooms");
                }
            }
        }
        return restoredRooms;
    }

    /** Resume the already validated takeover rooms at the service's current time. */
    static Map<UUID, ArenaRoom> restoreRooms(Map<UUID, ArenaRoom> recovered, long now) {
        for (ArenaRoom room : recovered.values()) room.resetTurnDeadline(now);
        return recovered;
    }

    private void expireTurns() {
        if (closing || !restored || restoreError != null || !networkPolicy.hostsRooms()) return;
        if (cluster == null) {
            try { store.requireAvailable(); }
            catch (ArenaRoomStore.CommitUncertainException paused) { return; }
        }
        for (ArenaRoom room : rooms.values()) {
            if (closing) break;
            long now = environment.clock().getAsLong();
            if (!room.due(now)) continue;
            try {
                ArenaRoom updated = room.copy();
                updated.expire(now);
                persist(updated);
                notifyParticipants(updated, null, format(updated));
            } catch (IOException | IllegalArgumentException | IllegalStateException failure) {
                environment.logger().warning((failure instanceof ArenaRoomStore.CommitUncertainException
                        ? "Arena room storage paused during timeout for " : "Arena turn timeout was not committed for ") + room.id()
                        + ": " + failure.getMessage());
                if (cluster != null && failure instanceof IOException io) { clusterUnavailable(io); break; }
                if (failure instanceof ArenaRoomStore.CommitUncertainException) break;
            }
        }
    }

    private void requireNoActiveRoom(UUID player) {
        requireNoActiveRoom(player, null);
    }

    private void requireNoActiveRoom(UUID player, UUID exceptRoom) {
        if (rooms.values().stream().anyMatch(room -> !room.id().equals(exceptRoom)
                && !room.finished() && room.includes(player)))
            throw new IllegalStateException("你已经参加另一场竞技对局");
    }

    private ArenaRoom requireRoom(UUID id) {
        ArenaRoom room = rooms.get(id);
        if (room == null) throw new IllegalArgumentException("找不到该竞技房间");
        return room;
    }

    private void persist(ArenaRoom room) throws IOException {
        saveRoom(room);
        rooms.put(room.id(), room);
    }

    void executeRelayed(UUID actor, ArenaRelayCommand command, long expiresAtMillis, Consumer<String> reply) {
        executeRelayed(ArenaCommandActor.trusted(actor), command, expiresAtMillis, reply);
    }

    void executeRelayed(ArenaCommandActor actor, ArenaRelayCommand command, long expiresAtMillis, Consumer<String> reply) {
        execute(actor, reply, () -> {
            if (System.currentTimeMillis() >= expiresAtMillis)
                return "远程竞技请求已过期；请查询房间当前状态。";
            if (command.verb().equals("rooms")) return listRoomsNow(command.page());
            ArenaRoom room = requireRoom(command.roomId());
            if (!List.of("act", "match", "roster", "spectate").contains(command.verb())) room.requireRevision(command.expected());
            return switch (command.verb()) {
                case "match" -> formatFor(room, actor.id());
                case "roster" -> formatRoster(room, command.page());
                case "spectate" -> command.viewport() == null ? formatSpectator(room)
                        : formatSpectator(room, command.viewport().x(), command.viewport().y());
                case "join" -> joinNow(room.id(), actor.id(), command.slot());
                case "leave" -> leaveNow(room.id(), actor.id());
                case "kick" -> kickNow(room.id(), actor.id(), command.target());
                case "ready" -> startRoomNow(room.id(), actor.id());
                case "act" -> actNow(room.id(), actor.id(), command.expected(), command.action());
                case "stop" -> stopNow(room.id(), actor.id());
                default -> throw new IllegalArgumentException("Unsupported remote arena command");
            };
        }, true);
    }

    private void execute(ArenaCommandActor actor, Consumer<String> reply, Operation operation) {
        execute(actor, reply, operation, false);
    }

    private void execute(ArenaCommandActor actor, Consumer<String> reply, Operation operation, boolean relayed) {
        PlayerRequestGate.Permit permit = requests.tryAcquire(actor.id());
        if (permit == null) {
            reply.accept(relayed ? null : "竞技请求过于频繁或队列繁忙，请稍后重试。");
            return;
        }
        pendingRequests.add(permit);
        long enqueued = environment.clock().getAsLong();
        Runnable work = () -> {
            boolean dispatched = false;
            try {
                if (closing) return;
                if (environment.clock().getAsLong() - enqueued >= 30_000_000_000L) {
                    callback(() -> reply.accept("竞技请求在队列中已过期，请查询房间状态后重试。"), () -> release(permit));
                    dispatched = true;
                    return;
                }
                String message;
                if (cluster != null && !closing && restoreError == null) {
                    try { refreshCluster(); }
                    catch (IOException failure) { clusterUnavailable(failure); }
                }
                if (closing) {
                    message = "竞技房间服务正在关闭。";
                } else if (!restored) {
                    message = relayed ? null : "竞技房间仍在恢复，请稍后重试。";
                } else if (restoreError != null) {
                    message = relayed && cluster != null ? null : "竞技房间未能恢复：" + restoreError;
                } else if (relayed && cluster != null && !networkPolicy.hostsRooms()) {
                    message = null;
                } else {
                    try {
                        actor.authorize();
                        if (closing) throw new IllegalStateException("竞技房间服务正在关闭。");
                        if (environment.clock().getAsLong() - enqueued >= PlayerRequestGate.MAX_QUEUE_NANOS)
                            throw new IllegalStateException("竞技请求在权限检查期间已过期，请查询房间状态后重试。");
                        networkPolicy.requireHosting();
                        if (cluster == null) store.requireAvailable();
                        message = operation.run();
                    } catch (IOException failure) {
                        environment.logger().warning((failure instanceof ArenaRoomStore.CommitUncertainException
                                ? "Arena room storage paused: " : "Arena room state was not committed: ") + failure.getMessage());
                        if (cluster != null) clusterUnavailable(failure);
                        message = relayed ? null : cluster != null
                                ? "竞技集群提交结果待复核；恢复后请先查询房间状态。"
                                : ArenaRoomStore.failureMessage(failure);
                    } catch (IllegalArgumentException | IllegalStateException | SecurityException failure) {
                        message = "竞技操作未完成：" + failure.getMessage();
                    }
                }
                String completed = message;
                callback(() -> reply.accept(completed), () -> release(permit));
                dispatched = true;
            } catch (RuntimeException | LinkageError failure) {
                workerFailed(failure);
                callback(() -> reply.accept(relayed ? null : "竞技房间服务发生内部错误；请检查存档并重启后查询房间状态。"),
                        () -> release(permit));
                dispatched = true;
            } finally { if (!dispatched) release(permit); }
        };
        try {
            executeWorker(work);
        } catch (java.util.concurrent.RejectedExecutionException failure) {
            release(permit);
            reply.accept(relayed ? null : "竞技请求队列繁忙或服务正在关闭，请稍后重试。");
        }
    }

    private void release(PlayerRequestGate.Permit permit) {
        permit.close();
        pendingRequests.remove(permit);
    }

    private void callback(Runnable work) {
        callback(work, () -> { });
    }

    private void callback(Runnable work, Runnable finished) {
        boolean scheduled = false;
        try {
            if (!closing) {
                environment.scheduler().accept(() -> {
                    synchronized (lifecycle) {
                        if (closing) { finished.run(); return; }
                        runningCallbacks++;
                    }
                    try { work.run(); }
                    finally {
                        finished.run();
                        synchronized (lifecycle) { runningCallbacks--; lifecycle.notifyAll(); }
                    }
                });
                scheduled = true;
            }
        } catch (java.util.concurrent.RejectedExecutionException | org.bukkit.plugin.IllegalPluginAccessException ignored) {
            // Plugin stopped during IO completion; release admission even when no reply can be delivered.
        } finally { if (!scheduled) finished.run(); }
    }

    private void notifyParticipants(ArenaRoom room, UUID caller, String message) {
        var participants = room.participants();
        callback(() -> notifyParticipantsNow(participants, caller, message));
    }

    private void notifyParticipantsNow(java.util.Set<UUID> participants, UUID caller, String message) {
        for (UUID playerId : participants) {
            if (playerId.equals(caller)) continue;
            remoteNotifications.accept(playerId, message);
            environment.notification().accept(playerId, message);
        }
    }

    record Environment(Consumer<Runnable> scheduler, Consumer<Runnable> maintenance,
                       BiConsumer<UUID, String> notification, Logger logger, LongSupplier clock) {
        Environment {
            Objects.requireNonNull(scheduler); Objects.requireNonNull(maintenance);
            Objects.requireNonNull(notification); Objects.requireNonNull(logger); Objects.requireNonNull(clock);
        }

        static Environment forPlugin(JavaPlugin plugin, boolean clustered) {
            return new Environment(work -> plugin.getServer().getGlobalRegionScheduler().execute(plugin, work),
                    work -> plugin.getServer().getGlobalRegionScheduler().runAtFixedRate(plugin,
                            task -> work.run(), clustered ? 1 : 20, 20),
                    (playerId, message) -> {
                        var player = plugin.getServer().getPlayer(playerId);
                        if (player != null) player.getScheduler().run(plugin, task -> {
                            if (player.hasPermission("stargenesis.arena")) player.sendMessage(Component.text(message));
                        }, () -> { });
                    }, plugin.getLogger(), System::nanoTime);
        }
    }

    private static String formatLobby(ArenaRoom room) {
        Snapshot snapshot = room.snapshot();
        return room.id() + " | " + snapshot.rulesetId() + "@" + snapshot.rulesetVersion()
                + " | " + room.seatCount() + "/" + room.slots().size() + " 座位 | revision " + room.revision()
                + (room.finished() ? " | tick " + snapshot.tick() + " | " + snapshot.outcome() + " 已结束"
                : room.started() ? " | tick " + snapshot.tick() + " 对局中" : " | 等待房主开始");
    }

    private static String format(ArenaRoom room) {
        return format(room, format(room.snapshot()));
    }

    private static String format(ArenaRoom room, String state) {
        String turn = room.started() && !room.finished()
                ? " | 动作 " + room.submittedCount() + "/" + room.seatCount() : "";
        return room.id() + " | " + state + " | revision " + room.revision() + turn;
    }

    private static String formatFor(ArenaRoom room, UUID actor) {
        String seat = room.unitFor(actor);
        Action pending = room.pendingFor(actor);
        return "你的座位 " + (seat == null ? "未入座" : seat)
                + " | 你的待提交动作 " + (pending == null ? "无" : pending.name().toLowerCase(Locale.ROOT))
                + " | " + format(room);
    }

    /** Public seats only; never include another player's locked action or its submission status. */
    static String formatRoster(ArenaRoom room, int page) {
        var slots = room.slots();
        int pages = Math.ceilDiv(slots.size(), SEATS_PER_PAGE);
        if (page < 1 || page > pages) throw new IllegalArgumentException("席位页码须为 1.." + pages);
        String phase = room.finished() ? "已结束" : room.started() ? "对局中，席位已锁定" : "等待加入";
        StringBuilder output = new StringBuilder("竞技席位 ").append(page).append('/').append(pages)
                .append(" | ").append(room.id()).append(" | revision ").append(room.revision())
                .append(" | ").append(phase).append(" | 已入座 ").append(room.seatCount()).append('/').append(slots.size())
                .append(" | 房主 ").append(room.host());
        int firstSlot = (page - 1) * SEATS_PER_PAGE;
        int lastSlot = Math.min(slots.size(), firstSlot + SEATS_PER_PAGE);
        int index = 0;
        for (String slot : slots) {
            if (index++ < firstSlot) continue;
            UUID occupant = room.occupant(slot);
            output.append('\n').append(slot).append(" | ").append(occupant == null ? "空闲" : occupant);
            if (room.host().equals(occupant)) output.append(" | 房主");
            if (index == lastSlot) break;
        }
        return output.toString();
    }

    static String formatSpectator(ArenaRoom room) {
        Snapshot snapshot = room.snapshot();
        int centerX = snapshot.units().isEmpty() ? snapshot.width() / 2 : snapshot.units().getFirst().x();
        int centerY = snapshot.units().isEmpty() ? snapshot.height() / 2 : snapshot.units().getFirst().y();
        return formatSpectator(room, centerX, centerY);
    }

    static String formatSpectator(ArenaRoom room, int centerX, int centerY) {
        Snapshot snapshot = room.snapshot();
        if (centerX < 0 || centerX >= snapshot.width() || centerY < 0 || centerY >= snapshot.height())
            throw new IllegalArgumentException("观战坐标须在 x=0.." + (snapshot.width() - 1)
                    + "、y=0.." + (snapshot.height() - 1) + " 范围内。");
        int width = Math.min(5, snapshot.width());
        int height = Math.min(3, snapshot.height());
        int left = Math.max(0, Math.min(snapshot.width() - width, centerX - width / 2));
        int top = Math.max(0, Math.min(snapshot.height() - height, centerY - height / 2));
        Map<String, Character> symbols = new java.util.TreeMap<>();
        int other = 0;
        for (ArenaMatchWorld.TeamScore team : snapshot.teams()) {
            char symbol = switch (team.id()) {
                case "red" -> 'R';
                case "blue" -> 'B';
                default -> "ACDEFGHI".charAt(other++);
            };
            symbols.put(team.id(), symbol);
        }
        char[] viewport = new char[width * height];
        Arrays.fill(viewport, '.');
        for (ArenaMatchWorld.ObjectiveState objective : snapshot.objectives()) {
            int x = objective.cell().x() - left;
            int y = objective.cell().y() - top;
            if (x >= 0 && x < width && y >= 0 && y < height) viewport[y * width + x] = 'o';
        }
        for (var obstacle : snapshot.obstacles()) {
            int x = obstacle.x() - left;
            int y = obstacle.y() - top;
            if (x >= 0 && x < width && y >= 0 && y < height) viewport[y * width + x] = '#';
        }
        List<ArenaMatchWorld.Unit> units = snapshot.units();
        for (int index = units.size() - 1; index >= 0; index--) {
            ArenaMatchWorld.Unit unit = units.get(index);
            int x = unit.x() - left;
            int y = unit.y() - top;
            if (x >= 0 && x < width && y >= 0 && y < height) viewport[y * width + x] = symbols.get(unit.teamId());
        }
        StringBuilder output = new StringBuilder("观战 | ").append(snapshot.rulesetId()).append('@')
                .append(snapshot.rulesetVersion()).append(" | ").append(formatSummary(snapshot))
                .append(" | hash ").append(snapshot.stateHash(), 0, 12)
                .append(" | revision ").append(room.revision()).append(" | 座位 ").append(room.seatCount()).append('/').append(room.slots().size())
                .append(" | 视窗 x=").append(left).append("..").append(left + width - 1)
                .append(" y=").append(top).append("..").append(top + height - 1);
        for (int y = 0; y < height; y++) {
            output.append('\n');
            output.append(viewport, y * width, width);
        }
        output.append("\n图例 . 空格 # 障碍 o 目标 | ");
        output.append(symbols.entrySet().stream().map(entry -> entry.getValue() + "=" + entry.getKey()).toList());
        return output.toString();
    }

    private static String format(Snapshot snapshot) {
        return formatSummary(snapshot)
                + " | 单位 " + snapshot.units().stream().map(ArenaMatchService::formatUnit).toList()
                + " | hash " + snapshot.stateHash().substring(0, 12);
    }

    private static String formatSummary(Snapshot snapshot) {
        return "tick " + snapshot.tick() + "/" + snapshot.durationSteps() + " | " + snapshot.outcome()
                + (snapshot.winners().isEmpty() ? "" : " " + snapshot.winners())
                + " | " + snapshot.teams().stream().map(ArenaMatchService::formatTeam).toList();
    }

    private static String formatTeam(ArenaMatchWorld.TeamScore team) {
        return team.id() + " 控点=" + team.controlledObjectives() + " 积分=" + team.objectivePoints();
    }

    private static String formatUnit(ArenaMatchWorld.Unit unit) {
        return unit.id() + "@(" + unit.x() + "," + unit.y() + ")";
    }

    static Action parseAction(String value) {
        try {
            return Action.valueOf(Objects.requireNonNull(value, "action").toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException | NullPointerException failure) {
            throw new IllegalArgumentException("动作须为 wait、north、east、south 或 west。", failure);
        }
    }

    @FunctionalInterface
    private interface Operation { String run() throws IOException; }

    record PendingRoom(ArenaRoom.Data data, ArenaRuleset ruleset) { }
}
