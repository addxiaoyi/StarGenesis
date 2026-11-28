package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.SettlementRequest;
import dev.stargenesis.paper.settlement.PlayerSettlementExecutionService.ExecutionRequest;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;

/** Opt-in player trade execution with bounded, connection-scoped receipts. Polling never executes. */
public final class SettlementExecutionController implements AutoCloseable {
    public static final String PERMISSION = PlayerSettlementExecutionSession.PERMISSION;
    private static final int CAPACITY = 32, PER_PLAYER = 8;
    private static final long RETENTION_NANOS = Duration.ofSeconds(60).toNanos();
    private static final List<String> COMMANDS = List.of("execution-status", "begin", "advance", "execute-result", "execute-cancel");
    private static final String USAGE = "/genesis settlement begin <saga-uuid> <seller-uuid> <credits> <item-id> <count> <expires-at> | advance <saga-uuid> <revision> | execute-result <receipt-uuid> | execute-cancel <receipt-uuid> | execution-status";
    private static final String UNKNOWN = "执行结果编号无效、已过期或不属于当前连接。";
    private static final String FAILED = "执行未确认完成；请查看已保存的结算记录，重试时保留原 saga ID、请求参数和 revision。";
    private final Plugin plugin;
    private final Server server;
    private final PlayerSettlementExecutionService service;
    private final LongSupplier clock;
    private final Object admission = new Object();
    private final Map<UUID, Receipt> receipts = new HashMap<>();
    private volatile boolean closed;

    public record Settings(boolean enabled, String providerPlugin, String policyPlugin) {
        public Settings {
            Objects.requireNonNull(providerPlugin); Objects.requireNonNull(policyPlugin);
            if (enabled && (!pluginName(providerPlugin) || !pluginName(policyPlugin)))
                throw new IllegalArgumentException("Settlement execution requires exact provider and policy plugin names");
        }
        private static boolean pluginName(String name) { return name.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,63}"); }
        public static Settings from(ConfigurationSection config) {
            Object enabled = config.get("integrations.allow-real-settlement", false);
            Object provider = config.get("integrations.settlement-execution-provider", "");
            Object policy = config.get("integrations.settlement-execution-policy", "");
            if (!(enabled instanceof Boolean flag) || !(provider instanceof String name) || !(policy instanceof String authority))
                throw new IllegalArgumentException("Invalid settlement execution configuration types");
            return new Settings(flag, name, authority);
        }
    }

    /** Disabled mode creates no repository/worker and performs no service discovery. */
    public static SettlementExecutionController open(Plugin plugin, Path directory, Settings settings) throws IOException {
        Objects.requireNonNull(plugin); Objects.requireNonNull(directory); Objects.requireNonNull(settings);
        Objects.requireNonNull(plugin.getServer());
        if (!settings.enabled()) return new SettlementExecutionController(plugin, null, System::nanoTime);
        if (settings.providerPlugin().equals(plugin.getName()) || settings.policyPlugin().equals(plugin.getName()))
            throw new IllegalArgumentException("Settlement execution requires externally installed services");
        var service = PlayerSettlementExecutionService.open(plugin, directory, settings.providerPlugin(), settings.policyPlugin());
        try { return new SettlementExecutionController(plugin, service, System::nanoTime); }
        catch (RuntimeException | Error failure) { service.close(); throw failure; }
    }

    SettlementExecutionController(Plugin plugin, PlayerSettlementExecutionService service, LongSupplier clock) {
        this.plugin = Objects.requireNonNull(plugin);
        server = Objects.requireNonNull(plugin.getServer());
        this.service = service;
        this.clock = Objects.requireNonNull(clock);
    }

    public static boolean handles(String[] args) {
        return args.length > 0 && COMMANDS.contains(args[0].toLowerCase(Locale.ROOT));
    }

