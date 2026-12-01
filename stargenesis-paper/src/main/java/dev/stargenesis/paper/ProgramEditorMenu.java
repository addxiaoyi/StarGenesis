package dev.stargenesis.paper;

import dev.stargenesis.design.Program;
import dev.stargenesis.design.ProgramEditorSession;
import dev.stargenesis.design.TypedProgram;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class ProgramEditorMenu implements Listener {
    private static final int SIZE = 54;
    private static final int NODE_SLOTS = ProgramEditorPage.SIZE;
    private static final int PREVIOUS_PAGE = 42, PAGE_INFO = 43, NEXT_PAGE = 44;
    private static final int OPERATION = 45;
    private static final int FIRST_INPUT = 46;
    private static final int SECOND_INPUT = 47;
    private static final int PARAMETER = 48;
    private static final int REMOVE = 49;
    private static final int UNDO = 50;
    private static final int PREVIEW = 51;
    private static final int SAVE = 52;
    private static final int CLOSE = 53;

    private final LaboratoryMenu laboratory;
    private final ProgramDebugMenu debugger;
    private final ProgramPlayerStore store;

    ProgramEditorMenu(JavaPlugin plugin, LaboratoryMenu laboratory, ProgramDebugMenu debugger, PlayerStateFileStore files, PlayerMenuRequests menus) {
        this.laboratory = laboratory;
        this.debugger = debugger;
        store = new ProgramPlayerStore(plugin, files, menus);
    }

    ProgramPlayerStore store() { return store; }
    boolean close() { return store.close(); }
    @EventHandler public void onJoin(PlayerJoinEvent event) { store.connected(event.getPlayer()); }
    @EventHandler public void onQuit(PlayerQuitEvent event) { store.disconnected(event.getPlayer()); }

    void open(Player player, boolean reset) {
        if (!player.hasPermission("stargenesis.program")) {
            player.sendMessage(Component.text("你没有编辑行为图的权限。"));
            return;
        }
        var request = store.beginView(player);
        store.load(player, reset, (state, failure) -> {
            if (!store.takeView(player, request) || !player.hasPermission("stargenesis.program")) return;
            if (failure != null) {
                player.sendMessage(Component.text(PlayerStateStore.failureMessage("无法打开行为图编辑器：", failure)));
                return;
            }
            ProgramHolder holder = new ProgramHolder(player.getUniqueId(), state);
            Inventory inventory = Bukkit.createInventory(holder, SIZE, Component.text("有限行为图编辑器"));
            holder.inventory = inventory;
            inventory.setContents(render(holder));
            player.openInventory(inventory);
        });
    }

    void runSaved(Player player) {
        if (!player.hasPermission("stargenesis.program")) return;
        Inventory origin = player.getOpenInventory().getTopInventory();
        store.cancelView(player);
        store.saved(player, (program, failure) -> {
            if (!player.hasPermission("stargenesis.program")) return;
            if (failure != null) player.sendMessage(Component.text(PlayerStateStore.failureMessage("已保存行为图无效：", failure)));
            else if (program == null) player.sendMessage(Component.text("请先在 /genesis program 中编译并保存行为图。"));
            else laboratory.runProgram(player, program, origin);
        });
    }

    void debugSaved(Player player) {
        if (!player.hasPermission("stargenesis.program")) return;
        var request = store.beginView(player);
        store.saved(player, (program, failure) -> {
            if (!store.currentView(player, request) || !player.hasPermission("stargenesis.program")) return;
            if (failure != null || program == null) {
                store.takeView(player, request);
                player.sendMessage(Component.text(failure != null ? PlayerStateStore.failureMessage("无法调试行为图：", failure)
                        : "请先在 /genesis program 中编译并保存行为图。"));
            } else debugger.open(player, program, request);
        });
    }

    void editDraft(Player player, String[] args) {
        if (!player.hasPermission("stargenesis.program")) {
            player.sendMessage(Component.text("你没有编辑行为图的权限。"));
            return;
        }
        try {
            ProgramDraftEdit edit = ProgramDraftEdit.parse(args);
            Inventory origin = player.getOpenInventory().getTopInventory();
            store.cancelView(player);
            store.edit(player, edit, (state, failure) -> {
                if (!player.hasPermission("stargenesis.program")) return;
                if (failure != null) {
                    player.sendMessage(Component.text(PlayerStateStore.failureMessage("行为图操作未应用：", failure)));
                    return;
                }
                if (player.getOpenInventory().getTopInventory() == origin && origin.getHolder() instanceof ProgramHolder holder
                        && holder.playerId.equals(player.getUniqueId())) {
                    holder.session = state;
                    holder.clearInputs();
                    origin.setContents(render(holder));
                }
                player.sendMessage(Component.text("行为图草稿已更新：" + edit.nodeId()
                        + "。可撤销；在 /genesis program 中编译并保存后用于运行。"));
            });
        } catch (IllegalArgumentException | IllegalStateException | SecurityException failure) {
            player.sendMessage(Component.text(PlayerStateStore.failureMessage("行为图操作未应用：", failure)));
        }
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        Inventory inventory = event.getView().getTopInventory();
        if (!(inventory.getHolder() instanceof ProgramHolder holder)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player) || !holder.playerId.equals(player.getUniqueId())) return;
        if (!player.hasPermission("stargenesis.program")) {
            player.closeInventory();
            return;
        }
        int slot = event.getRawSlot();
        if (slot < 0 || slot >= SIZE) return;
        if (slot == CLOSE) { player.closeInventory(); return; }
        if (holder.busy) return;
        if (slot == PAGE_INFO) return;
        if (slot == PREVIOUS_PAGE || slot == NEXT_PAGE) {
            int change = slot == PREVIOUS_PAGE ? -1 : 1;
            int page = ProgramEditorPage.clamp(holder.page + change, holder.session.draft().nodes().size());
            if (page == holder.page) return;
            store.cancelView(player);
            holder.page = page;
            inventory.setContents(render(holder));
            return;
        }
        int nodeIndex = ProgramEditorPage.index(holder.page, slot, holder.session.draft().nodes().size());
        if (slot < NODE_SLOTS && nodeIndex < 0) return;
        if (slot < NODE_SLOTS && event.isRightClick()) {
            store.cancelView(player);
            suggestNodeEdit(player, holder, nodeIndex);
            return;
        }
        try {
            if (handleViewAction(player, holder, slot, nodeIndex)) return;
            ProgramPlayerStore.Edit edit = editFor(holder, slot, nodeIndex);
            store.cancelView(player);
            holder.busy = true;
            var request = store.beginView(player);
            store.change(player, holder.session, edit, (change, failure) -> {
                holder.busy = false;
                boolean current = store.takeView(player, request);
                if (player.getOpenInventory().getTopInventory() != inventory) return;
                if (!player.hasPermission("stargenesis.program")) { if (current) player.closeInventory(); return; }
                if (failure != null) {
                    player.sendMessage(Component.text(PlayerStateStore.failureMessage("行为图操作未应用：", failure)));
                    return;
                } else {
                    int previousCount = holder.session.draft().nodes().size();
                    holder.session = change.state();
                    if (change.message() != null) {
                        holder.clearInputs();
                        player.sendMessage(Component.text(change.message()));
                    } else {
                        if (edit.action() == ProgramPlayerStore.Action.REMOVE || edit.action() == ProgramPlayerStore.Action.UNDO
                                || edit.action() == ProgramPlayerStore.Action.APPEND) holder.clearInputs();
                        if (edit.action() != ProgramPlayerStore.Action.UNDO && holder.session.draft().nodes().size() > previousCount)
                            holder.page = ProgramEditorPage.pages(holder.session.draft().nodes().size()) - 1;
                        if (change.preview() != null) showPreview(player, change.preview());
                        if (change.saved()) player.sendMessage(Component.text("行为图已编译验证并保存。使用 /genesis program run 在私人实验室运行。"));
                    }
                }
                inventory.setContents(render(holder));
            });
        } catch (IllegalArgumentException | IllegalStateException | SecurityException failure) {
            holder.busy = false;
            player.sendMessage(Component.text(PlayerStateStore.failureMessage("行为图操作未应用：", failure)));
            inventory.setContents(render(holder));
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof ProgramHolder) event.setCancelled(true);
    }

    private ProgramPlayerStore.Edit editFor(ProgramHolder holder, int slot, int nodeIndex) {
        var operation = holder.session.operations().get(holder.operationIndex);
        if (slot < NODE_SLOTS) {
            String node = holder.session.draft().nodes().get(nodeIndex).id();
            if (holder.selectedForRemoval) return new ProgramPlayerStore.Edit(ProgramPlayerStore.Action.REMOVE, null, List.of(), node);
            return new ProgramPlayerStore.Edit(ProgramPlayerStore.Action.APPEND, operation,
                    holder.session.inputCount(operation) == 0 ? List.of() : List.of(node), null);
        }
        return switch (slot) {
            case FIRST_INPUT -> new ProgramPlayerStore.Edit(ProgramPlayerStore.Action.APPEND, operation, List.of(), null);
            case SECOND_INPUT -> new ProgramPlayerStore.Edit(ProgramPlayerStore.Action.APPEND, operation, List.of(holder.firstInput, holder.secondInput), null);
            case PARAMETER -> ProgramPlayerStore.Edit.simple(ProgramPlayerStore.Action.PARAMETER);
            case UNDO -> ProgramPlayerStore.Edit.simple(ProgramPlayerStore.Action.UNDO);
            case PREVIEW -> ProgramPlayerStore.Edit.simple(ProgramPlayerStore.Action.PREVIEW);
            case SAVE -> ProgramPlayerStore.Edit.simple(ProgramPlayerStore.Action.SAVE);
            default -> throw new IllegalArgumentException("未知行为图操作。");
        };
    }

    private void suggestNodeEdit(Player player, ProgramHolder holder, int slot) {
        List<Program.Node> nodes = holder.session.draft().nodes();
        if (slot >= nodes.size()) return;
        Program.Node node = nodes.get(slot);
        player.closeInventory();
        player.sendMessage(Component.text("编辑节点 " + node.id() + " · " + node.operation()
                + "；点击下方命令，修改后发送。输入顺序决定运算顺序。"));
        if (!node.parameters().isEmpty()) {
            String command = "/genesis program params " + node.id() + " " + node.parameters().entrySet().stream()
                    .sorted(Map.Entry.comparingByKey()).map(e -> e.getKey() + "=" + e.getValue())
                    .collect(java.util.stream.Collectors.joining(" "));
            player.sendMessage(Component.text(command).clickEvent(ClickEvent.suggestCommand(command)));
        }
        if (holder.session.inputCount(node.operation()) > 0) {
            String command = "/genesis program inputs " + node.id() + " " + holder.session.draft().edges().stream()
                    .filter(e -> e.to().equals(node.id())).map(Program.Edge::from)
                    .collect(java.util.stream.Collectors.joining(" "));
            player.sendMessage(Component.text(command).clickEvent(ClickEvent.suggestCommand(command)));
        }
        if (node.parameters().isEmpty() && holder.session.inputCount(node.operation()) == 0)
            player.sendMessage(Component.text("此节点没有可调整的参数或输入。"));
    }

    private boolean handleViewAction(Player player, ProgramHolder holder, int slot, int nodeIndex) {
        Program.Operation operation = holder.session.operations().get(holder.operationIndex);
        int inputCount = holder.session.inputCount(operation);
        if (slot < NODE_SLOTS) {
            if (holder.selectedForRemoval || inputCount == 0) return false;
            Program.Node node = holder.session.draft().nodes().get(nodeIndex);
            if (node.outputType() != inputType(operation)) {
                player.sendMessage(Component.text("所选节点输出类型与当前操作输入不匹配。"));
                return true;
            }
            if (inputCount == 1) return false;
            String id = node.id();
            store.cancelView(player);
            if (holder.firstInput == null) holder.firstInput = id;
            else if (holder.firstInput.equals(id)) holder.firstInput = null;
            else if (holder.secondInput == null) holder.secondInput = id;
            else if (holder.firstInput.equals(holder.secondInput)) holder.secondInput = id;
            else {
                holder.firstInput = holder.secondInput;
                holder.secondInput = id;
            }
        } else if (slot == OPERATION) {
            store.cancelView(player);
            holder.operationIndex = (holder.operationIndex + 1) % holder.session.operations().size();
            holder.firstInput = null;
            holder.secondInput = null;
        } else if (slot == FIRST_INPUT) {
            if (inputCount == 0) return false;
            if (holder.firstInput == null) player.sendMessage(Component.text("先点击一个匹配类型的节点。"));
            else player.sendMessage(Component.text("首输入：" + holder.firstInput));
            return true;
        } else if (slot == SECOND_INPUT) {
            if (holder.secondInput == null) {
                player.sendMessage(Component.text("先点击第二个匹配类型的节点。"));
                return true;
            }
            if (inputCount != 2) player.sendMessage(Component.text("当前操作不需要第二个输入节点。"));
            else if (holder.firstInput == null)
                player.sendMessage(Component.text("请先在图中选择两个输入节点。"));
            else return false;
            store.cancelView(player);
            holder.firstInput = null;
            holder.secondInput = null;
        } else if (slot == REMOVE) {
            store.cancelView(player);
            holder.selectedForRemoval = !holder.selectedForRemoval;
            holder.firstInput = null;
            holder.secondInput = null;
        } else if (slot == UNDO && !holder.session.canUndo()) {
            player.sendMessage(Component.text("没有可撤销的编辑。"));
            if (holder.firstInput == null && holder.secondInput == null) return true;
            store.cancelView(player);
            holder.firstInput = null;
            holder.secondInput = null;
        } else return false;
        holder.inventory.setContents(render(holder));
        return true;
    }

    private void showPreview(Player player, TypedProgram compiled) {
        player.sendMessage(Component.text("编译成功 | typed IR 指令 " + compiled.instructions().size()
                + " | 每步上限 " + compiled.maxInstructionsPerStep()));
        compiled.instructions().stream().limit(8).forEach(instruction -> player.sendMessage(Component.text(
                instruction.id() + " " + instruction.operation() + " " + instruction.inputType() + " → " + instruction.outputType())));
    }

    private static Program.ValueType inputType(Program.Operation operation) {
        return switch (operation) {
            case SENSE, CONSTANT, VECTOR, WAIT -> Program.ValueType.NONE;
            case AND, OR, XOR, NOT, SELECT, VECTOR_SELECT -> Program.ValueType.BOOLEAN;
            case COMPARE, ADD, SUBTRACT, MULTIPLY, DIVIDE, REMAINDER, MIN, MAX, ABS, NEGATE, CLAMP -> Program.ValueType.INTEGER;
            case EQUAL -> Program.ValueType.INTEGER;
            case MOVE -> Program.ValueType.VECTOR;
            case HARVEST, DEPOSIT -> Program.ValueType.RESOURCE;
        };
    }

    private ItemStack[] render(ProgramHolder holder) {
        ItemStack[] contents = new ItemStack[SIZE];
        Program draft = holder.session.draft();
        List<Program.Node> nodes = draft.nodes();
        Map<String, List<String>> incoming = new HashMap<>();
        for (Program.Edge edge : draft.edges())
            incoming.computeIfAbsent(edge.to(), ignored -> new ArrayList<>()).add(edge.from());
        holder.page = ProgramEditorPage.clamp(holder.page, nodes.size());
        for (int slot = 0; slot < NODE_SLOTS; slot++) {
            int index = ProgramEditorPage.index(holder.page, slot, nodes.size());
            if (index < 0) {
                contents[slot] = item(Material.LIGHT_GRAY_STAINED_GLASS_PANE, "空节点槽", List.of("当前节点 " + nodes.size() + "/" + ProgramEditorSession.MAX_EDITOR_NODES));
                continue;
            }
            Program.Node node = nodes.get(index);
            List<String> lore = new ArrayList<>(List.of("输入 " + node.inputType() + " | 输出 " + node.outputType(),
                    "参数 " + node.parameters(), "连线来自 " + incoming.getOrDefault(node.id(), List.of()),
                    "左键作为类型化输入；右键编辑此节点"));
            if (node.id().equals(holder.firstInput)) lore.add("已选为第一输入");
            if (node.id().equals(holder.secondInput)) lore.add("已选为第二输入");
            if (holder.selectedForRemoval) lore.add("点击删除此节点及其下游");
            contents[slot] = item(material(node.operation()), node.id() + " · " + node.operation(), lore);
        }
        List<String> pageInfo = List.of("节点页 " + (holder.page + 1) + "/" + ProgramEditorPage.pages(nodes.size()),
                "当前节点 " + nodes.size() + "/" + ProgramEditorSession.MAX_EDITOR_NODES,
                "翻页保留当前操作与输入选择");
        contents[PREVIOUS_PAGE] = item(Material.ARROW, "上一页", pageInfo);
        contents[PAGE_INFO] = item(Material.BOOK, "行为图节点", pageInfo);
        contents[NEXT_PAGE] = item(Material.ARROW, "下一页", pageInfo);
        Program.Operation operation = holder.session.operations().get(holder.operationIndex);
        int needed = holder.session.inputCount(operation);
        contents[OPERATION] = item(Material.REDSTONE, "操作 " + operation,
                List.of("输入类型 " + inputType(operation), "需要输入节点 " + needed, "点击轮换有限操作"));
        contents[FIRST_INPUT] = item(Material.COMPARATOR, needed == 0 ? "添加无输入节点" : "第一输入",
                List.of(needed == 0 ? "点击添加当前操作" : holder.firstInput == null ? "未选择，先点击图中节点" : holder.firstInput));
        contents[SECOND_INPUT] = item(Material.REPEATER, "第二输入",
                List.of(needed == 2 ? holder.secondInput == null ? "未选择" : holder.secondInput : "当前操作无需第二输入"));
        contents[PARAMETER] = item(Material.WRITABLE_BOOK, "轮换参数模板", List.of("当前模板索引 " + holder.session.parameterChoice(),
                "传感器、方向和比较符使用有限服务端选项"));
        contents[REMOVE] = item(holder.selectedForRemoval ? Material.BARRIER : Material.IRON_PICKAXE,
                holder.selectedForRemoval ? "取消删除选择" : "删除节点", List.of("选择后点击节点，其下游节点也会移除"));
        contents[UNDO] = item(Material.SPECTRAL_ARROW, "撤销", List.of(holder.session.canUndo() ? "撤销最近编辑" : "没有可撤销编辑"));
        contents[PREVIEW] = item(Material.SPYGLASS, "编译预览", List.of("检查 typed IR、拓扑顺序与指令预算"));
        contents[SAVE] = item(Material.EMERALD, "验证并保存", List.of("需要当前草稿编译预览通过"));
        contents[CLOSE] = item(Material.OAK_DOOR, "关闭编辑器", List.of("草稿和撤销历史保存在玩家检查点"));
        return contents;
    }

    private static Material material(Program.Operation operation) {
        return switch (operation) {
            case SENSE -> Material.COMPASS;
            case CONSTANT -> Material.AMETHYST_SHARD;
            case COMPARE, AND, OR, XOR, NOT, EQUAL, SELECT, VECTOR_SELECT -> Material.COMPARATOR;
            case VECTOR, MOVE -> Material.ARROW;
            case HARVEST -> Material.IRON_PICKAXE;
            case DEPOSIT -> Material.CHEST;
            case WAIT -> Material.CLOCK;
            default -> Material.REDSTONE;
        };
    }

    private static ItemStack item(Material material, String title, List<String> lore) {
        return MenuItems.withoutEmptyLines(material, title, lore);
    }

    private static final class ProgramHolder implements InventoryHolder {
        private final UUID playerId;
        private ProgramPlayerStore.State session;
        private Inventory inventory;
        private int operationIndex;
        private int page;
        private String firstInput;
        private String secondInput;
        private boolean selectedForRemoval;
        private boolean busy;

        private ProgramHolder(UUID playerId, ProgramPlayerStore.State session) {
            this.playerId = playerId;
            this.session = session;
        }

        private void clearInputs() {
            firstInput = null;
            secondInput = null;
            selectedForRemoval = false;
        }

        @Override public Inventory getInventory() { return inventory; }
    }
}
