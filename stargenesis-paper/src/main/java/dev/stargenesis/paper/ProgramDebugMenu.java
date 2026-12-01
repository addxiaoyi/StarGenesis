package dev.stargenesis.paper;

import dev.stargenesis.design.Program;
import dev.stargenesis.design.ProgramDebugEvent;
import dev.stargenesis.design.TypedProgram;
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

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** An inventory-scoped, player-thread debugger; stepping only reads its captured snapshot. */
final class ProgramDebugMenu implements Listener {
    private static final int NODES_PER_PAGE = 45;
    private final LaboratoryMenu laboratory;

    ProgramDebugMenu(LaboratoryMenu laboratory) { this.laboratory = laboratory; }

    void open(Player player, Program program) {
        open(player, program, laboratory.store().beginView(player));
    }

    void open(Player player, Program program, PlayerMenuRequests.Request request) {
        if (!player.hasPermission("stargenesis.program")) throw new SecurityException("你没有调试行为图的权限。");
        var store = laboratory.store();
        store.debug(player, program, (session, failure) -> {
            if (!store.takeView(player, request) || !player.hasPermission("stargenesis.program")) return;
            if (failure != null) {
                player.sendMessage(Component.text(PlayerStateStore.failureMessage("无法调试行为图：", failure)));
                return;
            }
            DebugHolder holder = new DebugHolder(player.getUniqueId(), session);
            holder.inventory = Bukkit.createInventory(holder, 54, Component.text("行为图单步调试器"));
            holder.inventory.setContents(render(holder));
            player.openInventory(holder.inventory);
        });
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        Inventory inventory = event.getView().getTopInventory();
        if (!(inventory.getHolder() instanceof DebugHolder holder)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player) || !holder.owner.equals(player.getUniqueId())) return;
        if (!player.hasPermission("stargenesis.program")) { player.closeInventory(); return; }
        int slot = event.getRawSlot();
        if (slot < 0 || slot >= 54) return;
        if (slot == 53) { player.closeInventory(); return; }
        if (holder.busy) return;
        if (slot == 51 || slot == 52 || (slot < NODES_PER_PAGE
                && holder.page * NODES_PER_PAGE + slot >= holder.session.program().instructions().size())) return;
        int targetPage = holder.page;
        if (slot == 45) targetPage = Math.max(0, holder.page - 1);
        else if (slot == 50) targetPage = Math.min(pages(holder.session) - 1, holder.page + 1);
        if ((slot == 45 || slot == 50) && targetPage == holder.page) return;
        try {
            ProgramDebugSession debug = holder.session;
            if (slot < NODES_PER_PAGE) {
                int index = holder.page * NODES_PER_PAGE + slot;
                if (index < debug.program().instructions().size())
                    debug.toggleBreakpoint(debug.program().instructions().get(index).id());
            } else switch (slot) {
                case 45 -> holder.page = targetPage;
                case 46 -> { if (!debug.step()) return; }
                case 47 -> { if (!debug.continueExecution()) return; }
                case 48 -> { if (!debug.clearBreakpoints()) return; }
                case 49 -> { apply(player, holder); return; }
                case 50 -> holder.page = targetPage;
                default -> { }
            }
            laboratory.store().cancelView(player);
        } catch (IllegalArgumentException | IllegalStateException | SecurityException failure) {
            player.sendMessage(Component.text("调试操作未应用：" + failure.getMessage()));
            return;
        }
        inventory.setContents(render(holder));
    }

    private void apply(Player player, DebugHolder holder) {
        var application = holder.session.prepareApplication(player.getUniqueId());
        laboratory.store().cancelView(player);
        holder.busy = true;
        var request = laboratory.store().beginView(player);
        laboratory.store().apply(player, application, (result, failure) -> {
            holder.busy = false;
            if (failure == null) holder.session.markApplied();
            boolean current = laboratory.store().takeView(player, request);
            if (player.getOpenInventory().getTopInventory() != holder.inventory) return;
            if (!player.hasPermission("stargenesis.program")) { if (current) player.closeInventory(); return; }
            if (failure != null) {
                player.sendMessage(Component.text(PlayerStateStore.failureMessage("调试操作未应用：", failure)));
                return;
            }
            var run = result.run();
            player.sendMessage(Component.text("调试动作已保存 | 实验步 " + run.step().tick()
                    + " | 动作 " + run.execution().commands().size()));
            LaboratoryMenu.sendOutcome(player, run.step());
            holder.inventory.setContents(render(holder));
        });
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof DebugHolder) event.setCancelled(true);
    }

    private static int pages(ProgramDebugSession debug) {
        return Math.ceilDiv(debug.program().instructions().size(), NODES_PER_PAGE);
    }

    private static ItemStack[] render(DebugHolder holder) {
        ProgramDebugSession debug = holder.session;
        var result = debug.result();
        var breakpoints = debug.breakpoints();
        ItemStack[] items = new ItemStack[54];
        List<TypedProgram.Instruction> nodes = debug.program().instructions();
        for (int slot = 0; slot < NODES_PER_PAGE; slot++) {
            int index = holder.page * NODES_PER_PAGE + slot;
            if (index >= nodes.size()) continue;
            var node = nodes.get(index);
            // Successful trace entries form the executed instruction prefix.
            ProgramDebugEvent executed = index < result.instructionsExecuted() ? result.trace().get(index) : null;
            boolean breakpoint = breakpoints.contains(node.id());
            boolean next = !result.complete() && index == result.instructionsExecuted();
            List<String> lore = new ArrayList<>(List.of("指令 " + (index + 1),
                    "输入 " + node.inputs().stream().map(i -> nodes.get(i).id()).toList(),
                    executed == null ? next ? "下一条指令" : "尚未执行" : "已执行",
                    breakpoint ? "断点已设置；点击取消" : "点击设置断点"));
            if (executed != null) {
                if (!executed.output().isEmpty()) lore.add("输出 " + executed.output());
                executed.actions().forEach(action -> lore.add("拟执行 " + action.action() + " " + action.arguments()));
            }
            items[slot] = item(breakpoint ? Material.REDSTONE_TORCH : executed == null ? Material.PAPER : Material.LIME_DYE,
                    node.id() + " · " + node.operation(), lore);
        }
        items[45] = item(Material.ARROW, "上一页", List.of("节点页 " + (holder.page + 1) + "/" + pages(debug)));
        items[46] = item(Material.REPEATER, "单步执行", List.of("执行下一条指令，越过当前断点", "实验室保持不变"));
        items[47] = item(Material.COMPARATOR, "继续运行", List.of("运行至下个断点或结束", "再次继续会越过当前断点"));
        items[48] = item(Material.REDSTONE, "清除断点", List.of("当前断点 " + breakpoints.size()));
        items[49] = item(debug.canApply() ? Material.EMERALD : Material.GRAY_DYE,
                debug.applied() ? "动作已经应用" : "应用完整结果",
                List.of("只在成功执行完整行为图后可用", "实验室须与开始调试时一致", "成功保存后推进一个实验步"));
        items[50] = item(Material.ARROW, "下一页", List.of("节点页 " + (holder.page + 1) + "/" + pages(debug)));
        String status = debug.applied() ? "已应用" : debug.canApply() ? "已完成，等待应用"
                : result.complete() ? "执行失败 " + result.status()
                : debug.lastEvent() != null && debug.lastEvent().status().equals("BREAKPOINT")
                ? "断点 " + debug.lastEvent().nodeId() : "等待单步或继续";
        items[51] = item(Material.SPYGLASS, "调试状态 · " + status, List.of(
                "已执行 " + result.instructionsExecuted() + "/" + nodes.size() + " | 拟执行动作 " + result.commands().size(),
                "快照 tick " + debug.snapshot().tick(), "程序 " + debug.programHash().substring(0, 12),
                "世界 " + debug.snapshot().stateHash().substring(0, 12)));
        items[53] = item(Material.OAK_DOOR, "关闭调试器", List.of("丢弃未应用的预览和断点"));
        return items;
    }

    private static ItemStack item(Material material, String name, List<String> lore) {
        return MenuItems.create(material, name, lore);
    }

    private static final class DebugHolder implements InventoryHolder {
        private final UUID owner;
        private final ProgramDebugSession session;
        private Inventory inventory;
        private int page;
        private boolean busy;
        private DebugHolder(UUID owner, ProgramDebugSession session) { this.owner = owner; this.session = session; }
        @Override public Inventory getInventory() { return inventory; }
    }
}
