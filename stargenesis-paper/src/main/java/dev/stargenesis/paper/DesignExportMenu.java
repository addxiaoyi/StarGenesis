package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignKind;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

final class DesignExportMenu implements Listener {
    private final DesignExportService service;
    private final BlueprintPlayerStore blueprintState;
    private final PlayerStateStore arenaState;
    private final NamespacedKey arenaSaved;

    private final ProgramPlayerStore programState;

    DesignExportMenu(JavaPlugin plugin, PlayerStateFileStore files, DesignExportService service, ProgramPlayerStore programs, BlueprintPlayerStore blueprints) {
        this.service = service;
        programState = programs;
        blueprintState = blueprints;
        arenaSaved = new NamespacedKey(plugin, "arena-ruleset-saved-v1");
        arenaState = new PlayerStateStore(files, "arena", new NamespacedKey(plugin, "arena-editor-checkpoint-v1"), arenaSaved);
    }

    void open(Player player, DesignKind kind, String id, String version, String sharing) {
        if (!player.hasPermission(permission(kind))) return;
        try {
            var request = DesignExportService.Request.parse(id, version, sharing);
            blueprintState.cancelView(player);
            programState.cancelView(player);
            if (kind == DesignKind.PROGRAM) {
                var view = programState.beginView(player);
                programState.prepareExport(player, service, request, (export, failure) -> {
                    if (!programState.takeView(player, view) || !player.hasPermission(permission(kind))) return;
                    if (failure != null) player.sendMessage(Component.text(PlayerStateStore.failureMessage("无法导出设计：", failure)));
                    else {
                        Holder holder = new Holder(player.getUniqueId(), kind, null);
                        holder.programExport = export;
                        show(player, holder, export.prepared(), request);
                    }
                });
                return;
            }
            if (kind == DesignKind.BLUEPRINT) {
                var view = blueprintState.beginView(player);
                blueprintState.prepareExport(player, service, request, (export, failure) -> {
                    if (!blueprintState.takeView(player, view) || !player.hasPermission(permission(kind))) return;
                    if (failure != null) player.sendMessage(Component.text(PlayerStateStore.failureMessage("无法导出设计：", failure)));
                    else {
                        Holder holder = new Holder(player.getUniqueId(), kind, null);
                        holder.blueprintExport = export;
                        show(player, holder, export.prepared(), request);
                    }
                });
                return;
            }
            byte[] saved = saved(player, kind);
            var prepared = service.prepare(player.getUniqueId(), saved, kind, request);
            Holder holder = new Holder(player.getUniqueId(), kind, new DesignExportService.Confirmation(player.getUniqueId(), kind, request, saved));
            show(player, holder, prepared, request);
        } catch (IllegalArgumentException | IllegalStateException | SecurityException failure) {
            player.sendMessage(Component.text("无法导出设计：" + failure.getMessage()));
        }
    }

