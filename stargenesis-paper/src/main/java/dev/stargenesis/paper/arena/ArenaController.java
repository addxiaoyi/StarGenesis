package dev.stargenesis.paper.arena;

import dev.stargenesis.api.design.DesignDependency;
import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.ArenaRulesetWorkspace;
import dev.stargenesis.sim.ArenaAction;
import dev.stargenesis.sim.ArenaMatchReplayVerifier;
import dev.stargenesis.sim.ArenaMatchView;
import dev.stargenesis.paper.runtime.CommandText;
import dev.stargenesis.paper.runtime.PersistentWorker;
import dev.stargenesis.paper.runtime.PlayerCommandAccess;
import dev.stargenesis.paper.runtime.PlayerCommandQueue;
import dev.stargenesis.paper.runtime.PlayerCommandQueue.Connection;
import dev.stargenesis.paper.arena.ArenaDraftSessions.Session;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.UUID;
import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.logging.Level;

/** Player-authorized arena ruleset draft, licensing and immutable publication workflow. */
public final class ArenaController implements Listener, AutoCloseable {
    private static final String PERMISSION = "stargenesis.arena", MANAGE = "stargenesis.arena.manage";
    private final Plugin plugin;
    private final ArenaRulesetStore store;
    private final ArenaMatchPersistence matches;
    private final ArenaDraftSessions drafts;
    private final ArenaInvitations invitations;
    private final ArenaMatchService matchService;
    private final PersistentWorker worker;
    private final PlayerCommandQueue commands;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicReference<PlayerCommandAccess> waiting = new AtomicReference<>();
    private final Duration permissionWait, queueWait;
    private final LongSupplier clock;

    public ArenaController(JavaPlugin plugin, ArenaRulesetStore store, java.nio.file.Path dataDirectory) throws IOException {
        this(plugin, store, PersistentWorker.commands("StarGenesis-Arena", dataDirectory, 128), dataDirectory);
        try { plugin.getServer().getPluginManager().registerEvents(this, plugin); }
        catch (RuntimeException | Error failure) { close(); throw failure; }
    }

    private ArenaController(Plugin plugin, ArenaRulesetStore store, PersistentWorker worker, java.nio.file.Path directory) throws IOException {
        this(plugin, store, worker, loadMatches(directory, worker), new ArenaInvitations());
    }

    private static ArenaMatchPersistence loadMatches(java.nio.file.Path directory, PersistentWorker worker) throws IOException {
        try { return new ArenaMatchPersistence(directory); }
        catch (IOException | RuntimeException | Error failure) { worker.close(); throw failure; }
    }

    ArenaController(Plugin plugin, ArenaRulesetStore store, PersistentWorker worker,
                    ArenaMatchPersistence matches, ArenaInvitations invitations) throws IOException {
        this(plugin, store, worker, matches, invitations, Duration.ofSeconds(5), Duration.ofSeconds(30), System::nanoTime);
    }

    ArenaController(Plugin plugin, ArenaRulesetStore store, PersistentWorker worker,
                    ArenaMatchPersistence matches, ArenaInvitations invitations,
                    Duration permissionWait, Duration queueWait, LongSupplier clock) throws IOException {
        this.plugin = plugin;
        this.store = store;
        this.worker = worker;
        this.matches = matches;
        this.invitations = invitations;
        this.permissionWait = permissionWait; this.queueWait = queueWait; this.clock = clock;
        drafts = new ArenaDraftSessions(store);
        try {
            matchService = new ArenaMatchService(store, matches);
            commands = new PlayerCommandQueue(worker, player -> {
                matchService.disconnected(player);
                invitations.cancel(player);
            }, online -> {
                matchService.retainOnline(online);
                invitations.retainOnline(online);
            });
            plugin.getServer().getOnlinePlayers().forEach(player -> commands.connected(player.getUniqueId()));
        } catch (IOException | RuntimeException | Error failure) { worker.close(); throw failure; }
    }

    public boolean handle(Player player, String[] args) {
        if (args.length > 0 && args[0].equalsIgnoreCase("match")) return match(player, args);
        Connection connection;
        try {
            if (closed.get() || !plugin.isEnabled() || !plugin.getServer().isOwnedByCurrentRegion(player)) return true;
            connection = commands.connection(player.getUniqueId());
        } catch (RuntimeException | LinkageError unavailable) { return true; }
        var access = capture(player, connection, false);
        if (access == null) return true;
        if (!access.authorized()) { access.denied(); return true; }
        return draft(new DraftCommand(connection.player(), access), args);
    }

