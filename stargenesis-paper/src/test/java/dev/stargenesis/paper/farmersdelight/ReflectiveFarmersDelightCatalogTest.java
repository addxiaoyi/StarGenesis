package dev.stargenesis.paper.farmersdelight;

import io.papermc.paper.plugin.configuration.PluginMeta;
import io.papermc.paper.plugin.lifecycle.event.LifecycleEventManager;
import io.papermc.paper.plugin.provider.classloader.ConfiguredPluginClassLoader;
import io.papermc.paper.plugin.provider.classloader.PluginClassLoaderGroup;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Server;
import org.bukkit.UnsafeValues;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BiFunction;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

@ResourceLock("Bukkit.server")
class ReflectiveFarmersDelightCatalogTest {
    private static final String PROVIDER = "com.huidu.farmersdelight.FarmersDelightPlugin";
    private static final String API = "com.huidu.farmersdelight.api.FarmersDelightApi";
    private static final String RECIPES = "com.huidu.farmersdelight.api.recipe.FarmersDelightRecipes";
    private static final String INFO = "com.huidu.farmersdelight.api.recipe.RecipeInfo";
    private static final String ENGINE = "net.momirealms.craftengine.bukkit.plugin.BukkitCraftEngine";
    private static final String ENGINE_PLUGIN = "net.momirealms.craftengine.bukkit.plugin.CraftEnginePlugin";
    @TempDir Path directory;

    @Test void realReflectionReadsBothFamiliesAndReturnsSortedDetachedIds() throws Exception {
        try (var fixture = new Fixture(directory)) {
            assertNotSame(fixture.provider.getClass().getClassLoader(), fixture.engine.getClass().getClassLoader());
            assertEquals(new FarmersDelightCatalog.Summary(2, 1), fixture.catalog.summary());
            List<String> ids = fixture.catalog.ids(FarmersDelightCatalog.Family.COOKING_POT);
            assertEquals(List.of("fd:rice", "fd:stew"), ids);
            fixture.recipeField("cookingIds", List.of("fd:changed"));
            assertEquals(List.of("fd:rice", "fd:stew"), ids);
            assertThrows(UnsupportedOperationException.class, () -> ids.add("fd:other"));
        }
    }

    @Test void realReflectionCopiesRecipeMetadataWithoutRetainingProviderLists() throws Exception {
        try (var fixture = new Fixture(directory)) {
            List<String> ingredients = new ArrayList<>(List.of("tag:minecraft:vegetables"));
            List<String> tools = new ArrayList<>(List.of("tag:fd:knives"));
            fixture.recipe("fd:rice", "cooking_pot", ingredients, tools, 100, 0.5, "meals");
            var definition = fixture.catalog.inspect(FarmersDelightCatalog.Family.COOKING_POT, "fd:rice").orElseThrow();
            assertEquals("fd:rice", definition.id());
            assertEquals(FarmersDelightCatalog.Family.COOKING_POT, definition.family());
            assertEquals(100, definition.cookTimeTicks());
            assertEquals(0.5, definition.experience());
            assertEquals("meals", definition.category());
            assertNull(definition.container());
            assertTrue(definition.results().isEmpty());
            ingredients.clear(); tools.clear();
            assertEquals(List.of("tag:minecraft:vegetables"), definition.ingredients());
            assertEquals(List.of("tag:fd:knives"), definition.tools());
            assertThrows(UnsupportedOperationException.class, () -> definition.ingredients().clear());
        }
    }

    @Test void absentRecipeRequiresBothAbsentMembershipAndAbsentInfo() throws Exception {
        try (var fixture = new Fixture(directory)) {
            assertTrue(fixture.catalog.inspect(FarmersDelightCatalog.Family.COOKING_POT, "fd:missing").isEmpty());
            fixture.recipe("fd:missing", "cooking_pot", List.of(), List.of(), 0, 0, null);
            assertThrows(IllegalStateException.class,
                    () -> fixture.catalog.inspect(FarmersDelightCatalog.Family.COOKING_POT, "fd:missing"));
        }
    }

