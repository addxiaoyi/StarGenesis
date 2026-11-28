package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.SettlementReviewRequest;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;

/** Explicit player reconciliation with bounded receipts; polling never resubmits work. */
public final class SettlementReviewController implements AutoCloseable {
    public static final String PERMISSION = PlayerSettlementReviewAuthorizer.PERMISSION;
    private static final int CAPACITY = 32, PER_PLAYER = 8;
    private static final long RETENTION_NANOS = Duration.ofSeconds(60).toNanos();
    private static final List<String> COMMANDS = List.of("review-status", "reconcile", "reconcile-result", "reconcile-cancel");
    private static final String USAGE = "/genesis settlement reconcile <saga-uuid> <review-uuid> <revision> <logical-tick> <case> | reconcile-result <receipt-uuid> | reconcile-cancel <receipt-uuid> | review-status";
    private static final String UNKNOWN = "复核结果编号无效、已过期或不属于当前连接。";
    private static final String FAILED = "复核未确认完成；请查看已保存的审核记录，重试时保留原审核 ID 和请求参数。";
    private final Plugin plugin;
    private final Server server;
    private final PlayerSettlementReviewService service;
    private final LongSupplier clock;
    private final Object admission = new Object();
    private final Map<UUID, Receipt> receipts = new HashMap<>();
    private volatile boolean closed;

    public record Settings(boolean enabled, String providerPlugin) {
        public Settings {
            Objects.requireNonNull(providerPlugin, "providerPlugin");
            if (enabled && !providerPlugin.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,63}"))
                throw new IllegalArgumentException("Settlement review requires an exact provider plugin name");
        }
        public static Settings from(ConfigurationSection config) {
            Object enabled = config.get("integrations.enable-settlement-review", false);
            Object provider = config.get("integrations.settlement-review-provider", "");
            if (!(enabled instanceof Boolean flag) || !(provider instanceof String name))
                throw new IllegalArgumentException("Invalid settlement review configuration types");
            return new Settings(flag, name);
        }
    }

    /** Disabled mode creates no repository/worker and performs no provider discovery. */
    public static SettlementReviewController open(Plugin plugin, Path directory, Settings settings) throws IOException {
        Objects.requireNonNull(plugin); Objects.requireNonNull(directory); Objects.requireNonNull(settings);
        Objects.requireNonNull(plugin.getServer());
        if (!settings.enabled()) return new SettlementReviewController(plugin, null, System::nanoTime);
        if (settings.providerPlugin().equals(plugin.getName()))
            throw new IllegalArgumentException("Settlement review cannot select its own plugin as provider");
        var service = PlayerSettlementReviewService.openWithPorts(plugin, directory,
                () -> new RegisteredSettlementReviewPort(plugin, settings.providerPlugin()), 32, Duration.ofSeconds(5));
        try { return new SettlementReviewController(plugin, service, System::nanoTime); }
        catch (RuntimeException | Error failure) { service.close(); throw failure; }
    }

    SettlementReviewController(Plugin plugin, PlayerSettlementReviewService service, LongSupplier clock) {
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
            try { sender.sendMessage("结算复核仅支持拥有显式复核权限的在线玩家。"); }
            catch (RuntimeException | LinkageError ignored) { }
            return true;
        }
        if (!authorized(player)) return true;
        if (service == null) { send(player, List.of("结算复核入口未启用；真实资产执行仍关闭。")); return true; }
        try {
            int length = 0;
            for (String value : args) {
                if (value == null || value.length() > 1024 || (length += value.length()) > 1024)
                    throw new IllegalArgumentException("Command too long");
            }
            String action = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
            if (action.equals("review-status") && args.length == 1) {
                send(player, List.of("结算复核入口已启用；仅查询外部历史并保存复核记录，真实资产执行仍关闭。"));
            } else if (action.equals("reconcile-result") && args.length == 2) {
                send(player, poll(player, uuid(args[1])));
            } else if (action.equals("reconcile-cancel") && args.length == 2) {
                send(player, cancel(player, uuid(args[1])));
            } else if (action.equals("reconcile") && args.length >= 6) {
                UUID owner = player.getUniqueId();
                var request = new SettlementReviewRequest(uuid(args[2]), uuid(args[1]), owner,
                        number(args[3]), String.join(" ", Arrays.copyOfRange(args, 5, args.length)));
                send(player, submit(player, owner, request, number(args[4])));
            } else send(player, List.of(USAGE));
        } catch (IllegalArgumentException invalid) {
            send(player, List.of("复核参数无效：使用完整 UUID、非负整数 revision/逻辑 tick 和 1–256 字符的 case。"));
        } catch (RuntimeException | LinkageError unavailable) {
            send(player, List.of(FAILED));
        }
        return true;
    }

    private List<String> submit(Player player, UUID owner, SettlementReviewRequest request, long tick) {
        if (!authorized(player)) return List.of();
        var receipt = new Receipt(player, owner);
        synchronized (admission) {
            expire();
            if (closed || receipts.size() >= CAPACITY) return List.of("复核请求/结果已满或服务已停止，请稍后重试。");
            if (receipts.values().stream().filter(item -> item.owner.equals(owner)).count() >= PER_PLAYER)
                return List.of("当前玩家的复核请求/结果已满（最多 8 项），请等待结果过期后重试。");
            receipts.put(receipt.id, receipt);
        }
        try {
            var submitted = service.submit(player, request, tick, clock);
            synchronized (admission) { receipt.submission = submitted; }
            submitted.result().whenComplete((review, failure) -> {
                synchronized (admission) {
                    receipt.lines = failure == null ? List.of(
                            "复核记录已保存：saga=" + review.request().sagaId() + " review=" + review.request().reviewId(),
                            "revision=" + review.before().revision() + "→" + review.after().revision() + " state=" + review.after().state(),
                            "此结果为已保存的复核快照；没有执行扣款、交付或退款。") : List.of(FAILED);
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
        return List.of("复核已排队；请领取结果：/genesis settlement reconcile-result " + receipt.id);
    }

    private List<String> poll(Player player, UUID id) {
        synchronized (admission) {
            expire();
            var receipt = receipts.get(id);
            if (closed || receipt == null || receipt.player != player || !receipt.owner.equals(player.getUniqueId()))
                return List.of(UNKNOWN);
            return receipt.lines == null ? List.of("复核处理中，请稍后领取同一编号；无需再次提交。") : receipt.lines;
        }
    }

    private List<String> cancel(Player player, UUID id) {
        PlayerSettlementReviewService.Submission submitted;
        synchronized (admission) {
            expire();
            var receipt = receipts.get(id);
            if (closed || receipt == null || receipt.player != player || !receipt.owner.equals(player.getUniqueId()))
                return List.of(UNKNOWN);
            submitted = receipt.submission;
        }
        // Completion callbacks acquire admission; never invoke cancellation while holding it.
        if (submitted != null) submitted.cancel();
        return List.of("已请求取消复核；请领取同一结果编号确认结果。已进入保存步骤的复核仍可能完成。");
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
        private PlayerSettlementReviewService.Submission submission;
        private List<String> lines;
        private long completedAt;
        private Receipt(Player player, UUID owner) {
            this.player = player; this.owner = owner;
        }
    }
}
