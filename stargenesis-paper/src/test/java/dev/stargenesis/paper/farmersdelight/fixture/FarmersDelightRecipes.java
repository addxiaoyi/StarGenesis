package com.huidu.farmersdelight.api.recipe;

import java.util.List;

public final class FarmersDelightRecipes {
    public static List<?> cookingIds = List.of("fd:stew", "fd:rice");
    public static List<?> cuttingIds = List.of("fd:chopped_onion");
    public static Runnable duringCookingIds = () -> { };
    public static Runnable duringCuttingIds = () -> { };
    public static int cookingReads;
    public static int cuttingReads;
    public static RecipeInfo cookingRecipe;
    public static RecipeInfo cuttingRecipe;

    public static List<?> cookingPotRecipeIds() {
        cookingReads++;
        duringCookingIds.run();
        return cookingIds;
    }

    public static List<?> cuttingBoardRecipeIds() {
        cuttingReads++;
        duringCuttingIds.run();
        return cuttingIds;
    }

    public static RecipeInfo cookingPotRecipe(String id) { return cookingRecipe; }
    public static RecipeInfo cuttingBoardRecipe(String id) { return cuttingRecipe; }
}
