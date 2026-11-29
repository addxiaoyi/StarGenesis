package dev.stargenesis.paper.lab;

import dev.stargenesis.api.sim.SimulationBudget;
import dev.stargenesis.paper.lab.LabExperiment.Mode;
import dev.stargenesis.paper.lab.LabExperiment.Phase;
import dev.stargenesis.paper.runtime.PersistentWorker;
import dev.stargenesis.sim.SandboxConfig;
import dev.stargenesis.sim.SandboxView;
import dev.stargenesis.integrations.LabProjectionSource;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.Plugin;
import java.util.function.BiFunction;

import java.nio.file.Path;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;
import java.util.logging.Level;
import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * Paper host for the virtual resource experiment. A single worker owns every simulation world;
 * the server thread sees only immutable views. No simulated asset enters a real inventory.
 *
 * Paper projects the simulation into a virtual inventory. Folia keeps the same workflow command-driven
 * so a synchronous plugin-disable event never blocks region-owned inventory cleanup.
 */
public final class LabController implements Listener, AutoCloseable {
    private static final int MAX_ACTIVE_LABS = 4;
    private static final int MAX_RETAINED_PLAYERS = 64;
    private final Plugin plugin;
    private final org.bukkit.Server server;
    private final BiFunction<Session, LabController, LabMenu> menuFactory;
    private final Logger logger;
    private final SimulationBudget budget;
    private final LabPersistence persistence;
    private final PersistentWorker worker;
    private final ConcurrentMap<UUID, Session> sessions = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, LabMenu> menus = new ConcurrentHashMap<>();
    private final Object reservationLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final boolean folia;
    private volatile boolean shutdownSaved;
    private final Duration permissionWait, startWait;
    private final LongSupplier clock;

    public LabController(JavaPlugin plugin, SimulationBudget budget, long stepMillis, Path dataDir) {
        menuFactory = LabMenu::new;
        permissionWait = Duration.ofSeconds(5); startWait = Duration.ofSeconds(30); clock = System::nanoTime;
        this.plugin = Objects.requireNonNull(plugin);
        this.server = plugin.getServer();
        this.logger = plugin.getLogger();
        this.budget = Objects.requireNonNull(budget);
        Objects.requireNonNull(dataDir, "dataDir");
        if (stepMillis < 50 || stepMillis > 1000) throw new IllegalArgumentException("Lab step duration must be 50..1000ms");
        String identity = (server.getName() + " " + server.getVersion()).toLowerCase(Locale.ROOT);
        folia = identity.contains("folia");
        try { worker = PersistentWorker.scheduled("StarGenesis-Lab", dataDir.resolve("lab")); }
        catch (IOException failure) { throw new IllegalStateException("Cannot acquire lab evidence directory", failure); }
        try {
            persistence = new LabPersistence(dataDir.resolve("lab"));
            plugin.getServer().getPluginManager().registerEvents(this, plugin);
            worker.scheduleWithFixedDelay(this::tick, 0, stepMillis, TimeUnit.MILLISECONDS);
        } catch (IOException failure) {
            worker.close();
            throw new IllegalStateException("Cannot prepare lab evidence directory", failure);
        } catch (RuntimeException | Error failure) { worker.close(); throw failure; }
    }

    LabController(Plugin plugin, SimulationBudget budget, PersistentWorker worker, LabPersistence persistence,
                  boolean folia, BiFunction<Session, LabController, LabMenu> menuFactory) {
        this(plugin, budget, worker, persistence, folia, menuFactory, Duration.ofSeconds(5), Duration.ofSeconds(30), System::nanoTime);
    }

    LabController(Plugin plugin, SimulationBudget budget, PersistentWorker worker, LabPersistence persistence,
                  boolean folia, BiFunction<Session, LabController, LabMenu> menuFactory,
                  Duration permissionWait, Duration startWait, LongSupplier clock) {
        this.plugin = Objects.requireNonNull(plugin); this.logger = plugin.getLogger(); this.budget = Objects.requireNonNull(budget);
        this.server = plugin.getServer();
        this.worker = Objects.requireNonNull(worker); this.persistence = Objects.requireNonNull(persistence);
        this.folia = folia; this.menuFactory = Objects.requireNonNull(menuFactory);
        this.permissionWait = permissionWait; this.startWait = startWait; this.clock = clock;
    }