    private boolean draft(DraftCommand player, String[] args) {
        if (args.length == 0) { help(player); return true; }
        try {
            switch (args[0].toLowerCase(Locale.ROOT)) {
                case "create" -> create(player, args);
                case "clone" -> clone(player, args);
                case "list" -> list(player, args);
                case "catalog" -> catalog(player, args);
                case "open" -> open(player, args);
                case "close" -> close(player, args);
                case "set" -> set(player, args);
                case "access" -> access(player, args);
                case "dep" -> dependency(player, args);
                case "undo" -> undo(player, args);
                case "preview" -> preview(player, args);
                case "save" -> save(player, args);
                case "publish" -> publish(player, args);
                case "review" -> review(player, args);
                default -> help(player);
            }
        } catch (IOException failure) {
            plugin.getLogger().log(Level.SEVERE, "Arena draft persistence failed for " + player.getUniqueId(), failure);
            player.sendMessage("Arena 操作未完成，存档未能读写；请稍后重试。");
        } catch (IllegalArgumentException | SecurityException | IllegalStateException failure) {
            player.sendMessage("Arena 操作未完成：" + failure.getMessage());
        } catch (RuntimeException failure) {
            plugin.getLogger().log(Level.WARNING, "Arena draft operation failed for " + player.getUniqueId(), failure);
            player.sendMessage("Arena 操作未完成；请联系管理员检查日志。");
        }
        return true;
    }

    /** Synchronous command context. Replies never extend an operation's permission or connection lifetime. */
    private static final class DraftCommand {
        private static final String REVIEW = "stargenesis.arena.review";
        private final UUID owner;
        private final PlayerCommandAccess access;
        private boolean reviewRequired;

        private DraftCommand(UUID owner, PlayerCommandAccess access) { this.owner = owner; this.access = access; }
        UUID getUniqueId() { return owner; }
        boolean requireReview() { reviewRequired = true; return access.authorized(REVIEW); }
        void deniedReview() { access.send(List.of("StarGenesis: permission denied (" + REVIEW + ")")); }
        void sendMessage(String line) {
            if (reviewRequired && !access.authorized(REVIEW)) return;
            access.send(List.of(CommandText.plainLine(line)));
        }
    }

    public void close() {
        closed.set(true);
        var access = waiting.get(); if (access != null) access.cancel();
        commands.close();
        invitations.close();
        drafts.close();
        worker.shutdown(plugin.getLogger(), "Arena");
    }

    public boolean isStopped() { return worker.isStopped(); }

    @EventHandler public void onJoin(PlayerJoinEvent event) {
        if (closed.get()) return;
        Player player = event.getPlayer();
        UUID owner = player.getUniqueId();
        try {
            Connection connection = commands.connected(owner);
            var access = capture(player, connection, false);
            if (access != null && access.authorized()) enqueue(connection, access, new String[]{"restore"}, Map.of(), false);
        } catch (RejectedExecutionException stopped) { }
    }

    @EventHandler public void onQuit(PlayerQuitEvent event) {
        UUID leaving = event.getPlayer().getUniqueId();
        commands.disconnected(leaving);
        invitations.cancel(leaving);
        drafts.disconnected(leaving);
    }

    private boolean match(Player player, String[] args) {
        Connection connection;
        try {
            if (closed.get() || !plugin.isEnabled() || !plugin.getServer().isOwnedByCurrentRegion(player)) return true;
            connection = commands.connection(player.getUniqueId());
        } catch (RuntimeException | LinkageError unavailable) { return true; }
        String[] request = java.util.Arrays.copyOfRange(args, 1, args.length);
        boolean manager = request.length > 0 && request[0].equalsIgnoreCase("prune");
        var access = capture(player, connection, manager);
        if (access == null) return true;
        if (!access.authorized()) { access.denied(); return true; }
        if (request.length == 0) { access.send(matchHelp()); return true; }
        if (request[0].equalsIgnoreCase("invite")) { invite(player, connection, access, request); return true; }
        if (request[0].equalsIgnoreCase("accept")) {
            if (request.length != 1) { access.send(List.of("用法：/genesis arena match accept")); return true; }
            accept(player, connection, access); return true;
        }
        if (request[0].equalsIgnoreCase("start")) {
            scheduleGlobal(connection, access, () -> enqueue(connection, access, request, onlineConnections(), false));
        } else enqueue(connection, access, request, Map.of(), manager);
        return true;
    }

