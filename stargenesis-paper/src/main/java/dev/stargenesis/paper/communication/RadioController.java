package dev.stargenesis.paper.communication;

import dev.stargenesis.design.Protocol;
import dev.stargenesis.paper.runtime.PlayerCommandQueue.Connection;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.logging.Level;

/** Captures player inputs and schedules responses; radio state and disk IO belong to one worker. */
public final class RadioController implements Listener, AutoCloseable {
    private final JavaPlugin plugin;
    private final RadioRuntime runtime;
    private final NamespacedKey chipProtocolKey;
    private final NamespacedKey chipHashKey;
    private final ScheduledTask ticker;
    private final int messagesPerTick;

    public RadioController(JavaPlugin plugin, int messagesPerTick) throws java.io.IOException {
        this.plugin = plugin;
        this.messagesPerTick = messagesPerTick;
        runtime = new RadioRuntime(plugin.getDataFolder().toPath(), messagesPerTick, plugin.getLogger());
        try {
            chipProtocolKey = new NamespacedKey(plugin, "knowledge_chip_protocol");
            chipHashKey = new NamespacedKey(plugin, "knowledge_chip_hash");
            plugin.getServer().getOnlinePlayers().forEach(player -> runtime.connected(player.getUniqueId()));
            plugin.getServer().getPluginManager().registerEvents(this, plugin);
            ticker = plugin.getServer().getGlobalRegionScheduler().runAtFixedRate(plugin, task -> {
                if (runtime.isClosed()) task.cancel();
                else runtime.requestTick();
            }, 1, 1);
        } catch (RuntimeException | Error failure) { runtime.close(); throw failure; }
    }

    public boolean handle(Player player, String[] args) {
        if (!player.hasPermission("stargenesis.radio")) {
            player.sendMessage("StarGenesis: permission denied (stargenesis.radio)");
            return true;
        }
        if (args.length == 0) { help(player); return true; }
        if (runtime.isClosed()) { player.sendMessage("虚拟无线信箱已停止。"); return true; }
        Connection connection = runtime.connection(player.getUniqueId());
        if (!runtime.isCurrent(connection)) return true;
        try {
            if (args[0].equalsIgnoreCase("chip")) chip(player, args);
            else {
                RadioRuntime.Operation operation = operation(player, args);
                if (operation == null) help(player);
                else runtime.execute(connection, operation, lines -> respond(player, connection, lines));
            }
        } catch (RejectedExecutionException fullOrStopped) {
            player.sendMessage(runtime.isClosed() ? "虚拟无线信箱已停止。" : "无线命令队列已满或连接已失效，请稍后重试。");
        } catch (IllegalArgumentException | SecurityException | IllegalStateException failure) {
            player.sendMessage("无线操作未完成：" + failure.getMessage());
        }
        return true;
    }

