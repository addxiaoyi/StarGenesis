package dev.stargenesis.paper.farmersdelight;

import org.bukkit.Server;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.function.Function;

/** Bounded context, plugin and singleton observations; no atomic provider snapshot. */
final class ReflectiveFarmersDelightCatalog implements FarmersDelightCatalog {
    static final String PROVIDER_NAME = "Farmersdelight-Plugin-Pro";
    static final String PROVIDER_VERSION = "1.2.11";
    static final String SOURCE_REVISION = "624f5f239fdd9a0d9d5a21d5ec6fc9a7af00c492";
    private static final String API = "com.huidu.farmersdelight.api.";
    private final Plugin host;
    private boolean reading;
    private boolean invalidated;
    private Provider delivered;

    ReflectiveFarmersDelightCatalog(Plugin host) { this.host = Objects.requireNonNull(host); }

    private record Provider(Plugin plugin, Plugin engine, Class<?> apiClass, Class<?> recipesClass,
                            Class<?> infoClass, Class<?> itemsClass, Class<?> engineClass,
                            Object api, Object engineApi) { }

    private Server context() {
        Server server = host.getServer();
        if (!host.isEnabled() || !server.isPrimaryThread() || !"Paper".equals(server.getName())
                || !"1.21.11".equals(server.getMinecraftVersion()))
            throw new IllegalStateException("FarmersDelight catalog requires Paper 1.21.11 primary thread");
        return server;
    }

    private Plugin plugin(Server server, String name, String version) {
        Plugin plugin = server.getPluginManager().getPlugin(name);
        if (plugin == null || !plugin.isEnabled() || plugin.getServer() != server
                || !name.equals(plugin.getName()) || !version.equals(plugin.getPluginMeta().getVersion())
                || server.getPluginManager().getPlugin(name) != plugin || !plugin.isEnabled())
            throw new IllegalStateException(name + " is missing, disabled or not audited");
        return plugin;
    }

    private Provider capture() {
        Server server = context();
        Plugin plugin = plugin(server, PROVIDER_NAME, PROVIDER_VERSION);
        Plugin engine = plugin(server, "CraftEngine", "26.9.1");
        if (!"com.huidu.farmersdelight.FarmersDelightPlugin".equals(plugin.getClass().getName()))
            throw new IllegalStateException("Unexpected FarmersDelight provider owner");
        ClassLoader loader = plugin.getClass().getClassLoader();
        Class<?> apiClass = ownedClass(loader, API + "FarmersDelightApi");
        Class<?> recipes = ownedClass(loader, API + "recipe.FarmersDelightRecipes");
        Class<?> info = ownedClass(loader, API + "recipe.RecipeInfo");
        Class<?> items = ownedClass(loader, API + "item.FarmersDelightItems");
        Object api = call(apiClass, null, "get", apiClass);
        if (api == null || api.getClass() != apiClass
                || !Integer.valueOf(4).equals(call(apiClass, api, "apiVersion", int.class))
                || !Boolean.TRUE.equals(call(apiClass, api, "hasFeature", boolean.class, new Class<?>[]{String.class}, "recipes"))
                || !Boolean.TRUE.equals(call(apiClass, api, "isAvailable", boolean.class))
                || !Boolean.TRUE.equals(call(apiClass, api, "isContentLoaded", boolean.class))
                || !Boolean.FALSE.equals(call(apiClass, api, "isFolia", boolean.class)))
            throw new IllegalStateException("FarmersDelight public API is not ready");
        Class<?> engineClass = ownedClass(engine.getClass().getClassLoader(),
                "net.momirealms.craftengine.bukkit.plugin.BukkitCraftEngine");
        Object engineApi = call(engineClass, null, "instance", engineClass);
        if (engineApi == null || !engineClass.isInstance(engineApi)
                || call(engineClass, engineApi, "javaPlugin", org.bukkit.plugin.java.JavaPlugin.class) != engine
                || !Boolean.TRUE.equals(call(engineClass, engineApi, "isFullyLoaded", boolean.class)))
            throw new IllegalStateException("CraftEngine public API is not ready");
        for (String flag : List.of("isEnabling", "isReloading", "isStopping", "isDisabled"))
            if (!Boolean.FALSE.equals(call(engineClass, engineApi, flag, boolean.class)))
                throw new IllegalStateException("CraftEngine resources are changing");
        if (context() != server || plugin(server, PROVIDER_NAME, PROVIDER_VERSION) != plugin
                || plugin(server, "CraftEngine", "26.9.1") != engine
                || call(apiClass, null, "get", apiClass) != api
                || call(engineClass, null, "instance", engineClass) != engineApi)
            throw new IllegalStateException("Provider changed during acquisition");
        return new Provider(plugin, engine, apiClass, recipes, info, items, engineClass, api, engineApi);
    }