    public boolean isAvailable() { return !closed.get(); }

    org.bukkit.Server server() { return server; }

    /** Reads copied worker output only; no Bukkit entity or simulation mutation crosses this service. */
    public java.util.Optional<LabProjectionSource.Frame> projectionSnapshot(UUID owner) {
        if (closed.get()) return java.util.Optional.empty();
        Session session = sessions.get(owner);
        if (session == null || !session.active() || session.stopRequested.get()) return java.util.Optional.empty();
        SandboxView view = session.view;
        if (view == null || view.terminal()) return java.util.Optional.empty();
        return java.util.Optional.of(new LabProjectionSource.Frame(session.worldId, view.worldId(), view.tick(),
                view.width(), view.height(), view.agents().stream().map(agent ->
                new LabProjectionSource.Agent(agent.id().value(), agent.position().x(), agent.position().y())).toList()));
    }
    public String availabilityReason() {
        if (closed.get()) return "STOPPED";
        return folia ? "FOLIA_COMMAND_LAB" : "PAPER_VIRTUAL_INVENTORY_LAB";
    }

    /** args begin after /genesis lab, for example {start, seed, agentCount}. */
    public boolean handle(Player player, String[] args) {
        var access = capture(player);
        if (access == null) return true;
        if (!access.allowed()) { access.denied(); return true; }
        try { return command(access, args); }
        catch (RuntimeException | LinkageError failure) {
            logger.log(Level.WARNING, "Lab command failed for " + access.owner, failure);
            access.send("实验操作未完成；请稍后重试或联系管理员检查日志。");
            return true;
        }
    }

    private LabPlayerAccess capture(Player player) {
        return LabPlayerAccess.capture(plugin, player, () -> !closed.get(), permissionWait, startWait, clock);
    }

    private boolean command(LabPlayerAccess access, String[] args) {
        String action = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        UUID owner = access.owner;
        switch (action) {
            case "start" -> {
                if (args.length > 4) { help(access); break; }
                try {
                    long seed = args.length > 1 ? Long.parseLong(args[1]) : 20_261_119L;
                    int count = args.length > 2 ? Integer.parseInt(args[2]) : Math.min(2, budget.maxAgents());
                    if (count < 1 || count > 4 || count > budget.maxAgents()) throw new IllegalArgumentException();
                    start(access, seed, count, Mode.NEW, LabDisplayMode.commands(args, 3, folia));
                } catch (IllegalArgumentException invalid) {
                    access.send("参数无效：/genesis lab start [整数种子] [1–4造物] [menu|commands]");
                }
            }
            case "stop" -> {
                if (args.length != 1) { help(access); break; }
                Session current = sessions.get(owner);
                if (current == null || !current.active()) access.send("当前没有正在运行的实验。");
                else { requestStop(current); access.send("实验将在下一个逻辑步安全停止，并保留本次回放。"); }
            }
            case "replay", "resume" -> {
                try { start(access, 0, 1, action.equals("replay") ? Mode.REPLAY : Mode.RESUME,
                        LabDisplayMode.commands(args, 1, folia)); }
                catch (IllegalArgumentException invalid) { help(access); }
            }
            case "status" -> {
                if (args.length != 1) { help(access); break; }
                Session current = sessions.get(owner);
                if (current == null) { access.send("尚未开始实验；/genesis lab start"); break; }
                SandboxView view = current.view;
                access.send("试验箱 " + current.phase + " | " + current.message
                        + (view == null ? "" : " | step=" + view.tick() + " score=" + view.score() + " hash=" + view.stateHash()));
                if (!current.commandOnly) open(access, current);
            }
            default -> help(access);
        }
        return true;
    }

