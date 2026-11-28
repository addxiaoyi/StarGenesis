package dev.stargenesis.paper;

import dev.stargenesis.design.Blueprint;
import dev.stargenesis.design.ModuleCatalog;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

final class BlueprintAssemblyMenu implements Listener {
    private static final int SIZE = 54;
    private static final int WIDTH = 9;
    private static final int HEIGHT = 5;
    private static final int CELLS = WIDTH * HEIGHT;
    private static final int LAYER_DOWN = 45;
    private static final int LAYER_UP = 46;
    private static final int STATUS = 49;
    private static final int RESTART = 51;
    private static final int CLOSE = 53;

    private final BlueprintPlayerStore store;

    BlueprintAssemblyMenu(BlueprintPlayerStore store) { this.store = store; }

    void open(Player player, boolean reset) {
        if (!player.hasPermission("stargenesis.blueprint")) {
            player.sendMessage(Component.text("你没有装配蓝图的权限。"));
            return;
        }
        var request = store.beginView(player);
        store.assembly(player, reset, (state, failure) -> {
            if (!store.takeView(player, request) || !player.hasPermission("stargenesis.blueprint")) return;
            if (failure != null) {
                player.sendMessage(Component.text(PlayerStateStore.failureMessage("无法打开蓝图装配：", failure)));
                return;
            }
            AssemblyHolder holder = new AssemblyHolder(player.getUniqueId(), state);
            centerOnNext(holder);
            Inventory inventory = Bukkit.createInventory(holder, SIZE, Component.text("蓝图虚拟装配台"));
            holder.inventory = inventory;
            inventory.setContents(render(holder));
            player.openInventory(inventory);
        });
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        Inventory inventory = event.getView().getTopInventory();
        if (!(inventory.getHolder() instanceof AssemblyHolder holder)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player) || !holder.owner.equals(player.getUniqueId())) return;
        if (!player.hasPermission("stargenesis.blueprint")) {
            player.closeInventory();
            return;
        }
        int slot = event.getRawSlot();
        if (slot < 0 || slot >= SIZE) return;
        if (slot == CLOSE) {
            player.closeInventory();
            return;
        }
        if (holder.busy) return;
        store.cancelView(player);
        if (slot == LAYER_DOWN || slot == LAYER_UP) {
            int layer = Math.clamp(holder.layer + (slot == LAYER_DOWN ? -1 : 1), -16, 16);
            if (layer != holder.layer) {
                holder.layer = layer;
                inventory.setContents(render(holder));
            }
            return;
        }
        if (slot >= CELLS && slot != RESTART) return;
        if (slot < CELLS) {
            Blueprint.Component target = holder.session.nextComponent();
            if (target == null) {
                player.sendMessage(Component.text("蓝图装配已经完成。"));
                return;
            }
            int x = holder.centerX + slot % WIDTH - WIDTH / 2;
            int y = holder.centerY + slot / WIDTH - HEIGHT / 2;
            if (target.x() != x || target.y() != y || target.z() != holder.layer) {
                player.sendMessage(Component.text("下一组件位于 " + target.x() + ", " + target.y() + ", " + target.z()));
                return;
            }
        }
        holder.busy = true;
        var request = store.beginView(player);
        if (slot == RESTART) {
            store.assembly(player, true, (state, failure) -> completed(player, holder, request, state, null, failure, true));
        } else store.place(player, holder.session, holder.centerX + slot % WIDTH - WIDTH / 2,
                holder.centerY + slot / WIDTH - HEIGHT / 2, holder.layer,
                (change, failure) -> completed(player, holder, request, change == null ? null : change.state(),
                        change == null ? null : change.message(), failure, false));
    }

    private void completed(Player player, AssemblyHolder holder, PlayerMenuRequests.Request request,
                           BlueprintPlayerStore.AssemblyState state,
                           String message, RuntimeException failure, boolean reset) {
        holder.busy = false;
        boolean current = store.takeView(player, request);
        if (player.getOpenInventory().getTopInventory() != holder.inventory) return;
        if (!player.hasPermission("stargenesis.blueprint")) { if (current) player.closeInventory(); return; }
        if (failure != null) player.sendMessage(Component.text(PlayerStateStore.failureMessage("装配步骤未完成：", failure)));
        else {
            holder.session = state;
            centerOnNext(holder);
            player.sendMessage(Component.text(message != null ? message : reset ? "已从蓝图核心重新开始虚拟装配。"
                    : state.complete() ? "虚拟装配完成，共 " + state.totalComponents() + " 个模块。"
                    : "已装配 " + state.placedCount() + "/" + state.totalComponents() + "。"));
        }
        holder.inventory.setContents(render(holder));
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof AssemblyHolder) event.setCancelled(true);
    }

    private static void centerOnNext(AssemblyHolder holder) {
        Blueprint.Component next = holder.session.nextComponent();
        if (next != null) {
            holder.centerX = next.x();
            holder.centerY = next.y();
            holder.layer = next.z();
        }
    }

    private ItemStack[] render(AssemblyHolder holder) {
        ItemStack[] contents = new ItemStack[SIZE];
        Blueprint blueprint = holder.session.blueprint();
        Set<String> placed = new HashSet<>();
        holder.session.placedComponents().forEach(component -> placed.add(component.id()));
        Blueprint.Component next = holder.session.nextComponent();
        for (int row = 0; row < HEIGHT; row++) {
            for (int column = 0; column < WIDTH; column++) {
                int x = holder.centerX + column - WIDTH / 2;
                int y = holder.centerY + row - HEIGHT / 2;
                Blueprint.Component component = holder.session.componentAt(x, y, holder.layer);
                int slot = row * WIDTH + column;
                if (component == null) {
                    contents[slot] = item(Material.LIGHT_GRAY_STAINED_GLASS_PANE, "空格",
                            List.of("坐标 " + x + ", " + y + ", " + holder.layer));
                } else {
                    boolean assembled = placed.contains(component.id());
                    boolean ready = next != null && next.id().equals(component.id());
                    contents[slot] = item(material(component), (assembled ? "已装配 " : ready ? "下一组件 " : "待装配 ") + component.type(),
                            List.of("坐标 " + x + ", " + y + ", " + holder.layer, "朝向 " + component.rotation() * 90 + "°",
                                    ready ? "点击按蓝图坐标放置" : ""));
                }
            }
        }
        for (int slot = CELLS; slot < 45; slot++) contents[slot] = item(Material.GRAY_STAINED_GLASS_PANE, "", List.of());
        contents[LAYER_DOWN] = item(Material.SPECTRAL_ARROW, "下层 z=" + Math.max(-16, holder.layer - 1), List.of("切换虚拟高度层"));
        contents[LAYER_UP] = item(Material.SPECTRAL_ARROW, "上层 z=" + Math.min(16, holder.layer + 1), List.of("切换虚拟高度层"));
        contents[STATUS] = item(Material.COMPASS, "装配进度 " + holder.session.placedCount() + "/" + holder.session.totalComponents(),
                List.of("已形成连接 " + holder.session.completedConnections().size(), "模拟装配，不修改 Minecraft 世界或背包"));
        contents[RESTART] = item(Material.CLOCK, "从头装配", List.of("依据当前已保存蓝图重置进度"));
        List<String> connections = holder.session.completedConnections().stream().limit(3)
                .map(connection -> connection.from() + " ↔ " + connection.to()).toList();
        List<String> blueprintDetails = new ArrayList<>(List.of(blueprint.metadata().id().value(),
                "形态 " + holder.session.shapeHash().substring(0, 12),
                "连接端点 " + connections));
        contents[52] = item(Material.WRITABLE_BOOK, "已绑定蓝图", blueprintDetails);
        contents[CLOSE] = item(Material.OAK_DOOR, "关闭装配台", List.of("进度已保存到玩家数据"));
        return contents;
    }

    private static Material material(Blueprint.Component component) {
        return switch (component.type()) {
            case ModuleCatalog.CORE_TYPE -> Material.NETHER_STAR;
            case "genesis:frame" -> Material.IRON_BLOCK;
            case "genesis:collector" -> Material.IRON_PICKAXE;
            case "genesis:thruster" -> Material.FIREWORK_ROCKET;
            case "genesis:relay" -> Material.REDSTONE_LAMP;
            case "genesis:storage" -> Material.CHEST;
            case "genesis:repair" -> Material.ANVIL;
            default -> Material.IRON_INGOT;
        };
    }

    private static ItemStack item(Material material, String title, List<String> lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Component.text(title));
        meta.lore(lore.stream().filter(line -> !line.isEmpty()).map(Component::text).toList());
        stack.setItemMeta(meta);
        return stack;
    }

    private static final class AssemblyHolder implements InventoryHolder {
        private final UUID owner;
        private BlueprintPlayerStore.AssemblyState session;
        private Inventory inventory;
        private int centerX;
        private int centerY;
        private int layer;
        private boolean busy;

        private AssemblyHolder(UUID owner, BlueprintPlayerStore.AssemblyState session) {
            this.owner = owner;
            this.session = session;
        }

        @Override public Inventory getInventory() { return inventory; }
    }
}