    private PlayerCommandAccess capture(Player player, Connection connection, boolean manager) {
        return PlayerCommandAccess.capture(plugin, player, connection, this::isCurrent,
                manager ? List.of(PERMISSION, MANAGE) : List.of(PERMISSION), permissionWait, queueWait, clock);
    }

    private boolean isCurrent(Connection connection) { return !closed.get() && commands.isCurrent(connection); }

    private void invite(Player inviter, Connection connection, PlayerCommandAccess access, String[] args) {
        if (args.length != 3) { access.send(List.of("用法：/genesis arena match invite <online player> <team>")); return; }
        if (!args[2].matches("[a-z][a-z0-9_-]{0,31}")) {
            access.send(List.of("team ID 须为 1-32 位小写字母、数字、下划线或连字符。")); return;
        }
        UUID owner = connection.player();
        String inviterName = inviter.getName(), invitedName = args[1], team = args[2];
        scheduleGlobal(connection, access, () -> {
            Player invited = plugin.getServer().getPlayerExact(invitedName);
            if (invited == null || invited.getUniqueId().equals(owner)) {
                access.respond(List.of("需要指定一位在线且尚未加入 roster 的其他玩家。")); return;
            }
            UUID invitedId = invited.getUniqueId();
            Connection other = commands.connection(invitedId);
            submit(connection, other, access, () -> {
                String currentTeam = matchService.roster().get(owner);
                if (currentTeam != null && !currentTeam.equals(team))
                    throw new IllegalStateException("你已加入另一个 Arena 队伍，不能跨队邀请。");
                if (matchService.roster().containsKey(invitedId))
                    throw new IllegalStateException("受邀玩家已经加入 Arena roster。");
                invitations.invite(owner, invitedId, team);
                send(other, invited, List.of(CommandText.plainLine(inviterName + " 邀请你加入 Arena 队伍 "
                        + team + "。使用 /genesis arena match accept 接受。")));
                return List.of(CommandText.plainLine("已邀请 " + invitedName + " 加入队伍 " + team + "。"));
            });
        });
    }

    private void accept(Player player, Connection connection, PlayerCommandAccess access) {
        UUID owner = connection.player();
        String name = player.getName();
        submit(connection, connection, access, () -> {
            var invitation = invitations.accept(owner, matchService::joinTeam);
            notifyOnline(invitation.inviter(), CommandText.plainLine(name + " 已加入你的 Arena 队伍。"));
            return List.of("已加入队伍 " + invitation.team() + "。");
        });
    }

    private void enqueue(Connection connection, PlayerCommandAccess access, String[] args,
                         Map<UUID, Connection> onlineAtStart, boolean manager) {
        UUID owner = connection.player();
        submit(connection, connection, access, () -> {
            Set<UUID> online = onlineAtStart.values().stream().filter(this::isCurrent).map(Connection::player)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            var response = executeMatch(owner, args, online, manager);
            if (args.length > 0 && args[0].equalsIgnoreCase("start")) {
                try { broadcastStarted(owner); }
                catch (IOException | RuntimeException | LinkageError failure) {
                    plugin.getLogger().log(Level.WARNING, "Arena match saved successfully but start notification failed", failure);
                }
            }
            return response;
        });
    }

    private void submit(Connection connection, Connection other, PlayerCommandAccess access, MatchOperation operation) {
        UUID owner = connection.player();
        try {
            commands.execute(connection, other, () -> {
                boolean allowed;
                waiting.set(access);
                try { allowed = isCurrent(connection) && isCurrent(other) && access.authorize()
                        && isCurrent(connection) && isCurrent(other); }
                finally { access.cancel(); waiting.compareAndSet(access, null); }
                if (!allowed) {
                    if (isCurrent(connection)) access.respond(List.of("Arena 请求已失效，尚未执行；请重新提交原命令。"));
                    return;
                }
                List<String> response;
                try { response = operation.run(); }
                catch (IOException failure) {
                    plugin.getLogger().log(Level.SEVERE, "Arena persistence failed for " + owner, failure);
                    response = List.of("Arena 操作未完成，存档未能读写；请稍后重试。");
                } catch (IllegalArgumentException | IllegalStateException | SecurityException failure) {
                    response = List.of(CommandText.plainLine("Arena 操作未完成：" + failure.getMessage()));
                } catch (RuntimeException failure) {
                    plugin.getLogger().log(Level.WARNING, "Arena operation failed for " + owner, failure);
                    response = List.of("Arena 操作未完成；请联系管理员检查日志。");
                }
                access.respond(response);
            });
        } catch (RejectedExecutionException full) {
            access.respond(List.of("Arena 命令队列已满或玩家连接已失效，请稍后重试。"));
        }
    }

