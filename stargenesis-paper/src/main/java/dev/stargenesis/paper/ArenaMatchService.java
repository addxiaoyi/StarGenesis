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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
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
    private final java.util.concurrent.ThreadPoolExecutor clusterWorker;
    private final java.util.concurrent.atomic.AtomicBoolean maintenanceQueued = new java.util.concurrent.atomic.AtomicBoolean();
    private long lastClusterWarning;
    private final Map<UUID, ArenaRoom> rooms = new HashMap<>();
    private volatile String restoreError;
    private volatile boolean restored;
    private volatile boolean closing;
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
        clusterWorker = cluster == null ? null : new java.util.concurrent.ThreadPoolExecutor(1, 1, 0,
                java.util.concurrent.TimeUnit.MILLISECONDS, new java.util.concurrent.ArrayBlockingQueue<>(256),
                Thread.ofPlatform().daemon().name("StarGenesis-arena-cluster").factory(),
                new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
    }

    void start() {
        if (cluster != null) {
            clusterWorker.execute(() -> {
                try { networkPolicy.requireStoredRoomsAllowed(store.loadAll().size()); restored = true; }
                catch (IOException | IllegalArgumentException | IllegalStateException failure) {
                    restoreError = failure.getMessage(); restored = true;
                    environment.logger().severe("Cannot enable arena cluster with local room state: " + restoreError);
                }
            });
            environment.maintenance().accept(() -> {
                if (closing || !maintenanceQueued.compareAndSet(false, true)) return;
                try { clusterWorker.execute(() -> {
                    try { if (restoreError == null && !closing) { refreshCluster(); expireTurns(); } }
                    catch (IOException failure) { clusterUnavailable(failure); }
                    finally { maintenanceQueued.set(false); }
                }); } catch (java.util.concurrent.RejectedExecutionException ignored) { maintenanceQueued.set(false); }
            });
            return;
        }
        CompletableFuture.supplyAsync(this::readPendingRooms).whenComplete((pending, failure) ->
                environment.scheduler().accept(() -> restore(pending, failure)));
        environment.maintenance().accept(this::expireTurns);
    }

    void setRemoteNotifications(java.util.function.BiConsumer<UUID, String> notifications) {
        remoteNotifications = Objects.requireNonNull(notifications);
    }

    void createRoom(UUID host, DesignDependency reference, Consumer<String> reply) {
        execute(host, reply, () -> {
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
        execute(player, reply, () -> joinNow(roomId, player, slot));
    }

    private String joinNow(UUID roomId, UUID player, String slot) throws IOException {
        requireNoActiveRoom(player, roomId);
        ArenaRoom room = requireRoom(roomId);
        ArenaRoom updated = room.copy();
        updated.join(player, slot);
        if (updated.revision() != room.revision()) persist(updated);
        return "已加入竞技房间 " + roomId + " 的 " + slot + "。";
    }

    void leave(UUID roomId, UUID player, Consumer<String> reply) {
        execute(player, reply, () -> leaveNow(roomId, player));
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
        execute(host, reply, () -> kickNow(roomId, host, target));
    }

    private String kickNow(UUID roomId, UUID host, UUID target) throws IOException {
        ArenaRoom updated = requireRoom(roomId).copy();
        updated.kick(host, target);
        persist(updated);
        return "已移除玩家 " + target + " 的座位。";
    }

    void startRoom(UUID roomId, UUID host, Consumer<String> reply) {
        execute(host, reply, () -> startRoomNow(roomId, host));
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
        execute(player, reply, () -> actNow(roomId, player, expectedTick, action));
    }

    private String actNow(UUID roomId, UUID player, long expectedTick, Action action) throws IOException {
        ArenaRoom updated = requireRoom(roomId).copy();
        if (updated.submit(player, expectedTick, action, environment.clock().getAsLong())) persist(updated);
        Snapshot snapshot = updated.snapshot();
        if (snapshot.tick() != expectedTick) notifyParticipants(updated, player, format(updated));
        return snapshot.outcome() == Outcome.ACTIVE
                ? format(snapshot) + " | revision " + updated.revision() + " | 已提交本回合动作 " + updated.submittedCount() + "/" + updated.seats().size()
                : format(snapshot);
    }

    void status(UUID roomId, UUID actor, Consumer<String> reply) {
        execute(actor, reply, () -> formatFor(requireRoom(roomId), actor));
    }

    void roster(UUID roomId, UUID actor, int page, Consumer<String> reply) {
        execute(actor, reply, () -> formatRoster(requireRoom(roomId), page));
    }

    void spectate(UUID roomId, UUID actor, Consumer<String> reply) {
        execute(actor, reply, () -> formatSpectator(requireRoom(roomId)));
    }

    void spectate(UUID roomId, UUID actor, int x, int y, Consumer<String> reply) {
        execute(actor, reply, () -> formatSpectator(requireRoom(roomId), x, y));
    }

    void listRooms(UUID actor, int page, Consumer<String> reply) {
        execute(actor, reply, () -> listRoomsNow(page));
    }

    private String listRoomsNow(int page) throws IOException {
        return formatRooms(new ArrayList<>(rooms.values()), page);
    }

    static String formatRooms(List<ArenaRoom> rooms, int page) {
        List<ArenaRoom> ordered = rooms.stream()
                .sorted((first, second) -> first.id().toString().compareTo(second.id().toString())).toList();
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
        execute(host, reply, () -> stopNow(roomId, host));
    }

    private String stopNow(UUID roomId, UUID host) throws IOException {
        ArenaRoom room = requireRoom(roomId);
        room.requireHost(host);
        deleteRoom(roomId);
        rooms.remove(roomId);
        notifyParticipants(room, host, "竞技房间已停止。");
        return "竞技房间已停止并删除。";
    }

    void closeAll() {
        closing = true;
        requests.close();
        if (clusterWorker != null) {
            networkPolicy.updateCluster("", false);
            clusterWorker.getQueue().clear();
            clusterWorker.execute(() -> { networkPolicy.updateCluster("", false); cluster.close(); });
            clusterWorker.shutdown();
        }
    }

    private void refreshCluster() throws IOException {
        List<PendingRoom> pending = cluster.poll();
        if (pending != null) {
            Map<UUID, ArenaRoom> recovered = restoreRooms(pending, environment.clock().getAsLong());
            rooms.clear(); rooms.putAll(recovered);
            environment.logger().info("Arena cluster takeover | server=" + networkPolicy.serverId() + " | rooms=" + rooms.size());
        } else if (!cluster.ownsRooms()) rooms.clear();
        networkPolicy.updateCluster(cluster.owner(), cluster.ownsRooms());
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

    private void expireTurns() {
        if (closing || !restored || restoreError != null || !networkPolicy.hostsRooms()) return;
        if (cluster == null) {
            try { store.requireAvailable(); }
            catch (ArenaRoomStore.CommitUncertainException paused) { return; }
        }
        long now = environment.clock().getAsLong();
        for (ArenaRoom room : List.copyOf(rooms.values())) {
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
        execute(actor, reply, () -> {
            if (System.currentTimeMillis() >= expiresAtMillis)
                return "远程竞技请求已过期；请查询房间当前状态。";
            if (command.verb().equals("rooms")) return listRoomsNow(command.page());
            ArenaRoom room = requireRoom(command.roomId());
            if (!List.of("act", "match", "roster", "spectate").contains(command.verb())) room.requireRevision(command.expected());
            return switch (command.verb()) {
                case "match" -> formatFor(room, actor);
                case "roster" -> formatRoster(room, command.page());
                case "spectate" -> command.viewport() == null ? formatSpectator(room)
                        : formatSpectator(room, command.viewport().x(), command.viewport().y());
                case "join" -> joinNow(room.id(), actor, command.slot());
                case "leave" -> leaveNow(room.id(), actor);
                case "kick" -> kickNow(room.id(), actor, command.target());
                case "ready" -> startRoomNow(room.id(), actor);
                case "act" -> actNow(room.id(), actor, command.expected(), command.action());
                case "stop" -> stopNow(room.id(), actor);
                default -> throw new IllegalArgumentException("Unsupported remote arena command");
            };
        }, true);
    }

    private void execute(UUID actor, Consumer<String> reply, Operation operation) {
        execute(actor, reply, operation, false);
    }

    private void execute(UUID actor, Consumer<String> reply, Operation operation, boolean relayed) {
        PlayerRequestGate.Permit permit = requests.tryAcquire(actor);
        if (permit == null) {
            reply.accept(relayed ? null : "竞技请求过于频繁或队列繁忙，请稍后重试。");
            return;
        }
        long enqueued = environment.clock().getAsLong();
        Runnable work = () -> {
            try (permit) {
                if (environment.clock().getAsLong() - enqueued >= 30_000_000_000L) {
                    callback(() -> reply.accept("竞技请求在队列中已过期，请查询房间状态后重试。"));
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
                    message = "竞技房间未能恢复：" + restoreError;
                } else if (relayed && cluster != null && !networkPolicy.hostsRooms()) {
                    message = null;
                } else {
                    try {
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
                if (cluster == null) reply.accept(message);
                else { String completed = message; callback(() -> reply.accept(completed)); }
            }
        };
        try {
            if (clusterWorker == null) environment.scheduler().accept(work);
            else clusterWorker.execute(work);
        } catch (java.util.concurrent.RejectedExecutionException | org.bukkit.plugin.IllegalPluginAccessException failure) {
            permit.close();
            reply.accept(relayed ? null : "竞技请求队列繁忙或服务正在关闭，请稍后重试。");
        }
    }

    private void callback(Runnable work) {
        if (!closing) {
            try { environment.scheduler().accept(() -> { if (!closing) work.run(); }); }
            catch (org.bukkit.plugin.IllegalPluginAccessException ignored) { /* Plugin stopped during IO completion. */ }
        }
    }

    private void notifyParticipants(ArenaRoom room, UUID caller, String message) {
        if (cluster != null) { callback(() -> notifyParticipantsNow(room, caller, message)); return; }
        notifyParticipantsNow(room, caller, message);
    }

    private void notifyParticipantsNow(ArenaRoom room, UUID caller, String message) {
        for (UUID playerId : room.participants()) {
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
                + " | " + room.occupied().size() + "/" + room.slots().size() + " 座位 | revision " + room.revision()
                + (room.finished() ? " | tick " + snapshot.tick() + " | " + snapshot.outcome() + " 已结束"
                : room.started() ? " | tick " + snapshot.tick() + " 对局中" : " | 等待房主开始");
    }

    private static String format(ArenaRoom room) {
        String turn = room.started() && !room.finished()
                ? " | 动作 " + room.submittedCount() + "/" + room.seats().size() : "";
        return room.id() + " | " + format(room.snapshot()) + " | revision " + room.revision() + turn;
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
        List<String> slots = room.slots().stream().sorted().toList();
        int pages = Math.ceilDiv(slots.size(), SEATS_PER_PAGE);
        if (page < 1 || page > pages) throw new IllegalArgumentException("席位页码须为 1.." + pages);
        Map<String, UUID> seats = room.seats();
        String phase = room.finished() ? "已结束" : room.started() ? "对局中，席位已锁定" : "等待加入";
        StringBuilder output = new StringBuilder("竞技席位 ").append(page).append('/').append(pages)
                .append(" | ").append(room.id()).append(" | revision ").append(room.revision())
                .append(" | ").append(phase).append(" | 已入座 ").append(seats.size()).append('/').append(slots.size())
                .append(" | 房主 ").append(room.host());
        for (String slot : slots.stream().skip((long) (page - 1) * SEATS_PER_PAGE).limit(SEATS_PER_PAGE).toList()) {
            UUID occupant = seats.get(slot);
            output.append('\n').append(slot).append(" | ").append(occupant == null ? "空闲" : occupant);
            if (room.host().equals(occupant)) output.append(" | 房主");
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
        StringBuilder output = new StringBuilder("观战 | ").append(snapshot.rulesetId()).append('@')
                .append(snapshot.rulesetVersion()).append(" | ").append(formatSummary(snapshot))
                .append(" | hash ").append(snapshot.stateHash(), 0, 12)
                .append(" | revision ").append(room.revision()).append(" | 座位 ").append(room.occupied().size()).append('/').append(room.slots().size())
                .append(" | 视窗 x=").append(left).append("..").append(left + width - 1)
                .append(" y=").append(top).append("..").append(top + height - 1);
        for (int y = top; y < top + height; y++) {
            output.append('\n');
            for (int x = left; x < left + width; x++) output.append(cellGlyph(snapshot, symbols, x, y));
        }
        output.append("\n图例 . 空格 # 障碍 o 目标 | ");
        output.append(symbols.entrySet().stream().map(entry -> entry.getValue() + "=" + entry.getKey()).toList());
        return output.toString();
    }

    private static char cellGlyph(Snapshot snapshot, Map<String, Character> symbols, int x, int y) {
        for (ArenaMatchWorld.Unit unit : snapshot.units())
            if (unit.x() == x && unit.y() == y) return symbols.get(unit.teamId());
        if (snapshot.obstacles().stream().anyMatch(cell -> cell.x() == x && cell.y() == y)) return '#';
        if (snapshot.objectives().stream().anyMatch(objective -> objective.cell().x() == x && objective.cell().y() == y)) return 'o';
        return '.';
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
