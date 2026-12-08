package net.kaleidoscope.cookery.recipe;

import net.momirealms.craftengine.core.util.Key;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

public final class FoodRecipeRegistry {
    public boolean loading, writer;
    public boolean repeatSnapshot, caughtRepeatedSnapshot;
    public long generation;
    public int total = 4, snapshotReads, listReads;
    public Runnable duringSnapshot = () -> { }, duringRead = () -> { };
    public Supplier<?> retained;
    public List<AccurateFoodRecipe> accurate = List.of(new AccurateFoodRecipe(Key.of("test:rice"), Key.of("test:grain"),
            List.of(new WeightedResult(Key.of("test:meal"), 3)), ApplianceType.POT, 0, 2, List.of("lore"), 80));
    public List<FlexFoodRecipe> flex = List.of(new FlexFoodRecipe(Key.of("test:stew"), Key.of("test:stew_bowl"), ApplianceType.POT,
            Map.of(Key.of("test:vegetable"), 2), List.of(Key.of("minecraft:water")), null, true, false, 2.0, 2, 60, 3));
    public List<ChoppingBoardRecipe> chopping = List.of(new ChoppingBoardRecipe(Key.of("test:sliced"), Key.of("test:vegetable"), 2,
            List.of("test:board"), ChoppingMode.SINGLE_EXTRA, List.of(new ChoppingResult(Key.of("test:slices"), 3, 100)), List.of()));
    public List<TeapotRecipe> tea = List.of(new TeapotRecipe(Key.of("test:tea"), Key.of("minecraft:water"), Key.of("test:leaves"), 2, Key.of("test:tea_cup"), 1, 100));
    private final ThreadLocal<State> pending = new ThreadLocal<>(), reading = new ThreadLocal<>();

    private static final class State {
        private int total;
        private List<AccurateFoodRecipe> accurate;
        private final List<FlexFoodRecipe> flex;
        private final List<ChoppingBoardRecipe> chopping;
        private final List<TeapotRecipe> tea;

        private State(int total, List<AccurateFoodRecipe> accurate, List<FlexFoodRecipe> flex,
                      List<ChoppingBoardRecipe> chopping, List<TeapotRecipe> tea) {
            this.total = total;
            this.accurate = accurate;
            this.flex = flex;
            this.chopping = chopping;
            this.tea = tea;
        }
    }

    private State state() {
        State update = pending.get();
        if (update != null) return update;
        State snapshot = reading.get();
        return snapshot != null ? snapshot : new State(total, accurate, flex, chopping, tea);
    }

    public void atomicUpdate(Runnable action) {
        if (pending.get() != null) {
            action.run();
            return;
        }
        pending.set(new State(total, accurate, flex, chopping, tea));
        try {
            action.run();
            State update = pending.get();
            total = update.total;
            accurate = update.accurate;
            flex = update.flex;
            chopping = update.chopping;
            tea = update.tea;
            generation++;
        } finally { pending.remove(); }
    }

    public void registerAccurate(AccurateFoodRecipe recipe) {
        if (pending.get() == null) {
            atomicUpdate(() -> registerAccurate(recipe));
            return;
        }
        State update = pending.get();
        var recipes = new ArrayList<>(update.accurate);
        recipes.add(recipe);
        update.accurate = recipes;
        update.total++;
    }

    public <T> T readSnapshot(Supplier<T> supplier) {
        snapshotReads++; retained = supplier;
        if (pending.get() != null || reading.get() != null) return supplier.get();
        reading.set(state());
        try {
            duringSnapshot.run();
            T result = supplier.get();
            if (repeatSnapshot) {
                try { supplier.get(); }
                catch (IllegalStateException invalid) { caughtRepeatedSnapshot = true; }
            }
            return result;
        }
        finally { reading.remove(); }
    }
    public boolean isConfigurationLoading() { return loading; }
    public boolean isConfigurationWriter() { return writer; }
    public long generation() { return generation; }
    public int totalRecipeCount() { duringRead.run(); return state().total; }
    public int recipeCount(ApplianceType type) {
        duringRead.run();
        State snapshot = state();
        return (int) snapshot.accurate.stream().filter(recipe -> recipe.cook() == type).count()
                + (int) snapshot.flex.stream().filter(recipe -> recipe.cook() == type).count()
                + (type == ApplianceType.CHOPPING_BOARD ? snapshot.chopping.size() : 0)
                + (type == ApplianceType.TEAPOT ? snapshot.tea.size() : 0);
    }
    public List<AccurateFoodRecipe> accurateRecipes(ApplianceType type) {
        listReads++; duringRead.run(); return new ArrayList<>(state().accurate.stream().filter(recipe -> recipe.cook() == type).toList());
    }
    public List<FlexFoodRecipe> flexRecipes(ApplianceType type) {
        listReads++; duringRead.run(); return new ArrayList<>(state().flex.stream().filter(recipe -> recipe.cook() == type).toList());
    }
    public List<ChoppingBoardRecipe> choppingRecipes() { listReads++; duringRead.run(); return state().chopping; }
    public List<TeapotRecipe> teapotRecipes() { listReads++; duringRead.run(); return state().tea; }
}