    @FunctionalInterface private interface MatchOperation { List<String> run() throws IOException; }

    private List<String> executeMatch(UUID owner, String[] args, Set<UUID> onlineAtStart, boolean manager) throws IOException {
        if (args.length == 0) return matchHelp();
        return switch (args[0].toLowerCase(Locale.ROOT)) {
            case "restore" -> { requireLength(args, 1); yield restorePlayer(owner); }
            case "start" -> startMatch(owner, args, onlineAtStart);
            case "pass" -> { requireLength(args, 1); yield submit(owner, ArenaAction.pass(owner)); }
            case "claim" -> claim(owner, args);
            case "withdraw" -> {
                requireLength(args, 1);
                matchService.withdraw(owner);
                yield List.of("已撤回本轮尚未结算的动作，可以重新提交。");
            }
            case "dashboard" -> { requireLength(args, 1); yield dashboardMatch(owner); }
            case "replay" -> { requireLength(args, 1); yield verifyMatch(owner); }
            case "watch" -> watch(owner, args);
            case "unwatch" -> {
                requireLength(args, 1);
                matchService.unwatch(owner);
                yield List.of("已退出当前比赛的观战名单。");
            }
            case "select" -> {
                requireLength(args, 2);
                ArenaMatchView view = matchService.select(owner, args[1]);
                List<String> lines = new ArrayList<>(viewLines(view));
                lines.add(0, "已选择 Arena match " + view.matchId());
                yield List.copyOf(lines);
            }
            case "leave" -> {
                requireLength(args, 1);
                boolean left = matchService.leaveTeam(owner);
                invitations.cancel(owner);
                yield List.of(left ? "已退出赛前队伍，可以重新接受邀请。" : "当前没有加入赛前队伍；待处理邀请已取消。");
            }
            case "prune" -> {
                requireLength(args, 2);
                matchService.pruneCompleted(args[1], manager);
                yield List.of("已清理完成的历史比赛 " + args[1]);
            }
            case "matches" -> matchList(owner, args);
            default -> matchHelp();
        };
    }

    private List<String> restorePlayer(UUID owner) throws IOException {
        var session = matchService.restorePlayer(owner).orElse(null);
        if (session == null) return List.of();
        return List.of("已恢复 Arena match " + session.replay().matchId()
                + " · round=" + session.replay().frames().size() + " · pending=" + session.pending().size());
    }

    private List<String> startMatch(UUID owner, String[] args, Set<UUID> onlineAtStart) throws IOException {
        if (args.length < 3 || args.length > 4)
            throw new IllegalArgumentException("用法：/genesis arena match start <rulesetId> <version> [seed]");
        long seed = args.length == 4 ? Long.parseLong(args[3]) : 20_261_122L;
        var session = matchService.start(owner, new DesignId(args[1]), args[2], seed, onlineAtStart);
        List<String> result = new ArrayList<>(viewLines(matchService.view(session.replay())));
        result.add(0, "Arena match 已创建；每个回合所有玩家各提交一次动作，matchId=" + session.replay().matchId());
        return List.copyOf(result);
    }

    private List<String> claim(UUID owner, String[] args) throws IOException {
        if (args.length != 4) throw new IllegalArgumentException("用法：/genesis arena match claim <x> <y> <force>");
        return submit(owner, ArenaAction.claim(owner, Integer.parseInt(args[1]), Integer.parseInt(args[2]),
                Integer.parseInt(args[3])));
    }

    private List<String> submit(UUID owner, ArenaAction action) throws IOException {
        ArenaMatchRound.Submission submission = matchService.submit(owner, action);
        var saved = submission.session();
        if (!saved.pending().isEmpty()) {
            return List.of("动作已封存 · round=" + saved.replay().frames().size()
                    + " · waiting=" + (saved.replay().teams().size() - saved.pending().size()));
        }
        return viewLines(submission.view());
    }

    private List<String> dashboardMatch(UUID owner) throws IOException {
        return viewLines(matchService.view(matchService.current(owner).replay()));
    }

