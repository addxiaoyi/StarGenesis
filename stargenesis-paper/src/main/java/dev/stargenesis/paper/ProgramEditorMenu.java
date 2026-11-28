package dev.stargenesis.paper;

import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.Program;
import dev.stargenesis.design.ProgramEditorSession;
import dev.stargenesis.design.TypedProgram;
import dev.stargenesis.api.design.DesignDocument;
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
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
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

    private final JavaPlugin plugin;
    private final LaboratoryMenu laboratory;
    private final ProgramDebugMenu debugger;
    private final DesignCodec codec = new DesignCodec();
    private final PlayerStateStore stateStore;
    private final NamespacedKey editorKey;
    private final NamespacedKey savedProgramKey;

    ProgramEditorMenu(JavaPlugin plugin, LaboratoryMenu laboratory, ProgramDebugMenu debugger, PlayerStateFileStore files) {
        this.plugin = plugin;
        this.laboratory = laboratory;
        this.debugger = debugger;
        editorKey = new NamespacedKey(plugin, "program-editor-checkpoint-v1");
        savedProgramKey = new NamespacedKey(plugin, "program-saved-v1");
        stateStore = new PlayerStateStore(files, "program", editorKey, savedProgramKey);
    }

    void open(Player player, boolean reset) {
        if (!player.hasPermission("stargenesis.program")) {
            player.sendMessage(Component.text("你没有编辑行为图的权限。"));
            return;
        }
        try {
            ProgramEditorSession session = loadEditor(player, reset);
            ProgramHolder holder = new ProgramHolder(player.getUniqueId(), session);
            Inventory inventory = Bukkit.createInventory(holder, SIZE, Component.text("有限行为图编辑器"));
            holder.inventory = inventory;
            inventory.setContents(render(holder));
            player.openInventory(inventory);
        } catch (IllegalArgumentException | IllegalStateException | SecurityException failure) {
            player.sendMessage(Component.text("无法打开行为图编辑器：" + failure.getMessage()));
        }
    }

    void runSaved(Player player) {
        try {
            Program program = loadSaved(player);
            if (program == null) {
                player.sendMessage(Component.text("请先在 /genesis program 中编译并保存行为图。"));
                return;
            }
            laboratory.runProgram(player, program);
        } catch (IllegalArgumentException | IllegalStateException | SecurityException failure) {
            player.sendMessage(Component.text(PlayerStateStore.failureMessage("已保存行为图无效：", failure)));
        }
    }

    void debugSaved(Player player) {
        try {
            Program program = loadSaved(player);
            if (program == null) {
                player.sendMessage(Component.text("请先在 /genesis program 中编译并保存行为图。"));
                return;
            }
            debugger.open(player, program);
        } catch (IllegalArgumentException | IllegalStateException | SecurityException failure) {
            player.sendMessage(Component.text("无法调试行为图：" + failure.getMessage()));
        }
    }

    void editDraft(Player player, String[] args) {
        if (!player.hasPermission("stargenesis.program")) {
            player.sendMessage(Component.text("你没有编辑行为图的权限。"));
            return;
        }
        try {
            ProgramDraftEdit edit = ProgramDraftEdit.parse(args);
            ProgramEditorSession staged = loadEditor(player, false);
            edit.apply(staged);
            persistEditor(player, staged);
            Inventory open = player.getOpenInventory().getTopInventory();
            if (open.getHolder() instanceof ProgramHolder holder && holder.playerId.equals(player.getUniqueId())) {
                holder.session = staged;
                holder.firstInput = null;
                holder.secondInput = null;
                holder.selectedForRemoval = false;
                open.setContents(render(holder));
            }
            player.sendMessage(Component.text("行为图草稿已更新：" + edit.nodeId()
                    + "。可撤销；在 /genesis program 中编译并保存后用于运行。"));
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
        if (slot == PREVIOUS_PAGE || slot == NEXT_PAGE || slot == PAGE_INFO) {
            int change = slot == PREVIOUS_PAGE ? -1 : slot == NEXT_PAGE ? 1 : 0;
            holder.page = ProgramEditorPage.clamp(holder.page + change, holder.session.draft().nodes().size());
            inventory.setContents(render(holder));
            return;
        }
        int nodeIndex = ProgramEditorPage.index(holder.page, slot, holder.session.draft().nodes().size());
        if (slot < NODE_SLOTS && nodeIndex < 0) return;
        if (slot < NODE_SLOTS && event.isRightClick()) {
            suggestNodeEdit(player, holder, nodeIndex);
            return;
        }
        try {
            if (handleViewAction(player, holder, slot, nodeIndex)) {
                inventory.setContents(render(holder));
                return;
            }
            ProgramHolder candidate = new ProgramHolder(holder, ProgramEditorSession.resume(player.getUniqueId(),
                    holder.session.encodeCheckpoint(codec), codec));
            TypedProgram preview = null;
            if (slot == SAVE) {
                String encoded = candidate.session.save(codec);
                stateStore.set(player, Map.of(savedProgramKey, encoded.getBytes(StandardCharsets.UTF_8),
                        editorKey, candidate.session.encodeCheckpoint(codec)));
            } else if (slot == PREVIEW) preview = candidate.session.preview();
            else if (slot < NODE_SLOTS) editNode(candidate, nodeIndex);
            else activate(candidate, slot);
            if (slot != SAVE) persistEditor(player, candidate.session);
            if (slot != UNDO && candidate.session.draft().nodes().size() > holder.session.draft().nodes().size())
                candidate.page = ProgramEditorPage.pages(candidate.session.draft().nodes().size()) - 1;
            // Keep the operation, ordered inputs and removal mode intact if persistence fails.
            holder.adopt(candidate);
            inventory.setContents(render(holder));
            if (preview != null) showPreview(player, preview);
            if (slot == SAVE)
                player.sendMessage(Component.text("行为图已编译验证并保存。使用 /genesis program run 在私人实验室运行。"));
        } catch (IllegalArgumentException | IllegalStateException failure) {
            player.sendMessage(Component.text(PlayerStateStore.failureMessage("行为图操作未应用：", failure)));
            inventory.setContents(render(holder));
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof ProgramHolder) event.setCancelled(true);
    }

    private ProgramEditorSession loadEditor(Player player, boolean reset) {
        if (!reset) {
            byte[] checkpoint = stateStore.get(player, editorKey);
            if (checkpoint != null) return ProgramEditorSession.resume(player.getUniqueId(), checkpoint, codec);
            Program saved = loadSaved(player);
            if (saved != null) return ProgramEditorSession.edit(player.getUniqueId(), saved);
        }
        ProgramEditorSession created = ProgramEditorSession.create(player.getUniqueId());
        persistEditor(player, created);
        return created;
    }

    private Program loadSaved(Player player) {
        byte[] stored = stateStore.get(player, savedProgramKey);
        if (stored == null) return null;
        String json = new String(stored, StandardCharsets.UTF_8);
        if (!java.util.Arrays.equals(stored, json.getBytes(StandardCharsets.UTF_8)))
            throw new IllegalArgumentException("Saved program contains invalid UTF-8");
        DesignDocument document = codec.load(json);
        if (!(document instanceof Program program)) throw new IllegalArgumentException("Saved design is not a program");
        if (!program.metadata().author().equals(player.getUniqueId()))
            throw new SecurityException("Saved program belongs to another player");
        return program;
    }

    private void editNode(ProgramHolder holder, int index) {
        String id = holder.session.draft().nodes().get(index).id();
        if (holder.selectedForRemoval) {
            holder.session.remove(id);
            holder.selectedForRemoval = false;
            holder.firstInput = null;
            holder.secondInput = null;
            return;
        }
        Program.Operation operation = holder.session.operations().get(holder.operationIndex);
        if (holder.session.inputCount(operation) == 0) {
            holder.session.append(operation, List.of());
            return;
        }
        holder.session.append(operation, List.of(id));
        holder.firstInput = null;
        holder.secondInput = null;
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
            if (holder.firstInput == null) holder.firstInput = id;
            else if (holder.firstInput.equals(id)) holder.firstInput = null;
            else if (holder.secondInput == null) holder.secondInput = id;
            else if (holder.firstInput.equals(holder.secondInput)) holder.secondInput = id;
            else {
                holder.firstInput = holder.secondInput;
                holder.secondInput = id;
            }
            return true;
        }
        if (slot == OPERATION) {
            holder.operationIndex = (holder.operationIndex + 1) % holder.session.operations().size();
            holder.firstInput = null;
            holder.secondInput = null;
        } else if (slot == FIRST_INPUT) {
            if (inputCount == 0) return false;
            if (holder.firstInput == null) player.sendMessage(Component.text("先点击一个匹配类型的节点。"));
            else player.sendMessage(Component.text("首输入：" + holder.firstInput));
        } else if (slot == SECOND_INPUT) {
            if (holder.secondInput == null) player.sendMessage(Component.text("先点击第二个匹配类型的节点。"));
            else {
                if (inputCount != 2) player.sendMessage(Component.text("当前操作不需要第二个输入节点。"));
                else if (holder.firstInput == null)
                    player.sendMessage(Component.text("请先在图中选择两个输入节点。"));
                else return false;
                holder.firstInput = null;
                holder.secondInput = null;
            }
        } else if (slot == REMOVE) {
            holder.selectedForRemoval = !holder.selectedForRemoval;
            holder.firstInput = null;
            holder.secondInput = null;
        } else if (slot == UNDO && !holder.session.canUndo()) {
            player.sendMessage(Component.text("没有可撤销的编辑。"));
            holder.firstInput = null;
            holder.secondInput = null;
        } else return false;
        return true;
    }

    private void activate(ProgramHolder holder, int slot) {
        Program.Operation operation = holder.session.operations().get(holder.operationIndex);
        if (slot == FIRST_INPUT) {
            holder.session.append(operation, List.of());
        } else if (slot == SECOND_INPUT) {
            holder.session.append(operation, List.of(holder.firstInput, holder.secondInput));
            holder.firstInput = null;
            holder.secondInput = null;
        } else if (slot == PARAMETER) {
            holder.session.cycleParameters();
        } else if (slot == UNDO) {
            holder.session.undo();
            holder.firstInput = null;
            holder.secondInput = null;
        }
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

    private void persistEditor(Player player, ProgramEditorSession session) {
        stateStore.set(player, editorKey, session.encodeCheckpoint(codec));
    }

    private ItemStack[] render(ProgramHolder holder) {
        ItemStack[] contents = new ItemStack[SIZE];
        List<Program.Node> nodes = holder.session.draft().nodes();
        holder.page = ProgramEditorPage.clamp(holder.page, nodes.size());
        for (int slot = 0; slot < NODE_SLOTS; slot++) {
            int index = ProgramEditorPage.index(holder.page, slot, nodes.size());
            if (index < 0) {
                contents[slot] = item(Material.LIGHT_GRAY_STAINED_GLASS_PANE, "空节点槽", List.of("当前节点 " + nodes.size() + "/" + ProgramEditorSession.MAX_EDITOR_NODES));
                continue;
            }
            Program.Node node = nodes.get(index);
            List<String> lore = new ArrayList<>(List.of("输入 " + node.inputType() + " | 输出 " + node.outputType(),
                    "参数 " + node.parameters(), "连线来自 " + holder.session.draft().edges().stream()
                            .filter(edge -> edge.to().equals(node.id())).map(Program.Edge::from).toList(),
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
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Component.text(title));
        meta.lore(lore.stream().filter(line -> !line.isEmpty()).map(Component::text).toList());
        stack.setItemMeta(meta);
        return stack;
    }

    private static final class ProgramHolder implements InventoryHolder {
        private final UUID playerId;
        private ProgramEditorSession session;
        private Inventory inventory;
        private int operationIndex;
        private int page;
        private String firstInput;
        private String secondInput;
        private boolean selectedForRemoval;

        private ProgramHolder(UUID playerId, ProgramEditorSession session) {
            this.playerId = playerId;
            this.session = session;
        }

        private ProgramHolder(ProgramHolder source, ProgramEditorSession session) {
            playerId = source.playerId;
            adopt(source);
            this.session = session;
        }

        private void adopt(ProgramHolder source) {
            session = source.session;
            operationIndex = source.operationIndex;
            page = source.page;
            firstInput = source.firstInput;
            secondInput = source.secondInput;
            selectedForRemoval = source.selectedForRemoval;
        }

        @Override public Inventory getInventory() { return inventory; }
    }
}
