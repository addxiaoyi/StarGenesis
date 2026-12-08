package net.kaleidoscope.cookery.recipe;

import net.momirealms.craftengine.core.util.Key;
import java.util.List;

public record ChoppingBoardRecipe(Key id, Key input, int stage, List<String> values, ChoppingMode mode,
                                  List<ChoppingResult> results, List<ChoppingResult> extras) { }
