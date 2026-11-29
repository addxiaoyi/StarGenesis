package dev.stargenesis.fixture;

import com.google.gson.Gson;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ItemLore;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;

/** Disposable-server probe of actual private menu factories; never a production plugin. */
public final class MenuItemFixture extends JavaPlugin {
    private static final Set<String> FILTERED = Set.of("BlueprintAssemblyMenu", "ProgramEditorMenu", "ProtocolInboxMenu", "SharedEcologyMenu");
    private static final List<String> MENUS = List.of("ArenaRulesetMenu", "BlueprintAssemblyMenu", "BlueprintEditorMenu",
            "DesignCloneMenu", "DesignExportMenu", "EcologyRecipeMenu", "EcosystemMenu", "FactoryOrganizationMenu",
            "LaboratoryMenu", "ProgramDebugMenu", "ProgramEditorMenu", "ProtocolInboxMenu", "ProtocolMenu", "SharedEcologyMenu");
    private final Gson gson = new Gson();
    private final Map<String, MethodHandle> factories = new LinkedHashMap<>();
    private final com.sun.management.ThreadMXBean allocations = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    private volatile ItemStack sink;
    private boolean running;
    private boolean prototype;
    private Path output;

    @Override public void onEnable() {
        try {
            ClassLoader loader = getServer().getPluginManager().getPlugin("StarGenesis").getClass().getClassLoader();
            for (String menu : MENUS) {
                var method = Class.forName("dev.stargenesis.paper." + menu, true, loader)
                        .getDeclaredMethod("item", Material.class, String.class, List.class);
                method.setAccessible(true);
                factories.put(menu, MethodHandles.lookup().unreflect(method));
            }
            if (!allocations.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Thread allocations unavailable");
            allocations.setThreadAllocatedMemoryEnabled(true);
        } catch (ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof ConsoleCommandSender) || running || args.length != 1
                || !Set.of("prototype", "current").contains(args[0])) return false;
        running = true; prototype = args[0].equals("prototype"); output = getDataFolder().toPath();
        getServer().getGlobalRegionScheduler().execute(this, () -> {
            try {
                Files.createDirectories(output);
                compare();
                new Measurement(0).schedule();
            } catch (Throwable failure) { fail(failure); }
        });
        return true;
    }