    private void requireCurrent(Provider before) {
        Provider after = capture();
        if (before.plugin() != after.plugin() || before.engine() != after.engine() || before.api() != after.api()
                || before.engineApi() != after.engineApi() || before.apiClass() != after.apiClass()
                || before.recipesClass() != after.recipesClass() || before.infoClass() != after.infoClass()
                || before.itemsClass() != after.itemsClass() || before.engineClass() != after.engineClass())
            throw new IllegalStateException("FarmersDelight provider changed during read");
    }

    private synchronized <T> T read(Function<Provider, T> operation) {
        if (reading) { invalidated = true; throw new IllegalStateException("Reentrant FarmersDelight catalog read"); }
        reading = true;
        invalidated = false;
        delivered = null;
        try {
            Provider provider = capture();
            requireCurrent(provider);
            T result = operation.apply(provider);
            requireCurrent(provider);
            if (invalidated) throw new IllegalStateException("FarmersDelight catalog read was invalidated");
            delivered = provider;
            return result;
        } finally { reading = false; }
    }

    @Override public synchronized void requireCurrent() {
        if (reading) { invalidated = true; throw new IllegalStateException("Reentrant FarmersDelight catalog validation"); }
        if (delivered == null || invalidated) throw new IllegalStateException("FarmersDelight catalog has no current read");
        reading = true;
        try {
            requireCurrent(delivered);
            if (invalidated) throw new IllegalStateException("FarmersDelight catalog validation was invalidated");
        } catch (RuntimeException | LinkageError unavailable) {
            delivered = null;
            throw unavailable;
        } finally { reading = false; }
    }

    @Override public Summary summary() {
        return read(provider -> {
            List<String> pot = ids(provider, Family.COOKING_POT);
            List<String> board = ids(provider, Family.CUTTING_BOARD);
            if (pot.size() + board.size() > MAX_RECIPES) throw new IllegalStateException("Recipe budget exceeded");
            requireIds(provider, Family.COOKING_POT, pot);
            requireIds(provider, Family.CUTTING_BOARD, board);
            return new Summary(pot.size(), board.size());
        });
    }

    @Override public List<String> ids(Family family) {
        Objects.requireNonNull(family);
        return read(provider -> {
            List<String> ids = ids(provider, family);
            requireIds(provider, family, ids);
            return ids;
        });
    }

    private List<String> ids(Provider provider, Family family) {
        Object value = call(provider.recipesClass(), null, family == Family.COOKING_POT
                ? "cookingPotRecipeIds" : "cuttingBoardRecipeIds", List.class);
        List<?> values = bounded(value, MAX_RECIPES);
        TreeSet<String> ids = new TreeSet<>();
        for (Object entry : values) {
            if (ids.size() >= MAX_RECIPES) throw new IllegalStateException("Recipe budget exceeded");
            if (!(entry instanceof String id) || !ids.add(FarmersDelightCatalog.requireId(id)))
                throw new IllegalStateException("Invalid or duplicate recipe identity");
        }
        if (ids.size() != values.size()) throw new IllegalStateException("Recipe list changed during copy");
        return List.copyOf(ids);
    }

    private void requireIds(Provider provider, Family family, List<String> before) {
        if (!before.equals(ids(provider, family))) throw new IllegalStateException("Recipe identities changed during read");
    }

    @Override public Optional<Definition> inspect(Family family, String id) {
        Objects.requireNonNull(family);
        FarmersDelightCatalog.requireId(id);
        return read(provider -> {
            List<String> ids = ids(provider, family);
            Object info = call(provider.recipesClass(), null, family == Family.COOKING_POT
                    ? "cookingPotRecipe" : "cuttingBoardRecipe", provider.infoClass(), new Class<?>[]{String.class}, id);
            if (!ids.contains(id)) {
                if (info != null) throw new IllegalStateException("Recipe appeared during read");
                requireIds(provider, family, ids);
                return Optional.empty();
            }
            Definition result = copy(provider, family, id, info);
            requireIds(provider, family, ids);
            return Optional.of(result);
        });
    }