    /** Permissions and inventory are captured on the player thread; worker requests contain immutable values. */
    private RadioRuntime.Operation operation(Player player, String[] args) {
        UUID owner = player.getUniqueId();
        return switch (args[0].toLowerCase(Locale.ROOT)) {
            case "join" -> {
                requireLength(args, 6);
                Set<VirtualMessageBus.ProtocolKey> protocols = installedProtocols(player);
                var endpoint = new VirtualMessageBus.Endpoint(args[1], integer(args[2]), integer(args[3]), integer(args[4]), integer(args[5]));
                yield service -> {
                    service.join(owner, endpoint, protocols);
                    return List.of("已加入虚拟无线网络 " + endpoint.network() + " · position=" + endpoint.x() + ","
                            + endpoint.y() + "," + endpoint.z() + " · range=" + endpoint.radioRange()
                            + " · protocols=" + protocols.stream().map(key -> key.id().value()).sorted().toList());
                };
            }
            case "leave" -> {
                requireLength(args, 1);
                yield service -> { service.leave(owner); return List.of("已离开虚拟无线网络；未确认消息保留在收件箱。"); };
            }
            case "send" -> {
                var command = RadioSendCommand.parse(args);
                yield service -> {
                    var submission = service.send(owner, command.protocol(), command.recipient(), command.sequence(), command.payload());
                    return List.of(submission.queued() ? "消息已排入 tick=" + (service.tick() + 1) + " 可领取的虚拟信箱。"
                            : "重复消息已识别，未重复投递。");
                };
            }
            case "inbox" -> {
                if (args.length > 2) throw new IllegalArgumentException("用法：/genesis radio inbox [limit]");
                int limit = args.length == 2 ? integer(args[1]) : 16;
                yield service -> service.inbox(owner, limit);
            }
            case "ack" -> {
                var command = RadioAcknowledgement.parse(args);
                yield service -> List.of(service.acknowledge(owner, command) ? "消息已确认。" : "消息此前已确认。");
            }
            case "status" -> {
                requireLength(args, 1);
                int budget = messagesPerTick;
                yield service -> List.of("虚拟无线 tick=" + service.tick() + " · participants=" + service.participantCount()
                                + "/" + VirtualMessageBus.MAX_PARTICIPANTS + " · retained=" + service.retainedEvidenceCount()
                                + "/" + VirtualMessageBus.MAX_RETAINED_EVIDENCE
                                + " · archives=" + service.archiveCount() + "/" + RadioPersistence.MAX_ARCHIVES + " · messageBudget=" + budget,
                        "协议 " + RadioProtocol.ID.value() + " · hash=" + RadioProtocol.protocol().metadata().hash().substring(0, 12),
                        "Service protocol " + ServiceContractDefinition.PROTOCOL_ID.value() + " · hash="
                                + ServiceContractDefinition.protocol().metadata().hash().substring(0, 12) + " · active contracts=" + service.activeContracts());
            }
            case "contract" -> {
                requireLength(args, 2);
                String id = args[1];
                yield service -> {
                    var state = service.contract(owner, id);
                    return List.of("合同 " + state.id() + " · " + state.state() + " · units=" + state.fulfilledUnits()
                            + "/" + state.requestedUnits() + " · opened=" + state.createdAt() + " · expires=" + state.expiresAt());
                };
            }
            case "rotate" -> {
                requireLength(args, 1);
                if (!player.hasPermission("stargenesis.radio.manage"))
                    throw new SecurityException("permission denied (stargenesis.radio.manage)");
                yield service -> List.of("无线日志已归档为第 " + service.rotate() + " 段；旧消息和契约身份继续保留，新日志已开启。");
            }
            default -> null;
        };
    }

    private void respond(Player player, Connection connection, List<String> lines) {
        if (!runtime.isCurrent(connection)) return;
        try {
            player.getScheduler().run(plugin, task -> {
                if (runtime.isCurrent(connection) && player.isOnline()) lines.forEach(player::sendMessage);
            }, () -> { });
        } catch (RuntimeException failure) {
            plugin.getLogger().log(Level.FINE, "Radio response could not reach player " + connection.player(), failure);
        }
    }

    @Override public void close() {
        try { ticker.cancel(); }
        finally { runtime.close(); }
    }
    public boolean isStopped() { return runtime.isStopped(); }

    @EventHandler public void onJoin(PlayerJoinEvent event) {
        if (runtime.isClosed()) return;
        try { runtime.connected(event.getPlayer().getUniqueId()); }
        catch (RejectedExecutionException stopped) { }
    }

    @EventHandler public void onQuit(PlayerQuitEvent event) { runtime.disconnected(event.getPlayer().getUniqueId()); }