    @Test void realReflectionProjectsContainerAndOutputIdentityMaterialAndAmount() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.recipe("fd:rice", "cooking_pot", List.of("tag:minecraft:rice"), List.of(),
                    new MetadataStack(Material.BOWL, 1), List.of(new MetadataStack(Material.BREAD, 3)), 200, 0.25, "meals");
            var recipe = fixture.catalog.inspect(FarmersDelightCatalog.Family.COOKING_POT, "fd:rice").orElseThrow();
            assertEquals(new FarmersDelightCatalog.Item("minecraft:bowl", "minecraft:bowl", 1), recipe.container());
            assertEquals(List.of(new FarmersDelightCatalog.Item("minecraft:bread", "minecraft:bread", 3)), recipe.results());
        }
    }

    @Test void invalidOutputMaterialAndAmountsCannotEscapeAsMetadata() throws Exception {
        for (ItemStack result : List.of(new MetadataStack(Material.AIR, 1),
                new MetadataStack(Material.BREAD, 0), new MetadataStack(Material.BREAD, 1_000_001))) {
            try (var fixture = new Fixture(directory)) {
                fixture.recipe("fd:rice", "cooking_pot", List.of(), List.of(), null, List.of(result), 0, 0, null);
                assertThrows(IllegalStateException.class,
                        () -> fixture.catalog.inspect(FarmersDelightCatalog.Family.COOKING_POT, "fd:rice"));
            }
        }
    }

    @Test void exactApiVersionAndEveryReadinessFlagAreRequired() throws Exception {
        for (String flag : List.of("version", "recipes", "available", "contentLoaded", "folia")) {
            try (var fixture = new Fixture(directory)) {
                fixture.apiField(flag, flag.equals("version") ? 3 : flag.equals("folia"));
                assertThrows(IllegalStateException.class, fixture.catalog::summary, flag);
                assertEquals(0, fixture.recipes.getField("cookingReads").getInt(null), flag);
            }
        }
    }

    @Test void craftEngineMustBeFullyLoadedAndOutsideEveryChangingState() throws Exception {
        for (String flag : List.of("fullyLoaded", "enabling", "reloading", "stopping", "disabled")) {
            try (var fixture = new Fixture(directory)) {
                fixture.engineApi.getClass().getField(flag).set(fixture.engineApi, !flag.equals("fullyLoaded"));
                assertThrows(IllegalStateException.class, fixture.catalog::summary, flag);
                assertEquals(0, fixture.recipes.getField("cookingReads").getInt(null), flag);
            }
        }
    }

    @Test void membershipChangeBetweenRepeatedReadsRejectsTheSnapshot() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.recipeField("duringCookingIds", (Runnable) () -> {
                if (fixture.cookingReads() == 2) fixture.uncheckedRecipeField("cookingIds", List.of("fd:changed"));
            });
            assertThrows(IllegalStateException.class, () -> fixture.catalog.ids(FarmersDelightCatalog.Family.COOKING_POT));
            assertEquals(2, fixture.cookingReads());
        }
    }

    @Test void duplicateMalformedNonTextAndOversizedIdentityListsAreRejected() throws Exception {
        for (List<?> ids : List.of(List.of("fd:rice", "fd:rice"), List.of("unsafe\nid"),
                List.of(4), Collections.nCopies(FarmersDelightCatalog.MAX_RECIPES + 1, "fd:rice"))) {
            try (var fixture = new Fixture(directory)) {
                fixture.recipeField("cookingIds", ids);
                assertThrows(RuntimeException.class, () -> fixture.catalog.ids(FarmersDelightCatalog.Family.COOKING_POT));
            }
        }
    }

    @Test void replacedApiSingletonAfterMetadataReadIsRejected() throws Exception {
        try (var fixture = new Fixture(directory)) {
            Object replacement = fixture.api.getConstructor().newInstance();
            fixture.recipeField("duringCookingIds", (Runnable) () -> fixture.uncheckedStaticField(fixture.api, "current", replacement));
            assertThrows(IllegalStateException.class, fixture.catalog::summary);
        }
    }

    @Test void replacedCraftEngineSingletonAfterMetadataReadIsRejected() throws Exception {
        try (var fixture = new Fixture(directory)) {
            Object replacement = fixture.engineApi.getClass().getConstructor(JavaPlugin.class).newInstance(fixture.engine);
            fixture.recipeField("duringCookingIds", (Runnable) () -> fixture.uncheckedStaticField(fixture.engineApi.getClass(), "current", replacement));
            assertThrows(IllegalStateException.class, fixture.catalog::summary);
        }
    }

    @Test void providerUnregistrationDuringReadRejectsTheResultAndAllowsLaterRediscovery() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.recipeField("duringCookingIds", (Runnable) () -> fixture.installedProvider = null);
            assertThrows(IllegalStateException.class, fixture.catalog::summary);
            fixture.recipeField("duringCookingIds", (Runnable) () -> { });
            fixture.installedProvider = fixture.provider;
            assertEquals(new FarmersDelightCatalog.Summary(2, 1), fixture.catalog.summary());
        }
    }

    @Test void reentrantReadsInvalidateTheOuterReadAndDoNotPoisonTheNextInvocation() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.recipeField("duringCookingIds", (Runnable) () -> assertThrows(IllegalStateException.class, fixture.catalog::summary));
            assertThrows(IllegalStateException.class, fixture.catalog::summary);
            assertThrows(IllegalStateException.class, fixture.catalog::requireCurrent);
            fixture.recipeField("duringCookingIds", (Runnable) () -> { });
            assertEquals(new FarmersDelightCatalog.Summary(2, 1), fixture.catalog.summary());
        }
    }

    @Test void deliveryValidationRejectsProviderUnregistrationAfterTheReadReturned() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.catalog.summary();
            fixture.catalog.requireCurrent();
            fixture.installedProvider = null;
            assertThrows(IllegalStateException.class, fixture.catalog::requireCurrent);
            fixture.installedProvider = fixture.provider;
            assertThrows(IllegalStateException.class, fixture.catalog::requireCurrent);
        }
    }

    @Test void deliveryValidationRejectsApiAndCraftEngineReadinessChangesAfterRead() throws Exception {
        for (boolean engine : List.of(false, true)) {
            try (var fixture = new Fixture(directory)) {
                fixture.catalog.summary();
                if (engine) fixture.engineApi.getClass().getField("reloading").setBoolean(fixture.engineApi, true);
                else fixture.apiField("contentLoaded", false);
                assertThrows(IllegalStateException.class, fixture.catalog::requireCurrent);
            }
        }
    }

    @Test void deliveryValidationRetainsTheExactOriginalSingletonIdentity() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.catalog.summary();
            fixture.uncheckedStaticField(fixture.api, "current", fixture.api.getConstructor().newInstance());
            assertThrows(IllegalStateException.class, fixture.catalog::requireCurrent);
        }
    }

    @Test void finalHostGettersCannotSubstituteProvidersAfterTheirIdentityWasObserved() throws Exception {
        for (String getter : List.of("getServer", "isEnabled")) {
            for (String changed : List.of("api", "engine", "plugin")) {
                try (var fixture = new Fixture(directory)) {
                    int previous = getter.equals("getServer") ? fixture.hostServerReads : fixture.hostEnabledReads;
                    fixture.catalog.summary();
                    int observed = getter.equals("getServer") ? fixture.hostServerReads : fixture.hostEnabledReads;
                    int finalGetter = observed + observed - previous;
                    Object replacement = changed.equals("api") ? fixture.api.getConstructor().newInstance()
                            : changed.equals("engine")
                            ? fixture.engineApi.getClass().getConstructor(JavaPlugin.class).newInstance(fixture.engine) : null;
                    Runnable substitute = () -> {
                        int calls = getter.equals("getServer") ? fixture.hostServerReads : fixture.hostEnabledReads;
                        if (calls == finalGetter) {
                            if (changed.equals("api")) fixture.uncheckedStaticField(fixture.api, "current", replacement);
                            else if (changed.equals("engine"))
                                fixture.uncheckedStaticField(fixture.engineApi.getClass(), "current", replacement);
                            else fixture.installedProvider = null;
                        }
                    };
                    if (getter.equals("getServer")) fixture.onHostServer = substitute;
                    else fixture.onHostEnabled = substitute;
                    assertThrows(IllegalStateException.class, fixture.catalog::summary, getter + ":" + changed);
                    assertEquals(finalGetter, getter.equals("getServer") ? fixture.hostServerReads : fixture.hostEnabledReads);
                    assertThrows(IllegalStateException.class, fixture.catalog::requireCurrent);
                }
            }
        }
    }

    @Test void finalPluginLookupCannotReplaceTheApiAfterItsIdentityWasObserved() throws Exception {
        for (String changed : List.of("api", "engine")) {
            try (var fixture = new Fixture(directory)) {
                int previous = fixture.pluginLookups;
                fixture.catalog.summary();
                int finalLookup = fixture.pluginLookups + fixture.pluginLookups - previous;
                Object replacement = changed.equals("api") ? fixture.api.getConstructor().newInstance()
                        : fixture.engineApi.getClass().getConstructor(JavaPlugin.class).newInstance(fixture.engine);
                fixture.onPluginLookup = () -> {
                    if (fixture.pluginLookups == finalLookup)
                        fixture.uncheckedStaticField(changed.equals("api") ? fixture.api : fixture.engineApi.getClass(),
                                "current", replacement);
                };
                assertThrows(IllegalStateException.class, fixture.catalog::summary, changed);
                assertEquals(finalLookup, fixture.pluginLookups);
            }
        }
    }

    @Test void sharedParentApiClassesCannotMasqueradeAsProviderOwnedClasses() throws Exception {
        try (var fixture = new Fixture(directory, true)) {
            assertNotSame(fixture.provider.getClass().getClassLoader(), fixture.api.getClassLoader());
            assertThrows(IllegalStateException.class, fixture.catalog::summary);
        }
    }

    @Test void recipeIdentityTypeAndWorkMetadataMustMatchTheRequestedRecipe() throws Exception {
        for (String invalid : List.of("id", "family", "ticks", "experience")) {
            try (var fixture = new Fixture(directory)) {
                fixture.recipe(invalid.equals("id") ? "fd:stew" : "fd:rice",
                        invalid.equals("family") ? "cutting_board" : "cooking_pot", List.of(), List.of(),
                        invalid.equals("ticks") ? -1 : 0, invalid.equals("experience") ? Double.NaN : 0, null);
                assertThrows(IllegalStateException.class,
                        () -> fixture.catalog.inspect(FarmersDelightCatalog.Family.COOKING_POT, "fd:rice"), invalid);
            }
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Field serverField;
        final Object previousServer;
        final Server server;
        final JavaPlugin provider;
        final JavaPlugin engine;
        final Class<?> api;
        final Class<?> recipes;
        final Object engineApi;
        final ReflectiveFarmersDelightCatalog catalog;
        Plugin installedProvider;
        int hostServerReads, hostEnabledReads, pluginLookups;
        Runnable onHostServer = () -> {}, onHostEnabled = () -> {}, onPluginLookup = () -> {};

        Fixture(Path directory) throws Exception { this(directory, false); }

        Fixture(Path directory, boolean sharedApi) throws Exception {
            var manager = proxy(PluginManager.class, (method, arguments) -> switch (method) {
                case "getPlugin" -> {
                    pluginLookups++; onPluginLookup.run();
                    yield switch ((String) arguments[0]) {
                        case "Farmersdelight-Plugin-Pro" -> installedProvider;
                        case "CraftEngine" -> enginePlugin();
                        default -> throw new AssertionError(arguments[0]);
                    };
                }
                case "callEvent" -> null;
                default -> throw new AssertionError(method);
            });
            var lifecycle = proxy(LifecycleEventManager.class, (method, arguments) -> { throw new AssertionError(method); });
            var unsafe = proxy(UnsafeValues.class, (method, arguments) -> {
                assertEquals("createPluginLifecycleEventManager", method); return lifecycle;
            });
            server = proxy(Server.class, (method, arguments) -> switch (method) {
                case "getPluginManager" -> manager;
                case "getUnsafe" -> unsafe;
                case "getName" -> "Paper";
                case "getMinecraftVersion" -> "1.21.11";
                case "isPrimaryThread", "isGlobalTickThread" -> true;
                case "getLogger" -> Logger.getAnonymousLogger();
                default -> throw new AssertionError(method);
            });
            serverField = Bukkit.class.getDeclaredField("server"); serverField.setAccessible(true);
            previousServer = serverField.get(null); serverField.set(null, server);
            try {
                var providerLoader = new FixtureLoader(server, directory.resolve("farmers"),
                        "Farmersdelight-Plugin-Pro", "1.2.11", PROVIDER, sharedApi);
                provider = (JavaPlugin) Class.forName(PROVIDER, true, providerLoader).getConstructor().newInstance();
                var engineLoader = new FixtureLoader(server, directory.resolve("engine"),
                        "CraftEngine", "26.9.1", ENGINE_PLUGIN, false);
                engine = (JavaPlugin) Class.forName(ENGINE_PLUGIN, true, engineLoader).getConstructor().newInstance();
                provider.setEnabled(true); engine.setEnabled(true); installedProvider = provider;
                api = Class.forName(API, true, providerLoader);
                recipes = Class.forName(RECIPES, true, providerLoader);
                Class<?> engineClass = Class.forName(ENGINE, true, engineLoader);
                engineApi = engineClass.getConstructor(JavaPlugin.class).newInstance(engine);
                engineClass.getField("current").set(null, engineApi);
                var host = proxy(Plugin.class, (method, arguments) -> switch (method) {
                    case "getServer" -> { hostServerReads++; onHostServer.run(); yield server; }
                    case "isEnabled" -> { hostEnabledReads++; onHostEnabled.run(); yield true; }
                    default -> throw new AssertionError(method);
                });
                catalog = new ReflectiveFarmersDelightCatalog(host);
            } catch (Throwable failure) { serverField.set(null, previousServer); throw failure; }
        }

        Plugin enginePlugin() { return engine; }
        void apiField(String name, Object value) throws Exception { api.getField(name).set(api.getMethod("get").invoke(null), value); }
        void recipeField(String name, Object value) throws Exception { recipes.getField(name).set(null, value); }
        void uncheckedRecipeField(String name, Object value) { uncheckedStaticField(recipes, name, value); }
        void uncheckedStaticField(Class<?> owner, String name, Object value) {
            try { owner.getField(name).set(null, value); } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
        }
        int cookingReads() {
            try { return recipes.getField("cookingReads").getInt(null); }
            catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
        }
        void recipe(String id, String type, List<String> ingredients, List<String> tools, int ticks, double experience, String category) throws Exception {
            recipe(id, type, ingredients, tools, null, List.of(), ticks, experience, category);
        }
        void recipe(String id, String type, List<String> ingredients, List<String> tools, ItemStack container,
                    List<ItemStack> results, int ticks, double experience, String category) throws Exception {
            Class<?> info = Class.forName(INFO, true, provider.getClass().getClassLoader());
            Object recipe = info.getConstructor(String.class, String.class, List.class, List.class, ItemStack.class,
                    List.class, int.class, double.class, String.class)
                    .newInstance(id, type, ingredients, tools, container, results, ticks, experience, category);
            recipeField("cookingRecipe", recipe);
        }
        @Override public void close() throws Exception {
            try { provider.setEnabled(false); }
            finally { try { engine.setEnabled(false); } finally { serverField.set(null, previousServer); } }
        }
    }

    private static final class MetadataStack extends ItemStack {
        private final Material material;
        private final int quantity;

        MetadataStack(Material material, int quantity) { this.material = material; this.quantity = quantity; }
        @Override public Material getType() { return material; }
        @Override public int getAmount() { return quantity; }
    }

    private static final class FixtureLoader extends ClassLoader implements ConfiguredPluginClassLoader {
        private final Server server;
        private final Path directory;
        private final PluginDescriptionFile description;
        private final boolean sharedApi;
        private JavaPlugin plugin;

        FixtureLoader(Server server, Path directory, String name, String version, String main, boolean sharedApi) {
            super(ReflectiveFarmersDelightCatalogTest.class.getClassLoader());
            this.server = server; this.directory = directory; this.sharedApi = sharedApi;
            description = new PluginDescriptionFile(name, version, main);
        }

        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                if ((!name.startsWith("com.huidu.farmersdelight.") && !name.startsWith("net.momirealms.craftengine."))
                        || sharedApi && name.equals(API)) return super.loadClass(name, resolve);
                Class<?> type = findLoadedClass(name);
                if (type == null) {
                    try (var source = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                        if (source == null) throw new ClassNotFoundException(name);
                        byte[] bytes = source.readAllBytes();
                        type = defineClass(name, bytes, 0, bytes.length);
                    } catch (IOException failure) { throw new ClassNotFoundException(name, failure); }
                }
                if (resolve) resolveClass(type);
                return type;
            }
        }
        @Override public PluginMeta getConfiguration() { return description; }
        @Override public Class<?> loadClass(String name, boolean resolve, boolean checkGlobal, boolean checkLibraries) throws ClassNotFoundException { return loadClass(name, resolve); }
        @Override public void init(JavaPlugin plugin) {
            this.plugin = plugin;
            plugin.init(server, description, directory.toFile(), directory.resolve("plugin.jar").toFile(), this, description, Logger.getAnonymousLogger());
        }
        @Override public JavaPlugin getPlugin() { return plugin; }
        @Override public PluginClassLoaderGroup getGroup() { return null; }
        @Override public void close() { }
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, BiFunction<String, Object[], Object> calls) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (instance, method, arguments) -> {
            if (method.getDeclaringClass() == Object.class) return switch (method.getName()) {
                case "equals" -> instance == arguments[0];
                case "hashCode" -> System.identityHashCode(instance);
                case "toString" -> type.getSimpleName();
                default -> throw new AssertionError(method.getName());
            };
            return calls.apply(method.getName(), arguments == null ? new Object[0] : arguments);
        });
    }
}