    private List<String> verifyMatch(UUID owner) throws IOException {
        ArenaMatchPersistence.MatchSession session = matchService.current(owner);
        if (!session.replay().teams().containsKey(owner) && !session.spectators().contains(owner))
            throw new SecurityException("Only participants and observers may replay this match");
        ArenaMatchReplayVerifier.Verification result = ArenaMatchReplayVerifier.verify(session.replay());
        if (!result.passed()) throw new IllegalStateException("Arena replay rejected: " + result.reason());
        return List.of("Arena replay verified " + session.replay().frames().size() + " rounds · ruleset="
                + session.replay().rulesetId() + " v" + session.replay().rulesetVersion()
                + " · initial=" + session.replay().initialStateHash().substring(0, 12));
    }

    private List<String> watch(UUID owner, String[] args) throws IOException {
        if (args.length != 2) throw new IllegalArgumentException("用法：/genesis arena match watch <matchId>");
        ArenaMatchView view = matchService.watch(owner, args[1]);
        List<String> lines = new ArrayList<>();
        lines.add("Observer mode is read-only · match=" + view.matchId());
        lines.addAll(viewLines(view));
        return List.copyOf(lines);
    }

    private List<String> matchList(UUID owner, String[] args) throws IOException {
        if (args.length != 1) throw new IllegalArgumentException("用法：/genesis arena match matches");
        List<ArenaMatchPersistence.MatchSession> entries = matches.findForPlayer(owner);
        if (entries.isEmpty()) return List.of("没有参与或观察的 Arena matches。");
        return entries.stream().map(session -> session.replay().matchId()
                + " · round=" + session.replay().frames().size() + " · pending=" + session.pending().size()
                + " · ruleset=" + session.replay().rulesetId() + " v" + session.replay().rulesetVersion()).toList();
    }

    private List<String> viewLines(ArenaMatchView view) {
        List<String> lines = new ArrayList<>();
        lines.add("Arena " + view.matchId() + " · " + view.rulesetId() + " v" + view.rulesetVersion() + " · round="
                + view.tick() + "/" + view.durationSteps());
        lines.add("Territory=" + view.territory() + " · units=" + view.remainingUnits());
        lines.add("Leaderboard=" + view.leaderboard() + (view.settledWinner().isEmpty()
                ? "" : " · winner=" + view.settledWinner()));
        lines.add("state=" + view.stateHash().substring(0, 12) + " · " + view.reason());
        return List.copyOf(lines);
    }

    private List<String> matchHelp() {
        return List.of("/genesis arena match invite <player> <team> | accept | leave | start <rulesetId> <version> [seed]",
                "/genesis arena match pass | claim <x> <y> <force> | withdraw | dashboard | replay",
                "/genesis arena match matches | select <matchId> | watch <matchId> | unwatch",
                "管理历史：/genesis arena match prune <已结束的 matchId>（需要 stargenesis.arena.manage）");
    }

    /** Only immutable identities cross the global region; player permissions and names stay on entity regions. */
    private Map<UUID, Connection> onlineConnections() {
        return plugin.getServer().getOnlinePlayers().stream().map(Player::getUniqueId).map(commands::connection)
                .filter(this::isCurrent).collect(java.util.stream.Collectors.toUnmodifiableMap(Connection::player, connection -> connection));
    }

    private void scheduleGlobal(Connection connection, PlayerCommandAccess access, Runnable operation) {
        var invoked = new AtomicBoolean();
        try {
            plugin.getServer().getGlobalRegionScheduler().execute(plugin, () -> {
                if (!invoked.compareAndSet(false, true) || !isCurrent(connection)) return;
                try { if (plugin.isEnabled()) operation.run(); }
                catch (RuntimeException | LinkageError unavailable) { access.respond(List.of("Arena 请求未能调度，请稍后重试。")); }
            });
        } catch (RuntimeException | LinkageError unavailable) { access.respond(List.of("Arena 请求未能调度，请稍后重试。")); }
    }

    private void notifyGlobal(Runnable notification) {
        if (closed.get()) return;
        var invoked = new AtomicBoolean();
        try {
            plugin.getServer().getGlobalRegionScheduler().execute(plugin, () -> {
                if (!invoked.compareAndSet(false, true) || closed.get()) return;
                try { if (plugin.isEnabled()) notification.run(); }
                catch (RuntimeException | LinkageError failure) { plugin.getLogger().log(Level.FINE, "Arena notification failed", failure); }
            });
        } catch (RuntimeException | LinkageError failure) { plugin.getLogger().log(Level.FINE, "Arena notification could not be scheduled", failure); }
    }