    private void chip(Player player, String[] args) {
        if (args.length > 2) throw new IllegalArgumentException("用法：/genesis radio chip [protocol ID]");
        ProtocolSelection selection = protocol(args.length == 2 ? args[1] : RadioProtocol.ID.value());
        ItemStack item = new ItemStack(Material.PAPER);
        var meta = item.getItemMeta();
        meta.displayName(Component.text("Knowledge Chip · " + selection.id().value()));
        meta.lore(List.of(Component.text("Protocol hash " + selection.protocol().metadata().hash().substring(0, 16)),
                Component.text("Pinned protocol schema v1"), Component.text("Simulation messaging only")));
        meta.getPersistentDataContainer().set(chipProtocolKey, PersistentDataType.STRING, selection.id().value());
        meta.getPersistentDataContainer().set(chipHashKey, PersistentDataType.STRING, selection.protocol().metadata().hash());
        item.setItemMeta(meta);
        Map<Integer, ItemStack> overflow = player.getInventory().addItem(item);
        if (!overflow.isEmpty()) throw new IllegalArgumentException("Inventory has no room for the protocol chip");
        player.sendMessage("已生成绑定 " + selection.id().value() + " 的知识芯片；使用 /genesis radio join 安装到虚拟端点。");
    }

    private java.util.Set<VirtualMessageBus.ProtocolKey> installedProtocols(Player player) {
        java.util.Set<VirtualMessageBus.ProtocolKey> installed = new java.util.HashSet<>();
        Map<String, ProtocolSelection> catalog = protocolCatalog();
        java.util.Arrays.stream(player.getInventory().getContents())
                .filter(item -> item != null && item.hasItemMeta())
                .map(ItemStack::getItemMeta)
                .forEach(meta -> {
                    String id = meta.getPersistentDataContainer().get(chipProtocolKey, PersistentDataType.STRING);
                    String hash = meta.getPersistentDataContainer().get(chipHashKey, PersistentDataType.STRING);
                    ProtocolSelection selection = catalog.get(id);
                    if (selection != null && selection.protocol().metadata().hash().equals(hash))
                        installed.add(new VirtualMessageBus.ProtocolKey(selection.id(), hash));
                });
        if (installed.isEmpty()) throw new IllegalArgumentException("背包中需要有效协议知识芯片；使用 /genesis radio chip [protocol ID]");
        return java.util.Set.copyOf(installed);
    }

    private void help(Player player) {
        player.sendMessage("/genesis radio chip [genesis:radio|genesis:service] | join <network> <x> <y> <z> <range> | leave | status");
        player.sendMessage("/genesis radio send <recipient UUID> <sequence> <channel> <value>");
        player.sendMessage("/genesis radio send contract <recipient UUID> <sequence> <contract> <offer|accept|fulfill|reject|cancel> <units>");
        player.sendMessage("/genesis radio inbox [limit] | ack <sender UUID> <message tick> <sequence> [genesis:radio|genesis:service] | contract <contract ID>");
        if (player.hasPermission("stargenesis.radio.manage"))
            player.sendMessage("/genesis radio rotate · 仅在无待确认消息及活跃契约时归档，旧身份不可复用。");
        player.sendMessage("虚拟无线使用 schema 校验与 tick 投递，不调用 Minecraft 聊天、世界或玩家库存。");
    }

    private int integer(String value) { return Integer.parseInt(value); }

    private ProtocolSelection protocol(String id) {
        ProtocolSelection selection = protocolCatalog().get(id);
        if (selection == null) throw new IllegalArgumentException("未知或未安装 protocol " + id);
        return selection;
    }

    private Map<String, ProtocolSelection> protocolCatalog() {
        return Map.of(
                RadioProtocol.ID.value(), new ProtocolSelection(RadioProtocol.ID, RadioProtocol.protocol()),
                ServiceContractDefinition.PROTOCOL_ID.value(), new ProtocolSelection(
                        ServiceContractDefinition.PROTOCOL_ID, ServiceContractDefinition.protocol()));
    }

    private record ProtocolSelection(dev.stargenesis.api.design.DesignId id, Protocol protocol) { }

    private void requireLength(String[] args, int expected) {
        if (args.length != expected) throw new IllegalArgumentException("参数数量不正确；使用 /genesis radio 查看用法");
    }
}
