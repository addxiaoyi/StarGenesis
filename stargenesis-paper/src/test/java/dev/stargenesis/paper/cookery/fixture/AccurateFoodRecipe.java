package net.kaleidoscope.cookery.recipe;

import net.momirealms.craftengine.core.util.Key;
import java.util.List;

public record AccurateFoodRecipe(Key id, Key input, List<WeightedResult> results, ApplianceType cook,
                                 int rotations, int resultCount, List<String> lore, int cookingTime) { }
