package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.SettlementBindingMigrationRequest;
import dev.stargenesis.integrations.SettlementAuthorityBinding;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;

/** Opt-in player binding migration with bounded, connection-scoped receipts. Polling never executes. */
public final class SettlementMigrationController implements AutoCloseable {
    public static final String PERMISSION = PlayerSettlementMigrationService.PERMISSION;
    private static final int CAPACITY = 32, PER_PLAYER = 8;
    private static final long RETENTION_NANOS = Duration.ofSeconds(60).toNanos();
    private static final List<String> COMMANDS = List.of("migration-status", "migrate", "migrate-result", "migrate-cancel");
    private static final String USAGE = "/genesis settlement migrate <saga-uuid> <migration-uuid> <revision> <source-sha256> <credits-authority> <credits-history> <item-authority> <item-history> <case> | migrate-result <receipt-uuid> | migrate-cancel <receipt-uuid> | migration-status";
    private static final String UNKNOWN = "迁移结果编号无效、已过期或不属于当前连接。";
    private static final String FAILED = "迁移未确认完成；请查看已保存的结算记录，重试时保留原迁移 ID、原文件哈希和全部请求参数。";
    private final Plugin plugin;
    private final Server server;
    private final PlayerSettlementMigrationService service;
    private final LongSupplier clock;
    private final Object admission = new Object();
    private final Map<UUID, Receipt> receipts = new HashMap<>();
    private volatile boolean closed;

    public record Settings(boolean enabled, String policyPlugin) {
        public Settings {
            Objects.requireNonNull(policyPlugin);
            if (enabled && !policyPlugin.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,63}"))
                throw new IllegalArgumentException("Settlement migration requires an exact policy plugin name");
        }
        public static Settings from(ConfigurationSection config) {
            Object enabled = config.get("integrations.enable-settlement-migration", false);
            Object policy = config.get("integrations.settlement-migration-policy", "");
            if (!(enabled instanceof Boolean flag) || !(policy instanceof String authority))
                throw new IllegalArgumentException("Invalid settlement migration configuration types");
            return new Settings(flag, authority);
        }
    }

    /** Disabled mode creates no repository/worker and performs no policy discovery. */
    public static SettlementMigrationController open(Plugin plugin, Path directory, Settings settings) throws IOException {
        Objects.requireNonNull(plugin); Objects.requireNonNull(directory); Objects.requireNonNull(settings);
        Objects.requireNonNull(plugin.getServer());
        if (!settings.enabled()) return new SettlementMigrationController(plugin, null, System::nanoTime);
        if (settings.policyPlugin().equals(plugin.getName()))
            throw new IllegalArgumentException("Settlement migration requires an externally installed policy");
        var service = PlayerSettlementMigrationService.open(plugin, directory, settings.policyPlugin());
        try { return new SettlementMigrationController(plugin, service, System::nanoTime); }
        catch (RuntimeException | Error failure) { service.close(); throw failure; }
    }

    SettlementMigrationController(Plugin plugin, PlayerSettlementMigrationService service, LongSupplier clock) {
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
            try { sender.sendMessage("结算迁移仅支持拥有显式迁移权限的在线玩家。"); }
            catch (RuntimeException | LinkageError ignored) { }
            return true;
        }
        if (!authorized(player)) return true;
        if (service == null) { send(player, List.of("结算迁移入口未启用。")); return true; }
        try {
            int length = 0;
            for (String value : args) {
                if (value == null || value.length() > 1024 || (length += value.length()) > 1024)
                    throw new IllegalArgumentException("Command too long");
            }
            String action = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
            if (action.equals("migration-status") && args.length == 1) {
                send(player, List.of("结算迁移入口已启用；原文件与资产历史须通过独立迁移策略校验。"));
            } else if (action.equals("migrate-result") && args.length == 2) {
                send(player, poll(player, uuid(args[1])));
            } else if (action.equals("migrate-cancel") && args.length == 2) {
                send(player, cancel(player, uuid(args[1])));
            } else if (action.equals("migrate") && args.length >= 10) {
                UUID owner = player.getUniqueId();
                var binding = new SettlementAuthorityBinding(
                        new SettlementAuthorityBinding.AuthorityDomain(args[5], args[6]),
                        new SettlementAuthorityBinding.AuthorityDomain(args[7], args[8]));
                var request = new SettlementBindingMigrationRequest(uuid(args[2]), uuid(args[1]), owner,
                        number(args[3]), args[4], binding, String.join(" ", Arrays.copyOfRange(args, 9, args.length)));
                send(player, submit(player, owner, request));
            } else send(player, List.of(USAGE));
        } catch (IllegalArgumentException invalid) {
            send(player, List.of("迁移参数无效：使用完整 UUID、非负 revision、原文件小写 SHA-256、四个原始权威/历史标识和 1–256 字符 case。"));
        } catch (RuntimeException | LinkageError unavailable) {
            send(player, List.of(FAILED));
        }
        return true;
    }

    private List<String> submit(Player player, UUID owner, SettlementBindingMigrationRequest request) {
        if (!authorized(player)) return List.of();
        var receipt = new Receipt(player, owner);
        synchronized (admission) {
            expire();
            if (closed || receipts.size() >= CAPACITY) return List.of("迁移请求/结果已满或服务已停止，请稍后重试。");
            if (receipts.values().stream().filter(item -> item.owner.equals(owner)).count() >= PER_PLAYER)
                return List.of("当前玩家的迁移请求/结果已满（最多 8 项），请等待结果过期后重试。");
            receipts.put(receipt.id, receipt);
        }
        try {
            var submitted = service.submit(player, request, clock);
            synchronized (admission) { receipt.submission = submitted; }
            submitted.result().whenComplete((migration, failure) -> {
                synchronized (admission) {
                    receipt.lines = failure == null ? List.of(
                            "迁移审计已保存：saga=" + migration.request().sagaId() + " migration=" + migration.request().migrationId(),
                            "原文件 SHA-256=" + migration.source().sha256() + " 原 revision=" + migration.source().saga().revision(),
                            "仅保存原始资产/历史绑定与审计；未推进结算状态或迁移资产。") : List.of(FAILED);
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
        return List.of("迁移已排队；请领取结果：/genesis settlement migrate-result " + receipt.id);
    }

    private List<String> poll(Player player, UUID id) {
        synchronized (admission) {
            expire();
            var receipt = receipts.get(id);
            if (closed || receipt == null || receipt.player != player || !receipt.owner.equals(player.getUniqueId()))
                return List.of(UNKNOWN);
            return receipt.lines == null ? List.of("迁移处理中，请稍后领取同一编号；无需再次提交。") : receipt.lines;
        }
    }

    private List<String> cancel(Player player, UUID id) {
        PlayerSettlementMigrationService.Submission submitted;
        synchronized (admission) {
            expire();
            var receipt = receipts.get(id);
            if (closed || receipt == null || receipt.player != player || !receipt.owner.equals(player.getUniqueId()))
                return List.of(UNKNOWN);
            submitted = receipt.submission;
        }
        // Completion callbacks acquire admission; never invoke cancellation while holding it.
        if (submitted != null) submitted.cancel();
        return List.of("已请求取消迁移；请领取同一编号确认结果。已经进入保存步骤的迁移仍可能完成。");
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
        private PlayerSettlementMigrationService.Submission submission;
        private List<String> lines;
        private long completedAt;
        private Receipt(Player player, UUID owner) {
            this.player = player; this.owner = owner;
        }
    }
}