    private void broadcastStarted(UUID owner) throws IOException {
        var started = matchService.current(owner);
        var recipients = started.replay().teams().keySet().stream().map(commands::connection).filter(this::isCurrent).toList();
        notifyGlobal(() -> {
            for (Connection recipient : recipients) {
                if (!isCurrent(recipient)) continue;
                Player player = plugin.getServer().getPlayer(recipient.player());
                if (player != null) send(recipient, player, List.of("Arena match started · matchId=" + started.replay().matchId()));
            }
        });
    }

    private void notifyOnline(UUID owner, String message) {
        Connection connection = commands.connection(owner);
        if (!isCurrent(connection)) return;
        notifyGlobal(() -> {
            if (!isCurrent(connection)) return;
            Player player = plugin.getServer().getPlayer(owner);
            if (player != null) send(connection, player, List.of(message));
        });
    }

    private void send(Connection connection, Player player, List<String> lines) {
        if (player == null || !isCurrent(connection)) return;
        var delivered = new AtomicBoolean();
        var retired = new AtomicBoolean();
        try {
            var scheduled = player.getScheduler().run(plugin, task -> {
                if (!delivered.compareAndSet(false, true) || retired.get()) return;
                var access = PlayerCommandAccess.capture(plugin, player, connection,
                        current -> !retired.get() && isCurrent(current), List.of(PERMISSION));
                if (access != null) access.send(lines);
            }, () -> retired.set(true));
            if (scheduled == null) retired.set(true);
            else if (retired.get() || !isCurrent(connection)) scheduled.cancel();
        } catch (RuntimeException | LinkageError unavailable) { retired.set(true); }
    }

    private void create(DraftCommand player, String[] args) throws IOException {
        requireLength(args, 2);
        UUID owner = player.getUniqueId();
        ArenaRuleset draft = drafts.create(owner, new DesignId(args[1]));
        player.sendMessage("已创建私有 ArenaRuleset 草稿 " + draft.metadata().id().value() + "。编辑后 save，再 publish。hash="
                + draft.metadata().hash().substring(0, 12));
    }

    private void clone(DraftCommand player, String[] args) throws IOException {
        requireLength(args, 3);
        UUID owner = player.getUniqueId();
        ArenaRuleset draft = drafts.clonePublished(owner, new DesignId(args[1]), new DesignId(args[2]));
        player.sendMessage("已克隆可复用规则为私有草稿 " + draft.metadata().id().value() + "。hash="
                + draft.metadata().hash().substring(0, 12));
    }

    private void list(DraftCommand player, String[] args) throws IOException {
        requireLength(args, 1);
        List<ArenaRuleset> drafts = store.listDrafts(player.getUniqueId());
        if (drafts.isEmpty()) { player.sendMessage("没有个人 ArenaRuleset 草稿。使用 /genesis arena create <namespace:id>。"); return; }
        player.sendMessage("个人 arena 草稿 " + drafts.size() + "/" + ArenaRulesetStore.MAX_DRAFTS_PER_AUTHOR + ":");
        drafts.forEach(draft -> player.sendMessage(draft.metadata().id().value() + " v" + draft.metadata().version()
                + " · " + draft.width() + "x" + draft.height() + " · hash=" + draft.metadata().hash().substring(0, 12)));
    }

    private void catalog(DraftCommand player, String[] args) throws IOException {
        requireLength(args, 1);
        List<ArenaRuleset> entries = store.catalog();
        player.sendMessage("公开规则库 " + entries.size() + "/" + (ArenaRulesetStore.MAX_PUBLISHED_ARENAS + 1) + ":");
        entries.forEach(entry -> player.sendMessage(entry.metadata().id().value() + " v" + entry.metadata().version()
                + " · " + entry.width() + "x" + entry.height() + " · clone="
                + entry.metadata().permissions().allowClone() + " · hash=" + entry.metadata().hash().substring(0, 12)));
    }

    private void open(DraftCommand player, String[] args) throws IOException {
        requireLength(args, 2);
        UUID owner = player.getUniqueId();
        ArenaRuleset draft = drafts.open(owner, new DesignId(args[1]));
        player.sendMessage("已打开 " + draft.metadata().id().value() + " v" + draft.metadata().version()
                + " · hash=" + draft.metadata().hash().substring(0, 12));
    }

    private void close(DraftCommand player, String[] args) {
        if (args.length > 2 || args.length == 2 && !args[1].equalsIgnoreCase("discard"))
            throw new IllegalArgumentException("用法：/genesis arena close [discard]");
        UUID owner = player.getUniqueId();
        boolean dirty = drafts.closeSession(owner, args.length == 2);
        player.sendMessage(dirty ? "未保存的 arena 修改已丢弃。" : "已关闭 ArenaRuleset 草稿。");
    }

