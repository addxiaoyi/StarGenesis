package dev.stargenesis.paper;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ItemLore;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.List;

/** Fresh menu display items; no player, inventory or mutable item is cached. */
final class MenuItems {
    private MenuItems() { }

    static ItemStack create(Material material, String title, List<String> lore) {
        return create(material, title, lore, false);
    }

    static ItemStack withoutEmptyLines(Material material, String title, List<String> lore) {
        return create(material, title, lore, true);
    }

    private static ItemStack create(Material material, String title, List<String> lore, boolean omitEmptyLines) {
        ItemStack item = new ItemStack(material);
        // Only these two components are changed, avoiding a full ItemMeta snapshot and conversion.
        item.setData(DataComponentTypes.CUSTOM_NAME, Component.text(title));
        List<Component> lines = new ArrayList<>(lore.size());
        for (String line : lore) {
            if (!omitEmptyLines || !line.isEmpty()) lines.add(Component.text(line));
        }
        // ItemMeta.lore(empty) leaves a new item's lore component absent.
        if (!lines.isEmpty()) item.setData(DataComponentTypes.LORE, ItemLore.lore(lines));
        return item;
    }
}
