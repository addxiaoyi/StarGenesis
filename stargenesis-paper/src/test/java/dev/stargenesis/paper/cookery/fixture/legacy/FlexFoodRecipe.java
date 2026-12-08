package net.kaleidoscope.cookery.legacy;

import net.kaleidoscope.cookery.recipe.ApplianceType;
import net.momirealms.craftengine.core.util.Key;
import java.util.List;
import java.util.Map;

public record FlexFoodRecipe(Key id, Key result, ApplianceType cook, Map<Key, Integer> perfect,
                             List<Key> liquids, Key carrier, boolean useEquivalentFoods, boolean useSeasonings,
                             double norm, int totalWeight, int cookingTime, int stirFryCount) { }