    public List<String> complete(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player) || !authorized(player) || args.length != 1) return List.of();
        return COMMANDS.stream().filter(command -> command.startsWith(args[0].toLowerCase(Locale.ROOT))).toList();
    }

    public boolean handle(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            try { sender.sendMessage("结算执行仅支持拥有显式执行权限的在线玩家。"); }
            catch (RuntimeException | LinkageError ignored) { }
            return true;
        }
        if (!authorized(player)) return true;
        if (service == null) { send(player, List.of("结算执行入口未启用。")); return true; }
        try {
            int length = 0;
            for (String value : args) {
                if (value == null || value.length() > 1024 || (length += value.length()) > 1024)
                    throw new IllegalArgumentException("Command too long");
            }
            String action = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
            if (action.equals("execution-status") && args.length == 1) {
                send(player, List.of("结算执行入口已启用；每笔交易仍须通过指定资产提供方及交易授权策略检查。"));
            } else if (action.equals("execute-result") && args.length == 2) {
                send(player, poll(player, uuid(args[1])));
            } else if (action.equals("execute-cancel") && args.length == 2) {
                send(player, cancel(player, uuid(args[1])));
            } else if (action.equals("begin") && args.length == 7) {
                UUID owner = player.getUniqueId();
                var trade = new SettlementRequest(uuid(args[1]), owner, owner, uuid(args[2]), number(args[3]),
                        args[4], number(args[5]), number(args[6]));
                send(player, submit(player, owner, ExecutionRequest.begin(trade)));
            } else if (action.equals("advance") && args.length == 3) {
                send(player, submit(player, player.getUniqueId(), ExecutionRequest.advance(uuid(args[1]), number(args[2]))));
            } else send(player, List.of(USAGE));
        } catch (IllegalArgumentException invalid) {
            send(player, List.of("执行参数无效：使用完整 UUID、有效物品 ID 和范围内的非负整数；expires-at 使用部署方指定的时间域。"));
        } catch (RuntimeException | LinkageError unavailable) {
            send(player, List.of(FAILED));
        }
        return true;
    }

    private List<String> submit(Player player, UUID owner, ExecutionRequest request) {
        if (!authorized(player)) return List.of();
        var receipt = new Receipt(player, owner);
        synchronized (admission) {
            expire();
            if (closed || receipts.size() >= CAPACITY) return List.of("执行请求/结果已满或服务已停止，请稍后重试。");
            if (receipts.values().stream().filter(item -> item.owner.equals(owner)).count() >= PER_PLAYER)
                return List.of("当前玩家的执行请求/结果已满（最多 8 项），请等待结果过期后重试。");
            receipts.put(receipt.id, receipt);
        }
        try {
            var submitted = service.submit(player, request, clock);
            synchronized (admission) { receipt.submission = submitted; }
            submitted.result().whenComplete((saga, failure) -> {
                synchronized (admission) {
                    receipt.lines = failure == null ? List.of(
                            "已保存的结算快照：saga=" + saga.request().sagaId() + " revision=" + saga.revision() + " state=" + saga.state(),
                            "结果仅代表此快照；再次推进请使用快照中的 revision，重试原推进请保留原 revision。") : List.of(FAILED);
                    receipt.completedAt = clock.getAsLong();
                }
            });
            if (closed) submitted.cancel();
        } catch (RuntimeException | LinkageError failure) {
            synchronized (admission) { receipts.remove(receipt.id, receipt); }
            return List.of(FAILED);
        } catch (Error fatal) {
            synchronized (admission) { receipts.remove(receipt.id, receipt); }
            throw fatal;
        }
        return List.of("执行已排队；请领取结果：/genesis settlement execute-result " + receipt.id);
    }

    private List<String> poll(Player player, UUID id) {
        synchronized (admission) {
            expire();
            var receipt = receipts.get(id);
            if (closed || receipt == null || receipt.player != player || !receipt.owner.equals(player.getUniqueId()))
                return List.of(UNKNOWN);
            return receipt.lines == null ? List.of("执行处理中，请稍后领取同一编号；无需再次提交。") : receipt.lines;
        }
    }

    private List<String> cancel(Player player, UUID id) {
        PlayerSettlementExecutionService.Submission submitted;
        synchronized (admission) {
            expire();
            var receipt = receipts.get(id);
            if (closed || receipt == null || receipt.player != player || !receipt.owner.equals(player.getUniqueId()))
                return List.of(UNKNOWN);
            submitted = receipt.submission;
        }
        // Completion callbacks acquire admission; never invoke cancellation while holding it.
        if (submitted != null) submitted.cancel();
        return List.of("已请求取消执行；请领取同一编号确认结果。已经发生的资产操作或保存不能通过取消撤回。");
    }

    /** Called under admission. A cancelled result does not release a runnable still in the worker queue. */
    private void expire() {
        long now = clock.getAsLong();
        receipts.values().removeIf(receipt -> receipt.lines != null && now - receipt.completedAt >= RETENTION_NANOS
                && receipt.submission != null && receipt.submission.isDrained());
    }

    private boolean current(Player player, UUID id) {
        return !closed && plugin.isEnabled() && plugin.getServer() == server && server.isOwnedByCurrentRegion(player)
                && player.isOnline() && server.getPlayer(id) == player;
    }

    private boolean authorized(Player player) {
        try {
            if (!server.isOwnedByCurrentRegion(player)) return false;
            UUID id = player.getUniqueId();
            return current(player, id) && player.hasPermission(PERMISSION) && current(player, id);
        } catch (RuntimeException | LinkageError unavailable) { return false; }
    }

    private void send(Player player, List<String> lines) {
        for (String line : lines) {
            if (!authorized(player)) return;
            try { player.sendMessage(line); }
            catch (RuntimeException | LinkageError unavailable) { return; }
        }
    }

    public boolean enabled() { return service != null && !closed; }

    public boolean isStopped() { return service == null || service.isStopped(); }

    @Override public void close() {
        synchronized (admission) { closed = true; receipts.clear(); }
        if (service != null) service.close();
    }

    private static UUID uuid(String value) {
        if (!value.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
            throw new IllegalArgumentException("Expected canonical UUID");
        return UUID.fromString(value);
    }

    private static long number(String value) {
        if (!value.matches("0|[1-9][0-9]{0,18}")) throw new IllegalArgumentException("Expected nonnegative integer");
        return Long.parseLong(value);
    }

    private static final class Receipt {
        private final UUID id = UUID.randomUUID(), owner;
        private final Player player;
        private PlayerSettlementExecutionService.Submission submission;
        private List<String> lines;
        private long completedAt;
        private Receipt(Player player, UUID owner) {
            this.player = player; this.owner = owner;
        }
    }
}