    private Definition copy(Provider provider, Family family, String expectedId, Object info) {
        if (info == null || info.getClass() != provider.infoClass()) throw new IllegalStateException("Recipe is unavailable");
        String id = text(call(provider.infoClass(), info, "id", String.class), 256, false);
        String type = text(call(provider.infoClass(), info, "type", String.class), 64, false);
        if (!expectedId.equals(id) || !family.token().equals(type)) throw new IllegalStateException("Recipe identity changed");
        List<String> ingredients = strings(call(provider.infoClass(), info, "ingredients", List.class));
        List<String> tools = strings(call(provider.infoClass(), info, "tools", List.class));
        Item container = item(provider, call(provider.infoClass(), info, "container", ItemStack.class));
        List<?> entries = bounded(call(provider.infoClass(), info, "results", List.class), MAX_MEMBERS);
        List<Item> results = new ArrayList<>(entries.size());
        for (Object entry : entries) {
            if (results.size() >= MAX_MEMBERS) throw new IllegalStateException("Recipe result budget exceeded");
            Item result = item(provider, entry);
            if (result == null) throw new IllegalStateException("Empty recipe output metadata");
            results.add(result);
        }
        int ticks = (Integer) call(provider.infoClass(), info, "cookTimeTicks", int.class);
        double experience = (Double) call(provider.infoClass(), info, "experience", double.class);
        if (ticks < 0 || ticks > 1728000 || !Double.isFinite(experience) || experience < 0 || experience > 1_000_000_000)
            throw new IllegalStateException("Invalid recipe work metadata");
        String category = text(call(provider.infoClass(), info, "category", String.class), 256, true);
        return new Definition(id, family, ingredients, tools, container, results, ticks, experience, category);
    }

    private Item item(Provider provider, Object value) {
        if (value == null) return null;
        if (!(value instanceof ItemStack stack) || stack.getType().isAir() || stack.getAmount() < 1 || stack.getAmount() > 1_000_000)
            throw new IllegalStateException("Invalid item metadata");
        String id = FarmersDelightCatalog.requireId(text(call(provider.itemsClass(), null, "idOf", String.class,
                new Class<?>[]{ItemStack.class}, stack), 256, false));
        return new Item(id, stack.getType().getKey().toString(), stack.getAmount());
    }

    private static List<String> strings(Object value) {
        List<?> values = bounded(value, MAX_MEMBERS);
        List<String> result = new ArrayList<>(values.size());
        for (Object entry : values) {
            if (result.size() >= MAX_MEMBERS) throw new IllegalStateException("Recipe member budget exceeded");
            result.add(text(entry, 512, false));
        }
        return List.copyOf(result);
    }

    private static List<?> bounded(Object value, int maximum) {
        if (!(value instanceof List<?> values) || values.size() > maximum)
            throw new IllegalStateException("Recipe metadata budget exceeded");
        return values;
    }

    private static String text(Object value, int maximum, boolean nullable) {
        if (value == null && nullable) return null;
        if (!(value instanceof String text) || text.length() > maximum)
            throw new IllegalStateException("Invalid recipe text metadata");
        return text;
    }

    private static Class<?> ownedClass(ClassLoader loader, String name) {
        try {
            Class<?> type = Class.forName(name, false, loader);
            if (type.getClassLoader() != loader || !Modifier.isPublic(type.getModifiers()))
                throw new IllegalStateException("Unexpected API class owner");
            return type;
        } catch (ClassNotFoundException missing) { throw new IllegalStateException("Required public API is missing", missing); }
    }

    private static Object call(Class<?> owner, Object receiver, String name, Class<?> result) {
        return call(owner, receiver, name, result, new Class<?>[0]);
    }

    private static Object call(Class<?> owner, Object receiver, String name, Class<?> result, Class<?>[] parameters, Object... arguments) {
        try {
            Method method = owner.getMethod(name, parameters);
            if (method.getReturnType() != result || Modifier.isStatic(method.getModifiers()) != (receiver == null))
                throw new IllegalStateException("Unexpected public API signature: " + name);
            return method.invoke(receiver, arguments);
        } catch (InvocationTargetException callback) {
            Throwable cause = callback.getCause();
            if (cause instanceof RuntimeException failure) throw failure;
            if (cause instanceof LinkageError failure) throw failure;
            throw new IllegalStateException("Public API invocation failed", cause);
        } catch (ReflectiveOperationException inaccessible) {
            throw new IllegalStateException("Required public API is unavailable: " + name, inaccessible);
        }
    }
}
