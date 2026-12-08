package net.kaleidoscope.cookery.recipe;

import net.momirealms.craftengine.core.util.Key;
import java.util.List;

public final class FoodGroups {
    public List<Key> equivalents = List.of(Key.of("test:grain"), Key.of("test:vegetable"));
    public List<Key> seasonings = List.of(Key.of("test:salt"));
    public Runnable duringRead = () -> { };
    public List<Key> equivalentTags() { duringRead.run(); return equivalents; }
    public List<Key> seasoningTags() { duringRead.run(); return seasonings; }
    public int equivalentTagCount() { return equivalents.size(); }
    public int seasoningTagCount() { return seasonings.size(); }
}
