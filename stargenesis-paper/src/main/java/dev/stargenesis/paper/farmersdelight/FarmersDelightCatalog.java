package dev.stargenesis.paper.farmersdelight;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

interface FarmersDelightCatalog {
    int MAX_RECIPES = 2048;
    int MAX_MEMBERS = 128;

    enum Family {
        COOKING_POT, CUTTING_BOARD;

        String token() { return name().toLowerCase(Locale.ROOT); }
        static Family parse(String value) { return valueOf(value.toUpperCase(Locale.ROOT)); }
    }

    record Summary(int cookingPot, int cuttingBoard) { }
    record Item(String id, String material, int amount) { }
    record Definition(String id, Family family, List<String> ingredients, List<String> tools,
                      Item container, List<Item> results, int cookTimeTicks, double experience, String category) {
        public Definition {
            ingredients = List.copyOf(ingredients);
            tools = List.copyOf(tools);
            results = List.copyOf(results);
        }
    }

    Summary summary();
    List<String> ids(Family family);
    Optional<Definition> inspect(Family family, String id);
    void requireCurrent();

    static String requireId(String value) {
        if (value == null || value.isEmpty() || value.length() > 256 || !value.matches("[A-Za-z0-9_.:/-]+"))
            throw new IllegalArgumentException("Invalid FarmersDelight recipe id");
        return value;
    }
}