    private void help(LabPlayerAccess access) {
        access.send("/genesis lab start [种子] [1–4造物] [menu|commands] · stop · replay [menu|commands] · resume [menu|commands] · status");
        if (!folia) access.send("commands 模式无需打开菜单，适合在世界中观察可选模型预览。");
        access.send(folia
                ? "Folia 实验通过 status、stop、replay 和 resume 控制，不打开玩家背包。"
                : "虚拟资源试验箱：观察造物寻找、移动、采集、投递。菜单内全部是不可领取的投影。");
        access.send(folia
                ? "默认约4分钟；只计模拟分，不生成真实物品或货币。使用 stop 可安全停止并保存回放。"
                : "默认约4分钟；只计模拟分，不生成真实物品或货币。关闭菜单会停止实验。");
    }

    private void start(LabPlayerAccess access, long seed, int count, Mode mode, boolean commandOnly) {
        UUID owner = access.owner;
        Session session;
        synchronized (reservationLock) {
            if (closed.get()) { access.send("资源试验箱当前不可用：STOPPED"); return; }
            Session previous = sessions.get(owner);
            if (previous != null && previous.active()) {
                access.send("先停止当前实验再开始或重播；/genesis lab status 可重新查看。"); return;
            }
            long active = sessions.values().stream().filter(Session::active).count();
            if (active >= MAX_ACTIVE_LABS) { access.send("实验并发预算已满（4场），请稍后再试。"); return; }
            if (!sessions.containsKey(owner) && sessions.size() >= MAX_RETAINED_PLAYERS) {
                var idle = sessions.entrySet().stream().filter(e -> !e.getValue().active() && !menus.containsKey(e.getKey())).findFirst();
                if (idle.isEmpty()) { access.send("实验视图保留预算已满，请稍后再试。"); return; }
                sessions.remove(idle.get().getKey(), idle.get().getValue());
            }
            SandboxConfig defaults = SandboxConfig.defaults();
            SandboxConfig config = new SandboxConfig(defaults.width(), defaults.height(), count, defaults.actionIntervalSteps(),
                    Math.min(defaults.durationSteps(), budget.maxSteps()), defaults.energyPerAgent(), defaults.nodeStock(),
                    defaults.carryCapacity(), budget);
            session = new Session(owner, "lab-" + UUID.randomUUID(), seed, config, mode);
            session.commandOnly = commandOnly; session.access = access;
            sessions.put(owner, session);
        }
        if (!commandOnly) open(access, session);
        if (session.stopRequested.get()) return;
        String started = switch (mode) {
            case NEW -> folia ? "Folia 实验请求已接收：种子=" + seed + "；使用 status 查看进度。"
                    : commandOnly ? "命令模式实验请求已接收：种子=" + seed + "；使用 status 查看进度，stop 停止。"
                    : "实验请求已接收：种子=" + seed + "；菜单每个位置对应模拟格，灰色不可通行。";
            case RESUME -> "恢复请求已接收，将读取并验证最近检查点；最多每100步保存一次。";
            case REPLAY -> "回放请求已接收，将逐步重算并核对每步状态哈希和事件，不领取奖励。";
        };
        access.send(started);
    }

    private boolean current(LabMenu menu) {
        return !menu.retired.get() && !closed.get() && menus.get(menu.session.owner) == menu
                && sessions.get(menu.session.owner) == menu.session;
    }

    private void open(LabPlayerAccess access, Session session) {
        if (!access.allowed() || sessions.get(session.owner) != session) return;
        Player player = access.player;
        LabMenu old = menus.get(session.owner);
        if (old != null && !old.retired.get() && old.session == session
                && player.getOpenInventory().getTopInventory().getHolder() == old) return;
        if (old != null && !cleanup(old, false)) {
            requestStop(session); access.send("旧实验视图尚未清理，请稍后重试。"); return;
        }
        LabMenu menu = null;
        try {
            menu = menuFactory.apply(session, this); menu.access = access;
            menus.put(session.owner, menu);
            if (!access.allowed()) { cleanup(menu, true); return; }
            player.openInventory(menu.getInventory());
            LabMenu captured = menu;
            ScheduledTask task = access.scheduler.runAtFixedRate(plugin, running -> render(captured, running),
                    () -> retire(captured), 1, 2);
            menu.task = task;
            if (task == null || !current(menu) || !access.allowed()) cleanup(menu, true);
        } catch (RuntimeException | LinkageError failure) {
            requestStop(session);
            if (menu != null) cleanup(menu, true);
            logger.log(Level.WARNING, "Lab menu could not open for " + session.owner, failure);
            access.send("实验视图未能打开，本次实验已请求停止；可重试或使用 commands 模式。");
        }
    }

