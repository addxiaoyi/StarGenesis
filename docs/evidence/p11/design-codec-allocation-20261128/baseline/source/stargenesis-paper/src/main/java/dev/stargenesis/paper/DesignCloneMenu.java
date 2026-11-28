package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignKind;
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

import java.util.List;
import java.util.UUID;

final class DesignCloneMenu implements Listener {
    private final DesignCloneService service;
    private final BlueprintPlayerStore blueprintState;
    private final ProgramPlayerStore programState;
    private final BlueprintEditorMenu blueprints;
    private final ProgramEditorMenu programs;

    DesignCloneMenu(DesignCloneService service,
                    BlueprintEditorMenu blueprints, ProgramEditorMenu programs) {
        this.service = service; this.blueprints = blueprints; this.programs = programs;
        blueprintState = blueprints.store();
        programState = programs.store();
    }

    void open(Player player, DesignKind kind, String artifactHash) {
        if (!player.hasPermission(permission(kind))) return;
        blueprintState.cancelView(player);
        programState.cancelView(player);
        if (kind == DesignKind.PROGRAM) {
            var request = programState.beginView(player);
            programState.prepareClone(player, service, artifactHash, (clone, failure) -> {
                if (!programState.takeView(player, request) || !player.hasPermission(permission(kind))) return;
                if (failure != null) player.sendMessage(Component.text(PlayerStateStore.failureMessage("无法复制设计：", failure)));
                else {
                    Holder holder = new Holder(player.getUniqueId(), kind);
                    holder.programClone = clone;
                    show(player, holder, clone.prepared());
                }
            });
            return;
        }
        var request = blueprintState.beginView(player);
        blueprintState.prepareClone(player, service, artifactHash, (clone, failure) -> {
            if (!blueprintState.takeView(player, request) || !player.hasPermission(permission(kind))) return;
            if (failure != null) player.sendMessage(Component.text(PlayerStateStore.failureMessage("无法复制设计：", failure)));
            else {
                Holder holder = new Holder(player.getUniqueId(), kind);
                holder.blueprintClone = clone;
                show(player, holder, clone.prepared());
            }
        });
    }

    private void show(Player player, Holder holder, DesignCloneService.Prepared prepared) {
        var metadata = prepared.source().metadata();
        holder.inventory = Bukkit.createInventory(holder, 27, Component.text("确认复制设计到草稿"));
        holder.inventory.setItem(4, item(Material.WRITABLE_BOOK, holder.kind + " · " + metadata.id().value(), List.of(
                "版本 " + metadata.version(), "作者 " + metadata.author(), "内容 " + metadata.hash(),
                "签名密钥 " + prepared.keyFingerprint(), "来源将按 ID、版本和完整哈希记录")));
        holder.inventory.setItem(11, item(Material.EMERALD, "确认替换个人草稿", List.of(
                "当前草稿和撤销历史将被替换", "已保存设计保持不变", "复制后须预览并保存才能运行或装配")));
        holder.inventory.setItem(15, item(Material.OAK_DOOR, "取消复制", List.of("保留当前草稿")));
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
        if (holder.kind == DesignKind.PROGRAM) {
            holder.busy = true;
            var request = programState.beginView(player);
            programState.cloneDraft(player, service, holder.programClone, (applied, failure) -> {
                holder.busy = false;
                boolean current = programState.takeView(player, request);
                if (player.getOpenInventory().getTopInventory() != holder.inventory) return;
                if (!player.hasPermission(permission(holder.kind))) { if (current) player.closeInventory(); return; }
                if (failure != null) player.sendMessage(Component.text(PlayerStateStore.failureMessage("复制未应用：", failure)));
                else cloned(player, holder, current);
            });
            return;
        }
        holder.busy = true;
        var request = blueprintState.beginView(player);
        blueprintState.cloneDraft(player, service, holder.blueprintClone, (applied, failure) -> {
            holder.busy = false;
            boolean current = blueprintState.takeView(player, request);
            if (player.getOpenInventory().getTopInventory() != holder.inventory) return;
            if (!player.hasPermission(permission(holder.kind))) { if (current) player.closeInventory(); return; }
            if (failure != null) player.sendMessage(Component.text(PlayerStateStore.failureMessage("复制未应用：", failure)));
            else cloned(player, holder, current);
        });
    }

    private void cloned(Player player, Holder holder, boolean current) {
        player.sendMessage(Component.text("设计已复制为个人草稿；请预览并保存。"));
        if (!current) return;
        player.closeInventory();
        try {
            if (holder.kind == DesignKind.BLUEPRINT) blueprints.open(player, false);
            else programs.open(player, false);
        } catch (IllegalArgumentException | IllegalStateException | SecurityException failure) {
            player.sendMessage(Component.text("草稿已保存，暂时无法打开编辑器：" + failure.getMessage()));
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof Holder) event.setCancelled(true);
    }

    private static String permission(DesignKind kind) { return kind == DesignKind.BLUEPRINT ? "stargenesis.blueprint" : "stargenesis.program"; }
    private static ItemStack item(Material material, String title, List<String> lore) {
        ItemStack item = new ItemStack(material);
        var meta = item.getItemMeta(); meta.displayName(Component.text(title)); meta.lore(lore.stream().map(Component::text).toList());
        item.setItemMeta(meta); return item;
    }
    private static final class Holder implements InventoryHolder {
        private final UUID owner;
        private final DesignKind kind;
        private Inventory inventory;
        private ProgramPlayerStore.Clone programClone;
        private BlueprintPlayerStore.Clone blueprintClone;
        private boolean busy;
        Holder(UUID owner, DesignKind kind) {
            this.owner = owner; this.kind = kind;
        }
        @Override public Inventory getInventory() { return inventory; }
    }
}
