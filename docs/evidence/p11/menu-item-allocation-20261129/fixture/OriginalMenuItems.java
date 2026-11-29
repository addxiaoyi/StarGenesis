package dev.stargenesis.fixture;

import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import java.util.ArrayList;
import java.util.List;

/** Exact original menu factory bodies from c2ea1b1, retained as the comparison reference. */
final class OriginalMenuItems {
    private OriginalMenuItems() { }

    static ItemStack ArenaRulesetMenu(Material material, String title, List<String> lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Component.text(title));
        meta.lore(lore.stream().map(Component::text).toList());
        stack.setItemMeta(meta);
        return stack;
    }

    static ItemStack BlueprintAssemblyMenu(Material material, String title, List<String> lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Component.text(title));
        meta.lore(lore.stream().filter(line -> !line.isEmpty()).map(Component::text).toList());
        stack.setItemMeta(meta);
        return stack;
    }

    static ItemStack BlueprintEditorMenu(Material material, String title, List<String> lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Component.text(title));
        meta.lore(lore.stream().map(Component::text).toList());
        stack.setItemMeta(meta);
        return stack;
    }

    static ItemStack DesignCloneMenu(Material material, String title, List<String> lore) {
        ItemStack item = new ItemStack(material);
        var meta = item.getItemMeta(); meta.displayName(Component.text(title)); meta.lore(lore.stream().map(Component::text).toList());
        item.setItemMeta(meta); return item;
    }

    static ItemStack DesignExportMenu(Material material, String title, List<String> lore) {
        ItemStack item = new ItemStack(material);
        var meta = item.getItemMeta(); meta.displayName(Component.text(title)); meta.lore(lore.stream().map(Component::text).toList());
        item.setItemMeta(meta); return item;
    }

    static ItemStack EcologyRecipeMenu(Material material, String title, List<String> lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Component.text(title));
        List<Component> lines = new ArrayList<>(lore.size());
        lore.forEach(line -> lines.add(Component.text(line)));
        meta.lore(lines);
        stack.setItemMeta(meta);
        return stack;
    }

    static ItemStack EcosystemMenu(Material material, String title, List<String> lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Component.text(title));
        List<Component> lines = new ArrayList<>(lore.size());
        lore.forEach(line -> lines.add(Component.text(line)));
        meta.lore(lines);
        stack.setItemMeta(meta);
        return stack;
    }

    static ItemStack FactoryOrganizationMenu(Material material, String title, List<String> lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Component.text(title));
        meta.lore(lore.stream().map(Component::text).toList());
        stack.setItemMeta(meta);
        return stack;
    }

    static ItemStack LaboratoryMenu(Material material, String title, List<String> lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Component.text(title));
        List<Component> lines = new ArrayList<>(lore.size());
        lore.forEach(line -> lines.add(Component.text(line)));
        meta.lore(lines);
        stack.setItemMeta(meta);
        return stack;
    }

    static ItemStack ProgramDebugMenu(Material material, String name, List<String> lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text(name));
        meta.lore(lore.stream().map(Component::text).toList());
        item.setItemMeta(meta);
        return item;
    }

    static ItemStack ProgramEditorMenu(Material material, String title, List<String> lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Component.text(title));
        meta.lore(lore.stream().filter(line -> !line.isEmpty()).map(Component::text).toList());
        stack.setItemMeta(meta);
        return stack;
    }

    static ItemStack ProtocolInboxMenu(Material material, String title, List<String> lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Component.text(title));
        meta.lore(lore.stream().filter(line -> !line.isEmpty()).map(Component::text).toList());
        stack.setItemMeta(meta);
        return stack;
    }

    static ItemStack ProtocolMenu(Material material, String title, List<String> lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Component.text(title));
        meta.lore(lore.stream().map(Component::text).toList());
        stack.setItemMeta(meta);
        return stack;
    }

    static ItemStack SharedEcologyMenu(Material material, String title, List<String> lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Component.text(title));
        meta.lore(lore.stream().filter(line -> !line.isEmpty()).map(Component::text).toList());
        stack.setItemMeta(meta);
        return stack;
    }

}