    private void set(DraftCommand player, String[] args) {
        requireLength(args, 3);
        Session session = requireSession(player.getUniqueId());
        switch (args[1].toLowerCase(Locale.ROOT)) {
            case "width" -> session.workspace.resize(integer(args[2]), session.workspace.current().height());
            case "height" -> session.workspace.resize(session.workspace.current().width(), integer(args[2]));
            case "duration" -> session.workspace.duration(Long.parseLong(args[2]));
            case "units" -> session.workspace.unitBudget(integer(args[2]));
            case "version" -> {
                requireAuthor(player, session);
                session.workspace.version(args[2]);
            }
            default -> throw new IllegalArgumentException("字段须为 width、height、duration、units 或 version");
        }
        player.sendMessage("已修改 " + args[1] + "，保存后新 hash 才会发布。");
    }

    private void access(DraftCommand player, String[] args) {
        requireLength(args, 3);
        Session session = requireSession(player.getUniqueId());
        requireAuthor(player, session);
        switch (args[1].toLowerCase(Locale.ROOT)) {
            case "public" -> session.workspace.publicRead(enabled(args[2]));
            case "clone" -> session.workspace.allowClone(enabled(args[2]));
            case "editor" -> session.workspace.editor(uuid(args[2]), true);
            case "revoke" -> session.workspace.editor(uuid(args[2]), false);
            default -> throw new IllegalArgumentException("字段须为 public、clone、editor 或 revoke");
        }
        if (args[1].equalsIgnoreCase("editor") || args[1].equalsIgnoreCase("revoke"))
            player.sendMessage("已更新草稿编辑者许可。");
        else player.sendMessage("已更新 " + args[1] + " 许可。");
    }

    private void requireAuthor(DraftCommand player, Session session) {
        if (!player.getUniqueId().equals(session.workspace.current().metadata().author()))
            throw new SecurityException("Only the Arena author may change permissions, version or provenance");
    }

    private void dependency(DraftCommand player, String[] args) {
        if (args.length < 3) throw new IllegalArgumentException("用法：/genesis arena dep add <id> <version> <sha256> | dep remove <id>");
        Session session = requireSession(player.getUniqueId());
        requireAuthor(player, session);
        if (args[1].equalsIgnoreCase("add")) {
            requireLength(args, 5);
            session.workspace.addDependency(new DesignDependency(new DesignId(args[2]), args[3], args[4]));
            player.sendMessage("已固定依赖 " + args[2] + " v" + args[3] + " hash=" + args[4].substring(0, 12));
        } else if (args[1].equalsIgnoreCase("remove")) {
            requireLength(args, 3);
            session.workspace.removeDependency(args[2]);
            player.sendMessage("已移除依赖 " + args[2]);
        } else throw new IllegalArgumentException("用法：/genesis arena dep add|remove ...");
    }

    private void undo(DraftCommand player, String[] args) {
        requireLength(args, 1);
        Session session = requireSession(player.getUniqueId());
        if (!session.workspace.undo()) throw new IllegalArgumentException("没有可撤销的 arena 修改");
        player.sendMessage("已撤销一步；剩余 " + session.workspace.undoDepth() + "/" + ArenaRulesetWorkspace.MAX_UNDO_STEPS);
    }

    private void preview(DraftCommand player, String[] args) {
        requireLength(args, 1);
        ArenaRuleset ruleset = requireSession(player.getUniqueId()).workspace.current();
        player.sendMessage("ArenaRuleset " + ruleset.metadata().id().value() + " v" + ruleset.metadata().version());
        player.sendMessage("Bounds=" + ruleset.width() + "x" + ruleset.height() + " · duration="
                + ruleset.durationSteps() + " · unitBudget=" + ruleset.unitBudget());
        player.sendMessage("Dependencies=" + ruleset.metadata().dependencies().size() + " · publicRead="
                + ruleset.metadata().permissions().publicRead() + " · allowClone="
                + ruleset.metadata().permissions().allowClone());
    }

    private void save(DraftCommand player, String[] args) throws IOException {
        requireLength(args, 1);
        UUID owner = player.getUniqueId();
        ArenaRuleset saved = drafts.save(owner);
        player.sendMessage("ArenaRuleset 草稿已原子保存 · hash=" + saved.metadata().hash().substring(0, 12));
    }

