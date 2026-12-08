package com.huidu.farmersdelight.api.item;

import org.bukkit.inventory.ItemStack;

public final class FarmersDelightItems {
    public static String idOf(ItemStack stack) { return "minecraft:" + stack.getType().name().toLowerCase(java.util.Locale.ROOT); }
}
