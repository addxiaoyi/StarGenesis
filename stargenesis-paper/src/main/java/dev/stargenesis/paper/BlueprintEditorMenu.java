package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignDocument;
import dev.stargenesis.design.Blueprint;
import dev.stargenesis.design.BlueprintAnalysis;
import dev.stargenesis.design.BlueprintEditorSession;
import dev.stargenesis.design.BlueprintPreview;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.ModuleCatalog;
import dev.stargenesis.design.ModuleDefinition;
import dev.stargenesis.design.BlueprintBudget;
import net.kyori.adventure.text.Component;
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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class BlueprintEditorMenu implements Listener {
    private static final int SIZE = 54;
    private static final int WIDTH = BlueprintViewport.WIDTH;
    private static final int HEIGHT = BlueprintViewport.HEIGHT;
    private static final int BOARD_CELLS = WIDTH * HEIGHT;
    private static final int LAYER_DOWN = 45;
    private static final int LAYER_UP = 46;
    private static final int MODULE = 47;
    private static final int MODE = 48;
    private static final int ROTATE = 49;
    private static final int REMOVE = 50;
    private static final int UNDO = 51;
    private static final int PREVIEW = 52;
    private static final int SAVE = 53;

    private final JavaPlugin plugin;
    private final DesignCodec codec = new DesignCodec();
    private final ModuleCatalog catalog = ModuleCatalog.standard();
    private final BlueprintBudget budget = BlueprintBudget.standard();
    private final PlayerStateStore stateStore;
    private final NamespacedKey checkpointKey;
    private final NamespacedKey savedBlueprintKey;
    private final List<ModuleDefinition> placeable;

    BlueprintEditorMenu(JavaPlugin plugin, PlayerStateFileStore files) {
        this.plugin = plugin;
        checkpointKey = new NamespacedKey(plugin, "blueprint-editor-checkpoint-v1");
        savedBlueprintKey = new NamespacedKey(plugin, "blueprint-saved-v1");
        stateStore = new PlayerStateStore(files, "blueprint", checkpointKey, savedBlueprintKey);
        placeable = catalog.definitions().stream().filter(definition -> !definition.isCore())
                .sorted(java.util.Comparator.comparing(ModuleDefinition::type)).toList();
    }

    Blueprint loadSaved(Player player) {
        byte[] stored = stateStore.get(player, savedBlueprintKey);
        if (stored == null) return null;
        String json = new String(stored, StandardCharsets.UTF_8);
        if (!java.util.Arrays.equals(stored, json.getBytes(StandardCharsets.UTF_8)))
            throw new IllegalArgumentException("Saved blueprint contains invalid UTF-8");
        DesignDocument document = codec.load(json);
        if (!(document instanceof Blueprint blueprint))
            throw new IllegalArgumentException("Saved design is not a blueprint");
        if (!blueprint.metadata().author().equals(player.getUniqueId()))
            throw new SecurityException("Saved blueprint belongs to another player");
        new dev.stargenesis.design.BlueprintAnalyzer(catalog, budget).requireValid(blueprint);
        return blueprint;
    }

    void open(Player player, boolean reset) {
        if (player.getOpenInventory().getTopInventory().getHolder() instanceof EditorHolder holder
                && holder.playerId.equals(player.getUniqueId())) {
            player.closeInventory();
        }
        BlueprintEditorSession editor = load(player, reset);
        if (editor == null) return;
        EditorHolder holder = new EditorHolder(player.getUniqueId(), editor);
        showEditor(player, holder);
    }

    void view(Player player, String x, String y, String z) {
        if (!player.hasPermission("stargenesis.blueprint")) return;
        try {
            BlueprintViewport target = new BlueprintViewport(Integer.parseInt(x), Integer.parseInt(y), Integer.parseInt(z));
            InventoryHolder current = player.getOpenInventory().getTopInventory().getHolder();
            EditorHolder holder = current instanceof EditorHolder editor ? editor
                    : current instanceof NavigationHolder navigation ? navigation.editor : null;
            if (holder != null && !holder.playerId.equals(player.getUniqueId()))
                throw new SecurityException("蓝图视图属于另一位玩家。");
            if (holder == null) {
                BlueprintEditorSession editor = load(player, false);
                if (editor == null) return;
                holder = new EditorHolder(player.getUniqueId(), editor);
            }
            holder.viewport = target;
            showEditor(player, holder);
            player.sendMessage(Component.text("蓝图视图已定位：" + x + ", " + y + ", " + z));
        } catch (IllegalArgumentException | IllegalStateException | SecurityException failure) {
            player.sendMessage(Component.text("无法定位蓝图视图：" + failure.getMessage()));
        }
    }

    private void showEditor(Player player, EditorHolder holder) {
        if (holder.inventory == null)
            holder.inventory = Bukkit.createInventory(holder, SIZE, Component.text("星舰蓝图编辑器"));
        holder.inventory.setContents(render(holder));
        if (player.getOpenInventory().getTopInventory() != holder.inventory) player.openInventory(holder.inventory);
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        Inventory inventory = event.getView().getTopInventory();
        if (inventory.getHolder() instanceof NavigationHolder navigation) {
            navigate(event, navigation);
            return;
        }
        if (!(inventory.getHolder() instanceof EditorHolder holder)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player) || !holder.playerId.equals(player.getUniqueId())) return;
        if (!player.hasPermission("stargenesis.blueprint")) {
            player.closeInventory();
            return;
        }
        int slot = event.getRawSlot();
        if (slot < 0 || slot >= SIZE) return;
        if (slot == MODE && event.isRightClick()) {
            openNavigation(player, holder);
            return;
        }
        try {
            if (handleViewAction(player, holder, slot)) {
                inventory.setContents(render(holder));
                return;
            }
            EditorHolder candidate = new EditorHolder(holder, BlueprintEditorSession.restoreCheckpoint(player.getUniqueId(),
                    holder.editor.encodeCheckpoint(codec), codec, catalog, budget));
            BlueprintPreview preview = null;
            if (slot == SAVE) {
                String saved = candidate.editor.save(codec);
                stateStore.set(player, Map.of(savedBlueprintKey, saved.getBytes(StandardCharsets.UTF_8),
                        checkpointKey, candidate.editor.encodeCheckpoint(codec)));
            } else if (slot == PREVIEW) {
                preview = candidate.editor.preview();
            } else if (slot < BOARD_CELLS) {
                editCell(candidate, slot);
            } else {
                activate(candidate, slot);
            }
            if (slot != SAVE) persist(player, candidate.editor);
            // Publish both the edit and its view only after the checkpoint is durable.
            holder.adopt(candidate);
            inventory.setContents(render(holder));
            if (preview != null) showPreview(player, preview);
            if (slot == SAVE)
                player.sendMessage(Component.text("蓝图已验证并保存到你的玩家数据。使用 /genesis assemble 开始装配。"));
        } catch (IllegalArgumentException | IllegalStateException failure) {
            player.sendMessage(Component.text(PlayerStateStore.failureMessage("蓝图操作未应用：", failure)));
            inventory.setContents(render(holder));
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        InventoryHolder holder = event.getView().getTopInventory().getHolder();
        if (holder instanceof EditorHolder || holder instanceof NavigationHolder) event.setCancelled(true);
    }

    private void openNavigation(Player player, EditorHolder editor) {
        NavigationHolder holder = new NavigationHolder(editor);
        holder.inventory = Bukkit.createInventory(holder, SIZE, Component.text("蓝图组件与视图"));
        renderNavigation(holder);
        player.openInventory(holder.inventory);
    }

    private void navigate(InventoryClickEvent event, NavigationHolder holder) {
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player)
                || !holder.editor.playerId.equals(player.getUniqueId())) return;
        if (!player.hasPermission("stargenesis.blueprint")) { player.closeInventory(); return; }
        int slot = event.getRawSlot();
        if (slot < 0 || slot >= SIZE) return;
        EditorHolder editor = holder.editor;
        if (slot < BOARD_CELLS) {
            int index = holder.page * BOARD_CELLS + slot;
            if (index >= holder.components.size()) return;
            Blueprint.Component component = holder.components.get(index);
            editor.viewport = new BlueprintViewport(component.x(), component.y(), component.z());
            showEditor(player, editor);
            return;
        }
        editor.viewport = switch (slot) {
            case 45 -> editor.viewport.pan(-4, 0, 0);
            case 46 -> editor.viewport.pan(4, 0, 0);
            case 47 -> editor.viewport.pan(0, -2, 0);
            case 48 -> editor.viewport.pan(0, 2, 0);
            case 49 -> editor.viewport.pan(0, 0, -1);
            case 50 -> editor.viewport.pan(0, 0, 1);
            case 51 -> {
                Blueprint.Component core = holder.components.stream().filter(c -> c.type().equals(ModuleCatalog.CORE_TYPE))
                        .findFirst().orElseThrow();
                yield new BlueprintViewport(core.x(), core.y(), core.z());
            }
            default -> editor.viewport;
        };
        if (slot == 52) { showEditor(player, editor); return; }
        if (slot == 53) holder.page = Math.floorMod(holder.page + (event.isRightClick() ? -1 : 1), holder.pages());
        renderNavigation(holder);
    }

    private void renderNavigation(NavigationHolder holder) {
        ItemStack[] contents = new ItemStack[SIZE];
        int start = holder.page * BOARD_CELLS;
        for (int index = start; index < Math.min(start + BOARD_CELLS, holder.components.size()); index++) {
            Blueprint.Component component = holder.components.get(index);
            contents[index - start] = item(material(catalog.require(component.type())), component.id() + " · " + component.type(),
                    List.of("坐标 " + component.x() + ", " + component.y() + ", " + component.z(),
                            "点击定位；返回编辑器后点击组件选择", "定位保留当前工具和已选组件"));
        }
        BlueprintViewport view = holder.editor.viewport;
        String position = "视图中心 " + view.x() + ", " + view.y() + ", " + view.z();
        String[] labels = {"x −4", "x +4", "y −2", "y +2", "z −1", "z +1"};
        for (int index = 0; index < labels.length; index++)
            contents[45 + index] = item(Material.SPECTRAL_ARROW, labels[index], List.of(position, "仅移动视图；各轴范围 -16..16"));
        contents[51] = item(Material.NETHER_STAR, "定位核心", List.of(position));
        contents[52] = item(Material.OAK_DOOR, "返回编辑器", List.of(position, "也可用 /genesis blueprint view <x> <y> <z> 精确定位"));
        contents[53] = item(Material.BOOK, "组件 " + (holder.page + 1) + "/" + holder.pages(),
                List.of("共 " + holder.components.size() + " 个组件", "左键下一页；右键上一页"));
        holder.inventory.setContents(contents);
    }

    private BlueprintEditorSession load(Player player, boolean reset) {
        byte[] stored = stateStore.get(player, checkpointKey);
        if (!reset && stored != null) {
            try {
                return BlueprintEditorSession.restoreCheckpoint(player.getUniqueId(), stored, codec, catalog, budget);
            } catch (IllegalArgumentException | SecurityException failure) {
                player.sendMessage(Component.text("蓝图存档无效。使用 /genesis blueprint reset 创建新蓝图。"));
                plugin.getLogger().warning("Rejected blueprint editor checkpoint for " + player.getUniqueId()
                        + ": " + failure.getMessage());
                return null;
            }
        }
        try (var input = getClass().getResourceAsStream("/examples/blueprint.json")) {
            if (input == null) throw new IllegalStateException("Bundled starter blueprint is missing");
            DesignDocument starter = codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            if (!(starter instanceof Blueprint blueprint)) throw new IllegalStateException("Starter design is not a blueprint");
            BlueprintEditorSession editor = BlueprintEditorSession.cloneFor(player.getUniqueId(), blueprint, catalog, budget);
            persist(player, editor);
            return editor;
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot load the starter blueprint", failure);
        }
    }

    private boolean handleViewAction(Player player, EditorHolder holder, int slot) {
        if (slot == LAYER_DOWN) {
            holder.viewport = holder.viewport.pan(0, 0, -1);
        } else if (slot == LAYER_UP) {
            holder.viewport = holder.viewport.pan(0, 0, 1);
        } else if (slot == MODULE) {
            holder.moduleIndex = (holder.moduleIndex + 1) % placeable.size();
        } else if (slot == MODE) {
            holder.mode = EditMode.values()[(holder.mode.ordinal() + 1) % EditMode.values().length];
            holder.selectedComponent = null;
        } else if ((slot == ROTATE || slot == REMOVE) && holder.selectedComponent == null) {
            player.sendMessage(Component.text("先选择一个组件。"));
        } else if (slot == UNDO && !holder.editor.canUndo()) {
            player.sendMessage(Component.text("没有可撤销的编辑。"));
            holder.selectedComponent = null;
        } else if (slot < BOARD_CELLS) {
            var cell = holder.viewport.cell(slot);
            if (cell.isEmpty()) return true;
            int x = cell.get().x(), y = cell.get().y();
            Blueprint.Component occupant = occupant(holder, x, y);
            if (occupant != null && (holder.mode == EditMode.PLACE || holder.mode == EditMode.MOVE
                    || holder.selectedComponent == null)) {
                holder.selectedComponent = occupant.id();
                holder.viewport = new BlueprintViewport(x, y, holder.viewport.z());
            } else if (occupant == null && holder.mode == EditMode.MOVE && holder.selectedComponent == null) {
                player.sendMessage(Component.text("先选择一个蓝图组件。"));
            } else if (occupant == null && (holder.mode == EditMode.CONNECT || holder.mode == EditMode.DISCONNECT)) {
                player.sendMessage(Component.text("选择一个蓝图组件。"));
            } else return false;
        } else return false;
        return true;
    }

    private Blueprint.Component occupant(EditorHolder holder, int x, int y) {
        return holder.editor.draft().components().stream()
                .filter(component -> component.x() == x && component.y() == y && component.z() == holder.viewport.z())
                .findFirst().orElse(null);
    }

    private void editCell(EditorHolder holder, int slot) {
        var cell = holder.viewport.cell(slot).orElseThrow();
        int x = cell.x(), y = cell.y();
        if (holder.mode == EditMode.MOVE) {
            holder.editor.move(holder.selectedComponent, x, y, holder.viewport.z());
            holder.viewport = new BlueprintViewport(x, y, holder.viewport.z());
            holder.selectedComponent = null;
        } else if (holder.mode == EditMode.CONNECT || holder.mode == EditMode.DISCONNECT) {
            Blueprint.Component target = occupant(holder, x, y);
            if (holder.mode == EditMode.CONNECT) holder.editor.connect(holder.selectedComponent, target.id());
            else holder.editor.disconnect(holder.selectedComponent, target.id());
            holder.selectedComponent = null;
        } else {
            Blueprint.Component placed = holder.editor.place(placeable.get(holder.moduleIndex).type(), x, y, holder.viewport.z());
            holder.selectedComponent = placed.id();
            holder.viewport = new BlueprintViewport(x, y, holder.viewport.z());
        }
    }

    private void activate(EditorHolder holder, int slot) {
        if (slot == ROTATE) {
            holder.editor.rotate(holder.selectedComponent);
        } else if (slot == REMOVE) {
            holder.editor.remove(holder.selectedComponent);
            holder.selectedComponent = null;
        } else if (slot == UNDO) {
            holder.editor.undo();
            holder.selectedComponent = null;
        }
    }

    private void showPreview(Player player, BlueprintPreview preview) {
        BlueprintAnalysis after = preview.after();
        player.sendMessage(Component.text("蓝图预览 " + (preview.canSave() ? "可保存" : "存在问题")
                + " | 模块 " + after.componentCount() + " | 质量 " + after.totalMass() + "/" + budget.maximumMass()
                + " | 能量 " + after.totalEnergy() + "/" + budget.maximumEnergy()
                + " | 耐久 " + after.maximumDurability()));
        player.sendMessage(Component.text("能力 " + after.capabilityCounts() + " | 形态 " + after.shapeHash().substring(0, 16)));
        player.sendMessage(Component.text("形态变化 +" + preview.difference().addedComponents().size()
                + " -" + preview.difference().removedComponents().size()
                + " ~" + preview.difference().changedComponents().size()
                + " | 连接 +" + preview.difference().addedConnections().size()
                + " -" + preview.difference().removedConnections().size()));
        preview.issues().forEach(issue -> player.sendMessage(Component.text("蓝图校验：" + issue)));
    }

    private void persist(Player player, BlueprintEditorSession editor) {
        stateStore.set(player, checkpointKey, editor.encodeCheckpoint(codec));
    }

    private ItemStack[] render(EditorHolder holder) {
        ItemStack[] contents = new ItemStack[SIZE];
        Blueprint blueprint = holder.editor.draft();
        for (int slot = 0; slot < BOARD_CELLS; slot++) {
            var cell = holder.viewport.cell(slot);
            if (cell.isEmpty()) {
                contents[slot] = item(Material.BARRIER, "范围之外", List.of("蓝图各轴范围 -16..16"));
                continue;
            }
            var point = cell.get();
            Blueprint.Component component = blueprint.components().stream()
                    .filter(value -> value.x() == point.x() && value.y() == point.y() && value.z() == point.z())
                    .findFirst().orElse(null);
            contents[slot] = renderCell(component, point.x(), point.y(), holder);
        }
        ModuleDefinition module = placeable.get(holder.moduleIndex);
        contents[LAYER_DOWN] = item(Material.SPECTRAL_ARROW, "下层 z=" + Math.max(-16, holder.viewport.z() - 1), List.of("切换到下一个高度层"));
        contents[LAYER_UP] = item(Material.SPECTRAL_ARROW, "上层 z=" + Math.min(16, holder.viewport.z() + 1), List.of("切换到下一个高度层"));
        contents[MODULE] = item(material(module), "模块：" + module.type(), List.of("点击切换模块", "质量 " + module.mass()
                + " | 能量 " + module.energy() + " | 耐久 " + module.maximumDurability(), "能力 " + module.capabilities()));
        contents[MODE] = item(switch (holder.mode) {
                    case PLACE -> Material.CRAFTING_TABLE;
                    case MOVE -> Material.PISTON;
                    case CONNECT -> Material.TRIPWIRE_HOOK;
                    case DISCONNECT -> Material.SHEARS;
                }, "模式：" + holder.mode.label, switch (holder.mode) {
                    case PLACE -> List.of("点击空格放置，点击组件选择", "左键切换模式；右键打开组件与视图");
                    case MOVE -> List.of("选中组件，再点击空格移动", "左键切换模式；右键打开组件与视图");
                    case CONNECT -> List.of("依次点击两个组件建立连接", "左键切换模式；右键打开组件与视图");
                    case DISCONNECT -> List.of("依次点击两个组件移除连接", "左键切换模式；右键打开组件与视图");
                });
        contents[ROTATE] = item(Material.ARMOR_STAND, "旋转所选组件", List.of("顺时针旋转 90 度"));
        contents[REMOVE] = item(Material.IRON_PICKAXE, "删除所选组件", List.of("核心组件不能删除"));
        contents[UNDO] = item(Material.SPECTRAL_ARROW, "撤销", List.of(holder.editor.canUndo() ? "撤销最近一次编辑" : "没有可撤销编辑"));
        contents[PREVIEW] = item(Material.SPYGLASS, "预览蓝图", List.of("检查预算、连接、能力和形态差异"));
        contents[SAVE] = item(Material.WRITABLE_BOOK, "验证并保存", List.of("需要先预览当前形态"));
        return contents;
    }

    private ItemStack renderCell(Blueprint.Component component, int x, int y, EditorHolder holder) {
        if (component == null) return item(Material.LIGHT_GRAY_STAINED_GLASS_PANE, "空格", List.of("坐标 " + x + ", " + y + ", " + holder.viewport.z()));
        ModuleDefinition definition = catalog.require(component.type());
        List<String> lore = new ArrayList<>();
        lore.add("坐标 " + x + ", " + y + ", " + holder.viewport.z());
        lore.add("能力 " + definition.capabilities());
        lore.add("点击选择组件 " + component.id());
        String title = definition.type() + (component.id().equals(holder.selectedComponent) ? " [已选择]" : "");
        return item(material(definition), title, lore);
    }

    private static Material material(ModuleDefinition definition) {
        if (definition.isCore()) return Material.NETHER_STAR;
        return switch (definition.type()) {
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
        meta.lore(lore.stream().map(Component::text).toList());
        stack.setItemMeta(meta);
        return stack;
    }

    private static final class EditorHolder implements InventoryHolder {
        private final UUID playerId;
        private BlueprintEditorSession editor;
        private Inventory inventory;
        private BlueprintViewport viewport;
        private int moduleIndex;
        private EditMode mode = EditMode.PLACE;
        private String selectedComponent;

        private EditorHolder(UUID playerId, BlueprintEditorSession editor) {
            this.playerId = playerId;
            this.editor = editor;
            Blueprint.Component core = editor.draft().components().stream().filter(component -> component.type().equals(ModuleCatalog.CORE_TYPE))
                    .findFirst().orElseThrow();
            viewport = new BlueprintViewport(core.x(), core.y(), core.z());
            selectedComponent = core.id();
        }

        private EditorHolder(EditorHolder source, BlueprintEditorSession editor) {
            playerId = source.playerId;
            adopt(source);
            this.editor = editor;
        }

        private void adopt(EditorHolder source) {
            editor = source.editor;
            viewport = source.viewport;
            moduleIndex = source.moduleIndex;
            mode = source.mode;
            selectedComponent = source.selectedComponent;
        }

        @Override public Inventory getInventory() { return inventory; }
    }

    private static final class NavigationHolder implements InventoryHolder {
        private final EditorHolder editor;
        private final List<Blueprint.Component> components;
        private int page;
        private Inventory inventory;
        NavigationHolder(EditorHolder editor) {
            this.editor = editor;
            components = editor.editor.draft().components().stream()
                    .sorted(java.util.Comparator.comparing(Blueprint.Component::id)).toList();
        }
        int pages() { return Math.max(1, (components.size() + BOARD_CELLS - 1) / BOARD_CELLS); }
        @Override public Inventory getInventory() { return inventory; }
    }

    private enum EditMode {
        PLACE("放置组件"), MOVE("移动组件"), CONNECT("连接组件"), DISCONNECT("断开连接");

        private final String label;

        EditMode(String label) { this.label = label; }
    }
}
