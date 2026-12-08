package net.kaleidoscope.cookery.api;

import net.kaleidoscope.cookery.recipe.ApplianceFoodRegistry;
import net.kaleidoscope.cookery.recipe.FoodGroups;
import net.kaleidoscope.cookery.recipe.FoodRecipeRegistry;
import org.bukkit.plugin.Plugin;

public final class KaleidoscopeCookeryAPI {
    public static Plugin plugin;
    public static FoodRecipeRegistry registry = new FoodRecipeRegistry();
    public static ApplianceFoodRegistry foods = new ApplianceFoodRegistry();
    public static FoodGroups groups = new FoodGroups();
    public static HeatSourceRegistry heat = new HeatSourceRegistry();
    public static Plugin plugin() { return plugin; }
    public static FoodRecipeRegistry foodRecipes() { return registry; }
    public static ApplianceFoodRegistry applianceFoods() { return foods; }
    public static FoodGroups foodGroups() { return groups; }
    public static HeatSourceRegistry heatSources() { return heat; }
}
