package net.kaleidoscope.cookery.recipe;

import net.momirealms.craftengine.core.util.Key;

public record TeapotRecipe(Key id, Key fluid, Key input, int ingredientCount, Key result, int resultCount, int time) { }