    private void render(LabMenu menu, ScheduledTask running) {
        if (!current(menu)) { cancel(running); return; }
        try {
            var access = menu.access;
            if (!access.allowed() || access.player.getOpenInventory().getTopInventory().getHolder() != menu) {
                cleanup(menu, true); return;
            }
            menu.render();
            if (!current(menu) || !access.allowed()) { cleanup(menu, true); return; }
            if (!menu.session.active() && menu.session.terminalMessageSent.compareAndSet(false, true)) {
                SandboxView view = menu.session.view;
                access.send("资源试验箱结束：" + menu.session.message + (view == null ? "" : " | 模拟分=" + view.score()));
                access.send("使用 /genesis lab replay 逐步验证回放，或 /genesis lab start 再试。无真实物品/货币结算。");
            }
        } catch (RuntimeException | LinkageError failure) {
            logger.log(Level.WARNING, "Lab menu render failed for " + menu.session.owner, failure);
            cleanup(menu, true);
        }
    }

    void tick() {
        if (closed.get()) return;
        for (Session session : new ArrayList<>(sessions.values())) {
            if (!session.active()) continue;
            if (session.experiment == null) {
                if (session.stopRequested.get() || !session.access.authorize(() -> !session.stopRequested.get()
                        && sessions.get(session.owner) == session) || session.stopRequested.get()) {
                    session.phase = Phase.STOPPED;
                    session.message = session.stopRequested.get() ? "PLAYER_STOPPED" : "REQUEST_EXPIRED_OR_PERMISSION_CHANGED";
                    continue;
                }
                session.experiment = new LabExperiment(session.owner, session.worldId,
                        session.seed, session.config, session.mode, budget, persistence);
            }
            try {
                session.experiment.advance(session.stopRequested.get());
                if (session.persistenceFailureReported) {
                    logger.info("Lab evidence persistence recovered for " + session.owner);
                    session.persistenceFailureReported = false;
                }
            } catch (IOException failure) {
                if (!session.persistenceFailureReported)
                    logger.warning("Lab evidence save/load failed for " + session.owner + ": " + failure.getMessage());
                session.persistenceFailureReported = true;
            } catch (RuntimeException invalid) {
                logger.warning("Lab " + session.worldId + " rejected: " + invalid.getMessage());
            } finally {
                session.refresh();
            }
        }
    }

    private static void requestStop(Session session) {
        session.stopRequested.set(true);
        if (session.access != null) session.access.cancel();
    }

    private void retire(LabMenu menu) {
        // Entity retirement may run off-region. Retain inventory ownership for a later safe cleanup.
        if (!menu.retired.getAndSet(true) && menus.get(menu.session.owner) == menu) requestStop(menu.session);
    }

    private void cancel(ScheduledTask task) {
        if (task == null) return;
        try { task.cancel(); }
        catch (RuntimeException | LinkageError failure) { logger.log(Level.WARNING, "Lab menu task cancellation failed", failure); }
    }