    private ItemStack actual(String menu, Material material, String title, List<String> lore) throws Throwable {
        return (ItemStack) factories.get(menu).invokeExact(material, title, lore);
    }
    private static ItemStack legacy(Material material, String title, List<String> lore, boolean filter) {
        ItemStack item = new ItemStack(material);
        var meta = item.getItemMeta();
        meta.displayName(Component.text(title));
        meta.lore(lore.stream().filter(line -> !filter || !line.isEmpty()).map(Component::text).toList());
        item.setItemMeta(meta); return item;
    }
    private static ItemStack proposed(Material material, String title, List<String> lore, boolean filter) {
        ItemStack item = new ItemStack(material);
        item.setData(DataComponentTypes.CUSTOM_NAME, Component.text(title));
        List<Component> lines = new ArrayList<>(lore.size());
        for (String line : lore) if (!filter || !line.isEmpty()) lines.add(Component.text(line));
        if (!lines.isEmpty()) item.setData(DataComponentTypes.LORE, ItemLore.lore(lines));
        return item;
    }
    private ItemStack subject(boolean candidate, String menu, Material material, String title, List<String> lore) throws Throwable {
        if (prototype) return candidate ? proposed(material, title, lore, FILTERED.contains(menu)) : actual(menu, material, title, lore);
        return candidate ? actual(menu, material, title, lore) : legacy(material, title, lore, FILTERED.contains(menu));
    }
    private void compare() throws Throwable {
        List<Material> materials;
        try (var resource = getResource("materials.txt")) {
            materials = new String(Objects.requireNonNull(resource).readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                    .lines().map(Material::valueOf).toList();
        }
        List<List<String>> inputs = List.of(List.of(), List.of(""), List.of("", "first", "", "last", ""),
                List.of("坐标 -16, 16, 0", "能力 [SENSE, MOVE]", "点击选择组件 core"),
                List.of("§a颜色 &b <red> literal", "中文 😀 🧪 é", "line\nnext\tend", " "),
                java.util.stream.IntStream.range(0, 256).mapToObj(i -> "行 " + i).toList());
        int comparisons = 0, isolation = 0;
        try (var writer = Files.newBufferedWriter(output.resolve("comparisons.jsonl"))) {
            for (String menu : MENUS) for (Material material : materials) for (int index = 0; index < inputs.size(); index++) {
                String title = index == 0 ? "" : index == 4 ? "§b 🧪 <gold> \"编辑\"" : "菜单 " + index;
                List<String> lore = inputs.get(index);
                ItemStack expected = subject(false, menu, material, title, lore);
                ItemStack candidate = subject(true, menu, material, title, lore);
                byte[] before = expected.serializeAsBytes(), after = candidate.serializeAsBytes();
                boolean same = expected.equals(candidate) && expected.isSimilar(candidate)
                        && expected.getItemMeta().equals(candidate.getItemMeta()) && Arrays.equals(before, after);
                writer.write(gson.toJson(Map.of("menu", menu, "material", material.name(), "case", index, "equal", same,
                        "expected", Base64.getEncoder().encodeToString(before), "actual", Base64.getEncoder().encodeToString(after))));
                writer.newLine(); comparisons++;
                if (!same) throw new AssertionError("Item mismatch: " + menu + " / " + material + " / " + index);
            }
        }
        for (String menu : MENUS) {
            List<String> input = new ArrayList<>(List.of("original"));
            ItemStack first = subject(true, menu, Material.PAPER, "original", input);
            byte[] before = first.serializeAsBytes(); input.set(0, "mutated input");
            if (!Arrays.equals(before, first.serializeAsBytes())) throw new AssertionError("Input list retained: " + menu);
            ItemStack second = subject(true, menu, Material.PAPER, "original", List.of("original"));
            first.setAmount(2); first.setData(DataComponentTypes.CUSTOM_NAME, Component.text("mutated item"));
            first.setData(DataComponentTypes.LORE, ItemLore.lore(List.of(Component.text("changed"))));
            if (!Arrays.equals(before, second.serializeAsBytes())) throw new AssertionError("Items share mutable state: " + menu);
            ItemStack clone = second.clone(); clone.setAmount(5);
            if (!Arrays.equals(before, second.serializeAsBytes())) throw new AssertionError("Clone mutated source: " + menu);
            isolation += 3;
        }
        Files.writeString(output.resolve("comparison-summary.json"), gson.toJson(Map.of("passed", true, "comparisons", comparisons,
                "isolation_checks", isolation, "menus", MENUS, "materials", materials, "prototype", prototype)) + "\n");
        getLogger().info("SGMENU COMPARED " + comparisons + " isolation=" + isolation);
    }

    private record Scenario(String name, String menu, Material material, String title, List<String> lore) { }
    private static final List<Scenario> SCENARIOS = List.of(
            new Scenario("empty-cell", "BlueprintEditorMenu", Material.LIGHT_GRAY_STAINED_GLASS_PANE, "空格", List.of("坐标 1, 2, 0")),
            new Scenario("program-node", "ProgramEditorMenu", Material.REDSTONE, "节点：常量", List.of("节点 const_1", "", "输出 1", "点击选择")),
            new Scenario("blank-filler", "EcosystemMenu", Material.GRAY_STAINED_GLASS_PANE, "", List.of()),
            new Scenario("book-button", "ArenaRulesetMenu", Material.WRITABLE_BOOK, "保存草稿", List.of("需要先验证当前规则")));

    private final class Measurement implements Runnable {
        final int index;
        long warmedUntil;
        int samples;
        Measurement(int index) { this.index = index; }
        void schedule() { getServer().getGlobalRegionScheduler().runDelayed(MenuItemFixture.this, ignored -> run(), 1); }
        @Override public void run() {
            try {
                if (warmedUntil == 0) warmedUntil = System.nanoTime() + 4_000_000_000L;
                if (System.nanoTime() < warmedUntil) {
                    batch(false, 256); batch(true, 256); schedule(); return;
                }
                boolean candidateFirst = samples % 2 != 0;
                sample(candidateFirst); sample(!candidateFirst);
                if (++samples < 15) schedule();
                else if (index + 1 < SCENARIOS.size()) new Measurement(index + 1).schedule();
                else getLogger().info("SGMENU DONE");
            } catch (Throwable failure) { fail(failure); }
        }
        void batch(boolean candidate, int count) throws Throwable {
            Scenario scenario = SCENARIOS.get(index);
            for (int i = 0; i < count; i++) sink = subject(candidate, scenario.menu, scenario.material, scenario.title, scenario.lore);
        }
        void sample(boolean candidate) throws Throwable {
            long thread = Thread.currentThread().threadId();
            long bytes = allocations.getThreadAllocatedBytes(thread), start = System.nanoTime();
            batch(candidate, 1024);
            long elapsed = System.nanoTime() - start, allocated = allocations.getThreadAllocatedBytes(thread) - bytes;
            Map<String, Object> row = Map.of("scenario", SCENARIOS.get(index).name, "sample", samples, "candidate", candidate,
                    "count", 1024, "nanoseconds", elapsed, "allocated_bytes", allocated, "thread", Thread.currentThread().getName());
            Files.writeString(output.resolve("measurements.jsonl"), gson.toJson(row) + "\n",
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        }
    }
    private void fail(Throwable failure) {
        getLogger().log(java.util.logging.Level.SEVERE, "SGMENU FAILED", failure);
    }
}