    private void show(Player player, Holder holder, DesignExportService.Prepared prepared, DesignExportService.Request request) {
        var metadata = prepared.document().metadata();
        boolean cloneable = request.sharing() == DesignExportService.Sharing.CLONEABLE;
        holder.inventory = Bukkit.createInventory(holder, 27, Component.text("确认导出已保存设计"));
        holder.inventory.setItem(4, item(Material.WRITABLE_BOOK, holder.kind + " · " + metadata.id().value(), List.of(
                "版本 " + metadata.version(), "作者 " + metadata.author(), "原保存内容 " + prepared.savedHash(),
                "导出内容 " + metadata.hash(), "精确来源依赖保留")));
        holder.inventory.setItem(11, item(Material.EMERALD, cloneable ? "确认导出：允许公开读取和复制" : "确认导出：私有", List.of(
                "导出当前已保存版本，草稿不受影响", "文件需由管理员取出，作者离线签名后导入", "此操作不发布设计")));
        holder.inventory.setItem(15, item(Material.OAK_DOOR, "取消导出", List.of("不创建导出文件")));
        player.openInventory(holder.inventory);
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof Holder holder)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player) || !holder.owner.equals(player.getUniqueId())) return;
        if (!player.hasPermission(permission(holder.kind))) { player.closeInventory(); return; }
        if (event.getRawSlot() == 15) { player.closeInventory(); return; }
        if (event.getRawSlot() != 11 || holder.busy) return;
        programState.cancelView(player);
        blueprintState.cancelView(player);
        if (holder.kind == DesignKind.PROGRAM) {
            holder.busy = true;
            programState.export(player, service, holder.programExport, (result, failure) -> {
                holder.busy = false;
                if (player.getOpenInventory().getTopInventory() != holder.inventory) return;
                if (!player.hasPermission(permission(holder.kind))) { player.closeInventory(); return; }
                if (failure != null) player.sendMessage(Component.text(PlayerStateStore.failureMessage("导出未完成：", failure)));
                else exported(player, holder, result);
            });
            return;
        }
        if (holder.kind == DesignKind.BLUEPRINT) {
            holder.busy = true;
            blueprintState.export(player, service, holder.blueprintExport, (result, failure) -> {
                holder.busy = false;
                if (player.getOpenInventory().getTopInventory() != holder.inventory) return;
                if (!player.hasPermission(permission(holder.kind))) { player.closeInventory(); return; }
                if (failure != null) player.sendMessage(Component.text(PlayerStateStore.failureMessage("导出未完成：", failure)));
                else exported(player, holder, result);
            });
            return;
        }
        try {
            var result = holder.confirmation.apply(player.getUniqueId(), service, saved(player, holder.kind));
            exported(player, holder, result);
        } catch (IOException | IllegalArgumentException | IllegalStateException | SecurityException failure) {
            player.sendMessage(Component.text("导出未完成：" + failure.getMessage()));
        }
    }

    private void exported(Player player, Holder holder, DesignExportStore.Exported result) {
        player.closeInventory();
        player.sendMessage(Component.text("设计 JSON 已导出" + (result.existing() ? "（已有相同文件）" : "") + "："));
        player.sendMessage(Component.text(result.fileName()).clickEvent(ClickEvent.copyToClipboard(result.fileName())));
        player.sendMessage(Component.text("请管理员从 design-exports 取出此文件，交作者离线签名后导入。"));
        if (holder.kind == DesignKind.ARENA_RULESET)
            player.sendMessage(Component.text("竞技规则导入后仍须签名审核通过，才能发布和游玩。"));
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof Holder) event.setCancelled(true);
    }

    private byte[] saved(Player player, DesignKind kind) {
        return switch (kind) {
            case ARENA_RULESET -> arenaState.get(player, arenaSaved);
            default -> throw new IllegalArgumentException("不支持导出此设计类型。");
        };
    }
    private static String permission(DesignKind kind) {
        return switch (kind) {
            case BLUEPRINT -> "stargenesis.blueprint";
            case PROGRAM -> "stargenesis.program";
            case ARENA_RULESET -> "stargenesis.arena";
            default -> throw new IllegalArgumentException("不支持导出此设计类型。");
        };
    }
    private static ItemStack item(Material material, String title, List<String> lore) {
        ItemStack item = new ItemStack(material);
        var meta = item.getItemMeta(); meta.displayName(Component.text(title)); meta.lore(lore.stream().map(Component::text).toList());
        item.setItemMeta(meta); return item;
    }
    private static final class Holder implements InventoryHolder {
        private final UUID owner;
        private final DesignKind kind;
        private final DesignExportService.Confirmation confirmation;
        private Inventory inventory;
        private ProgramPlayerStore.Export programExport;
        private BlueprintPlayerStore.Export blueprintExport;
        private boolean busy;
        Holder(UUID owner, DesignKind kind, DesignExportService.Confirmation confirmation) {
            this.owner = owner; this.kind = kind; this.confirmation = confirmation;
        }
        @Override public Inventory getInventory() { return inventory; }
    }
}