    private boolean cleanup(LabMenu menu, boolean stop) {
        menu.retired.set(true);
        if (stop && menus.get(menu.session.owner) == menu) requestStop(menu.session);
        cancel(menu.task);
        if (!server.isPrimaryThread()) return false; // Menus exist only on Paper; retain for safe cleanup.
        try { menu.getInventory().clear(); }
        catch (RuntimeException | LinkageError failure) {
            logger.log(Level.WARNING, "Lab inventory cleanup incomplete for " + menu.session.owner, failure); return false;
        }
        menus.remove(menu.session.owner, menu);
        return true;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof LabMenu menu)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player) || !current(menu)
                || menu.access.player != player || !menu.access.allowed()) return;
        int raw = event.getRawSlot();
        if (raw == 47) requestStop(menu.session);
        else if (raw == 49 || raw == 51) {
            var invoked = new AtomicBoolean();
            try {
                var task = menu.access.scheduler.run(plugin, ignored -> {
                    if (!invoked.compareAndSet(false, true) || !current(menu) || !menu.access.allowed()) return;
                    try {
                        if (player.getOpenInventory().getTopInventory().getHolder() == menu)
                            handle(player, new String[]{raw == 49 ? "replay" : "start"});
                    } catch (RuntimeException | LinkageError failure) {
                        logger.log(Level.WARNING, "Lab menu action failed", failure); cleanup(menu, true);
                    }
                }, () -> invoked.set(true));
                if (task == null) invoked.set(true);
            } catch (RuntimeException | LinkageError failure) {
                invoked.set(true); logger.log(Level.WARNING, "Lab menu action scheduling failed", failure);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof LabMenu) event.setCancelled(true);
    }

    @EventHandler public void onClose(InventoryCloseEvent event) {
        if (!(event.getInventory().getHolder() instanceof LabMenu menu)) return;
        cleanup(menu, true);
    }

    @EventHandler public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer(); UUID owner = player.getUniqueId();
        Session session = sessions.get(owner);
        if (session != null && session.access.player == player) requestStop(session);
        LabMenu menu = menus.get(owner);
        if (menu != null && menu.access.player == player) cleanup(menu, true);
    }

    @Override public void close() {
        if (!folia && !server.isPrimaryThread()) throw new IllegalStateException("Paper lab must close on the primary thread");
        boolean first;
        synchronized (reservationLock) { first = closed.compareAndSet(false, true); }
        if (first) sessions.values().forEach(LabController::requestStop);
        for (LabMenu menu : new ArrayList<>(menus.values())) cleanup(menu, true);
        if (!first) return;
        worker.shutdown(logger, "Lab", () -> {
            boolean saved = true;
            for (Session session : sessions.values()) {
                if (session.experiment != null) {
                    try { session.experiment.close(); }
                    catch (IOException | RuntimeException failure) {
                        saved = false;
                        logger.log(Level.WARNING, "Lab shutdown evidence save failed for " + session.owner, failure);
                        session.experiment.abort("SHUTDOWN_SAVE_FAILED_PREVIOUS_CHECKPOINT_PRESERVED");
                    }
                    session.refresh();
                } else { session.phase = Phase.STOPPED; session.message = "PLUGIN_STOPPED"; }
            }
            sessions.clear();
            shutdownSaved = saved;
        });
    }

    public boolean isStopped() { return worker.isStopped() && shutdownSaved && menus.isEmpty(); }

    static final class Session {
        final UUID owner;
        final String worldId;
        volatile long seed;
        volatile SandboxConfig config;
        final Mode mode;
        boolean commandOnly;
        final AtomicBoolean stopRequested = new AtomicBoolean();
        final AtomicBoolean terminalMessageSent = new AtomicBoolean();
        volatile Phase phase = Phase.STARTING;
        volatile String message = "STARTING";
        volatile SandboxView view;
        LabPlayerAccess access;
        LabExperiment experiment; // worker only
        boolean persistenceFailureReported; // worker only
        Session(UUID owner, String worldId, long seed, SandboxConfig config, Mode mode) {
            this.owner = owner; this.worldId = worldId; this.seed = seed; this.config = config; this.mode = mode;
        }
        void refresh() {
            view = experiment.view(); seed = experiment.seed(); config = experiment.config();
            message = experiment.message(); phase = experiment.phase();
        }
        boolean active() { return phase == Phase.STARTING || phase == Phase.RUNNING || phase == Phase.SAVING; }
    }
}