    private void publish(DraftCommand player, String[] args) throws IOException {
        requireLength(args, 1);
        ArenaRulesetStore.ReviewRecord submission = drafts.submit(player.getUniqueId());
        player.sendMessage("ArenaRuleset 已提交审核 " + submission.id().value() + " v" + submission.version()
                + " · hash=" + submission.contentHash());
    }

    private void review(DraftCommand player, String[] args) throws IOException {
        if (args.length == 4 && args[1].equalsIgnoreCase("status")) {
            ArenaRulesetStore.ReviewRecord record = store.reviewRecord(new DesignId(args[2]), args[3])
                    .orElseThrow(() -> new IllegalArgumentException("Arena review record does not exist"));
            if (!record.author().equals(player.getUniqueId()) && !player.requireReview()) {
                player.deniedReview();
                return;
            }
            player.sendMessage("Arena review " + record.id().value() + " v" + record.version()
                    + " · status=" + record.status() + " · hash=" + record.contentHash());
            if (!record.reason().isEmpty()) player.sendMessage("review reason=" + record.reason());
            return;
        }
        if (!player.requireReview()) {
            player.deniedReview();
            return;
        }
        if (args.length == 2 && args[1].equalsIgnoreCase("pending")) {
            List<ArenaRulesetStore.ReviewRecord> pending = store.pendingReviews();
            player.sendMessage("Arena 审核队列 " + pending.size() + "/" + ArenaRulesetStore.MAX_REVIEW_RECORDS + ":");
            pending.forEach(entry -> player.sendMessage(entry.id().value() + " v" + entry.version()
                    + " · author=" + entry.author() + " · hash=" + entry.contentHash()));
            return;
        }
        if (args.length == 4 && args[1].equalsIgnoreCase("show")) {
            ArenaRulesetStore.ReviewRecord record = store.reviewRecord(new DesignId(args[2]), args[3])
                    .orElseThrow(() -> new IllegalArgumentException("Arena review record does not exist"));
            player.sendMessage("Arena review " + record.id().value() + " v" + record.version()
                    + " · status=" + record.status() + " · author=" + record.author()
                    + " · hash=" + record.contentHash());
            if (record.reviewer() != null) player.sendMessage("reviewer=" + record.reviewer()
                    + " · reason=" + record.reason() + " · reviewed=" + record.reviewedAt());
            return;
        }
        if (args.length == 4 && args[1].equalsIgnoreCase("approve")) {
            ArenaRulesetStore.ReviewRecord approved = store.approveReview(player.getUniqueId(),
                    new DesignId(args[2]), args[3]);
            player.sendMessage("已批准并发布 " + approved.id().value() + " v" + approved.version()
                    + " · hash=" + approved.contentHash());
            return;
        }
        if (args.length >= 5 && args[1].equalsIgnoreCase("reject")) {
            ArenaRulesetStore.ReviewRecord rejected = store.rejectReview(player.getUniqueId(),
                    new DesignId(args[2]), args[3], String.join(" ", java.util.Arrays.copyOfRange(args, 4, args.length)));
            player.sendMessage("已拒绝 " + rejected.id().value() + " v" + rejected.version()
                    + " · reason=" + rejected.reason());
            return;
        }
        player.sendMessage("/genesis arena review pending | status <id> <version> | show <id> <version> | approve <id> <version> | reject <id> <version> <reason>");
    }

    private Session requireSession(UUID owner) {
        return drafts.require(owner);
    }

    private void help(DraftCommand player) {
        player.sendMessage("/genesis arena create <id> | clone <publishedId> <newId> | list | catalog");
        player.sendMessage("/genesis arena open <id> | set <width|height|duration|units|version> <value> | dep add|remove ...");
        player.sendMessage("/genesis arena access <public|clone> <on|off> | access <editor|revoke> <UUID> | undo | preview | save | publish | close [discard]");
        player.sendMessage("publish 提交公开审核；审核人使用 /genesis arena review pending|approve|reject。公开比赛只加载已批准版本。");
    }

    private int integer(String value) { return Integer.parseInt(value); }

    private boolean enabled(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "on", "true" -> true;
            case "off", "false" -> false;
            default -> throw new IllegalArgumentException("访问开关须为 on 或 off");
        };
    }

    private UUID uuid(String value) {
        UUID result = UUID.fromString(value);
        if (!result.toString().equals(value)) throw new IllegalArgumentException("UUID 必须为规范小写格式");
        return result;
    }

    private void requireLength(String[] args, int expected) {
        if (args.length != expected) throw new IllegalArgumentException("参数数量不正确；使用 /genesis arena 查看用法");
    }

}
