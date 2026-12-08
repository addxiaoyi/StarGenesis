package dev.stargenesis.paper.cookery;

import dev.stargenesis.integrations.CulinaryCatalog;
import org.bukkit.Server;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Supplier;

final class ReflectiveCookeryUpstream {
    static final List<String> APPLIANCES = List.of("POT", "STEAMER", "STOCKPOT", "SHAWARMA", "MILLSTONE", "CHOPPING_BOARD", "TEAPOT");
    static final List<String> FAMILIES = List.of("ACCURATE", "FLEX", "CHOPPING", "TEAPOT");
    static final String SOURCE_REVISION = "648f69025a1defce3d4754917691a565af6c1a67";
    static final String SOURCE_140_REVISION = "a93297f271af3a1acfb28384d2db9a27d8214c06";
    static final List<String> VERSIONS = List.of("1.3.0", "1.4.0");
    private static final String NAME = "KaleidoscopeCookeryPlugin";
    private static final String RECIPE = "net.kaleidoscope.cookery.recipe.";
    private static final String API = "net.kaleidoscope.cookery.api.";
    private static final int MAX_RECIPES = 4096, MAX_MEMBERS = 128;
    private static final int MAX_ENTRY_FRAMES = 256;
    private static final StackWalker ENTRY_STACK = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private final CookeryCommandAccess access;
    private final Server server;
    private final PluginManager plugins;
    private final Plugin plugin, engine;
    private final Class<?> apiType, registryType, foodsType, groupsType, heatType, ruleType;
    private final Class<?> engineType, coordinatorType, leaseType, keyType, applianceType;
    private final Class<?> accurateType, flexType, choppingType, teapotType, weightedType, choppingResultType, choppingModeType;
    private final Object registry, foods, groups, heat, root, coordinator;
    private final String version, engineVersion;
    private Long completedGeneration;

    static ReflectiveCookeryUpstream discover(CookeryCommandAccess access) {
        PluginManager manager = access.read(access.server()::getPluginManager);
        Plugin plugin = access.read(() -> manager.getPlugin(NAME));
        if (plugin == null) return null;
        return new ReflectiveCookeryUpstream(access, manager, plugin);
    }

    private ReflectiveCookeryUpstream(CookeryCommandAccess access, PluginManager plugins, Plugin plugin) {
        this.access = access;
        this.server = access.server();
        this.plugins = plugins;
        this.plugin = plugin;
        version = access.read(() -> plugin.getPluginMeta().getVersion());
        if (!VERSIONS.contains(version)) throw new IllegalStateException("Unaudited Cookery version");
        requirePlugin(plugin, NAME, version);
        engine = access.read(() -> plugins.getPlugin("CraftEngine"));
        if (engine == null) throw new IllegalStateException("CraftEngine is missing");
        engineVersion = access.read(() -> engine.getPluginMeta().getVersion());
        if (!List.of("26.9", "26.9.1").contains(engineVersion)) throw new IllegalStateException("Unaudited CraftEngine version");
        requirePlugin(engine, "CraftEngine", engineVersion);
        ClassLoader cookeryLoader = plugin.getClass().getClassLoader(), engineLoader = engine.getClass().getClassLoader();
        apiType = type(cookeryLoader, API + "KaleidoscopeCookeryAPI");
        registryType = type(cookeryLoader, RECIPE + "FoodRecipeRegistry");
        requireEntry();
        foodsType = type(cookeryLoader, RECIPE + "ApplianceFoodRegistry");
        groupsType = type(cookeryLoader, RECIPE + "FoodGroups");
        heatType = type(cookeryLoader, API + "HeatSourceRegistry");
        ruleType = type(cookeryLoader, API + "HeatSourceRegistry$Rule");
        applianceType = type(cookeryLoader, RECIPE + "ApplianceType");
        accurateType = type(cookeryLoader, RECIPE + "AccurateFoodRecipe");
        flexType = type(cookeryLoader, RECIPE + "FlexFoodRecipe");
        choppingType = type(cookeryLoader, RECIPE + "ChoppingBoardRecipe");
        teapotType = type(cookeryLoader, RECIPE + "TeapotRecipe");
        weightedType = type(cookeryLoader, RECIPE + "WeightedResult");
        choppingResultType = type(cookeryLoader, RECIPE + "ChoppingResult");
        choppingModeType = type(cookeryLoader, RECIPE + "ChoppingMode");
        engineType = type(engineLoader, "net.momirealms.craftengine.bukkit.plugin.BukkitCraftEngine");
        coordinatorType = type(engineLoader, "net.momirealms.craftengine.core.plugin.ResourceOperationCoordinator");
        leaseType = type(engineLoader, "net.momirealms.craftengine.core.plugin.ResourceOperationCoordinator$Lease");
        keyType = type(engineLoader, "net.momirealms.craftengine.core.util.Key");
        if (resolve(cookeryLoader, keyType.getName()) != keyType || !AutoCloseable.class.isAssignableFrom(leaseType))
            throw new IllegalStateException("Cookery and CraftEngine type identities differ");
        if (!applianceType.isEnum() || !choppingModeType.isEnum()) throw new IllegalStateException("Unexpected recipe enum types");
        if (!java.util.Arrays.stream(applianceType.getEnumConstants()).map(value -> ((Enum<?>) value).name()).toList().equals(APPLIANCES))
            throw new IllegalStateException("Unexpected official Cookery appliances");
        requireFlexShape();
        registry = exact(staticCall(apiType, "foodRecipes", registryType), registryType);
        foods = exact(staticCall(apiType, "applianceFoods", foodsType), foodsType);
        groups = exact(staticCall(apiType, "foodGroups", groupsType), groupsType);
        heat = exact(staticCall(apiType, "heatSources", heatType), heatType);
        root = staticCall(engineType, "instance", engineType);
        if (root == null || !engineType.isInstance(root) || root.getClass().getClassLoader() != engineLoader)
            throw new IllegalStateException("Unexpected CraftEngine root");
        coordinator = exact(raw(engineType, root, "resourceOperations", coordinatorType), coordinatorType);
        method(coordinatorType, "acquire", leaseType, false);
        method(leaseType, "close", void.class, false);
        requireCurrent();
    }

    private Class<?> type(ClassLoader loader, String name) {
        Class<?> result = access.read(() -> resolve(loader, name));
        if (result.getClassLoader() != loader || !Modifier.isPublic(result.getModifiers()))
            throw new IllegalStateException("Unexpected provider API type");
        return result;
    }

    private static Class<?> resolve(ClassLoader loader, String name) {
        try { return Class.forName(name, false, loader); }
        catch (ClassNotFoundException failure) { throw new IllegalStateException("Cookery API is missing", failure); }
    }

    private void requireFlexShape() {
        if (!flexType.isRecord()) throw new IllegalStateException("Unexpected flexible recipe type");
        var names = new ArrayList<>(List.of("id", "result", "cook", "perfect", "liquids", "carrier",
                "useEquivalentFoods", "useSeasonings", "norm", "totalWeight", "cookingTime", "stirFryCount"));
        var types = new ArrayList<Class<?>>(List.of(keyType, keyType, applianceType, Map.class, List.class, keyType,
                boolean.class, boolean.class, double.class, int.class, int.class, int.class));
        if (version.equals("1.4.0")) { names.add("allowExtraIngredients"); types.add(boolean.class); }
        var components = flexType.getRecordComponents();
        if (components.length != names.size()) throw new IllegalStateException("Cookery version and recipe shape differ");
        for (int index = 0; index < components.length; index++)
            if (!components[index].getName().equals(names.get(index)) || components[index].getType() != types.get(index))
                throw new IllegalStateException("Cookery version and recipe shape differ");
    }

    CulinaryCatalog.Source source() {
        return version.equals("1.4.0") ? CookeryCulinaryCatalog.SOURCE_140 : CookeryCulinaryCatalog.SOURCE;
    }

    private void requireEntry() {
        boolean allowed = ENTRY_STACK.walk(frames -> {
            var iterator = frames.iterator();
            for (int count = 0; count < MAX_ENTRY_FRAMES; count++) {
                if (!iterator.hasNext()) return true;
                if (iterator.next().getDeclaringClass() == registryType) return false;
            }
            return !iterator.hasNext();
        });
        if (!allowed) throw new IllegalStateException("Cookery catalog entry from an active registry operation or an excessive call stack is forbidden");
    }

    private void requirePlugin(Plugin expected, String name, String version) {
        if (expected == null || access.read(server::getPluginManager) != plugins
                || access.read(() -> plugins.getPlugin(name)) != expected || !access.read(expected::isEnabled)
                || access.read(expected::getServer) != server || !name.equals(access.read(expected::getName))
                || !version.equals(access.read(() -> expected.getPluginMeta().getVersion())))
            throw new IllegalStateException("Cookery provider changed or is unavailable");
    }

    void requireCurrent() {
        requirePlugin(plugin, NAME, version);
        requirePlugin(engine, "CraftEngine", engineVersion);
        requireResources();
        requirePlugin(plugin, NAME, version);
        requirePlugin(engine, "CraftEngine", engineVersion);
        if (access.finishing()) requireResources();
    }

    private void requireResources() {
        if (staticCall(apiType, "plugin", Plugin.class) != plugin
                || staticCall(apiType, "foodRecipes", registryType) != registry
                || staticCall(apiType, "applianceFoods", foodsType) != foods
                || staticCall(apiType, "foodGroups", groupsType) != groups
                || staticCall(apiType, "heatSources", heatType) != heat
                || staticCall(engineType, "instance", engineType) != root
                || raw(engineType, root, "javaPlugin", JavaPlugin.class) != engine
                || raw(engineType, root, "resourceOperations", coordinatorType) != coordinator
                || !Boolean.TRUE.equals(raw(engineType, root, "isFullyLoaded", boolean.class))
                || !Boolean.FALSE.equals(raw(registryType, registry, "isConfigurationLoading", boolean.class))
                || !Boolean.FALSE.equals(raw(registryType, registry, "isConfigurationWriter", boolean.class)))
            throw new IllegalStateException("Cookery resources are unavailable or changing");
        for (String flag : List.of("isEnabling", "isReloading", "isStopping", "isDisabled"))
            if (!Boolean.FALSE.equals(raw(engineType, root, flag, boolean.class)))
                throw new IllegalStateException("CraftEngine resources are changing");
        if (completedGeneration != null && !completedGeneration.equals(raw(registryType, registry, "generation", long.class)))
            throw new IllegalStateException("Cookery generation changed before delivery");
    }

    private static Method method(Class<?> owner, String name, Class<?> result, boolean isStatic, Class<?>... parameters) {
        try {
            Method method = owner.getMethod(name, parameters);
            if (method.getReturnType() != result || Modifier.isStatic(method.getModifiers()) != isStatic
                    || !Modifier.isPublic(method.getModifiers()) || !Modifier.isPublic(method.getDeclaringClass().getModifiers()))
                throw new NoSuchMethodException(name);
            return method;
        } catch (NoSuchMethodException failure) { throw new IllegalStateException("Unsupported Cookery API signature", failure); }
    }

    private static Object invoke(Method method, Object receiver, Object... args) {
        try { return method.invoke(receiver, args); }
        catch (IllegalAccessException failure) { throw new IllegalStateException("Cookery API is inaccessible", failure); }
        catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof Error error && !(error instanceof LinkageError)) throw error;
            throw new IllegalStateException("Cookery provider operation failed", failure.getCause());
        }
    }

    private Object raw(Class<?> owner, Object receiver, String name, Class<?> result, Class<?>[] parameters, Object... args) {
        Method method = method(owner, name, result, receiver == null, parameters);
        return access.read(() -> invoke(method, receiver, args));
    }

    private Object raw(Class<?> owner, Object receiver, String name, Class<?> result) {
        return raw(owner, receiver, name, result, new Class<?>[0]);
    }

    private Object staticCall(Class<?> owner, String name, Class<?> result) { return raw(owner, null, name, result); }

    private Object call(Class<?> owner, Object receiver, String name, Class<?> result, Class<?>[] parameters, Object... args) {
        requireCurrent();
        Object value = raw(owner, receiver, name, result, parameters, args);
        requireCurrent();
        return value;
    }

    private Object call(Class<?> owner, Object receiver, String name, Class<?> result) {
        return call(owner, receiver, name, result, new Class<?>[0]);
    }

    private <T> T snapshot(Supplier<T> action) {
        requireEntry();
        requireCurrent();
        Method acquire = method(coordinatorType, "acquire", leaseType, false);
        Object lease = null;
        try {
            if (!access.allowed()) throw new IllegalStateException("Cookery authorization changed");
            lease = invoke(acquire, coordinator);
            exact(lease, leaseType);
            requireCurrent();
            long before = (Long) raw(registryType, registry, "generation", long.class);
            boolean[] entered = {false}, completed = {false}, finished = {false}, invalid = {false};
            Object[] captured = new Object[1];
            Supplier<T> reader = () -> {
                if (entered[0] || finished[0]) {
                    invalid[0] = true;
                    throw new IllegalStateException("Unexpected snapshot callback");
                }
                entered[0] = true;
                requireCurrent();
                int total = (Integer) raw(registryType, registry, "totalRecipeCount", int.class);
                if (total < 0 || total > MAX_RECIPES) throw new IllegalStateException("Cookery recipe budget exceeded");
                T value = action.get();
                requireCurrent();
                captured[0] = value;
                completed[0] = true;
                return value;
            };
            Object returned;
            try { returned = raw(registryType, registry, "readSnapshot", Object.class, new Class<?>[]{Supplier.class}, reader); }
            finally { finished[0] = true; }
            if (invalid[0] || !entered[0] || !completed[0] || returned != captured[0])
                throw new IllegalStateException("Unexpected snapshot result");
            requireCurrent();
            if ((Long) raw(registryType, registry, "generation", long.class) != before)
                throw new IllegalStateException("Cookery generation changed during read");
            completedGeneration = before;
            @SuppressWarnings("unchecked") T result = (T) returned;
            return result;
        } finally {
            if (lease != null && lease.getClass() == leaseType) invoke(method(leaseType, "close", void.class, false), lease);
        }
    }

    List<String> status() {
        return snapshot(() -> {
            int total = (Integer) call(registryType, registry, "totalRecipeCount", int.class);
            var lines = new ArrayList<String>();
            lines.add("官方 Cookery " + version + " · CraftEngine " + engineVersion + " · recipes=" + total + " · read-only");
            for (String appliance : APPLIANCES) {
                int count = (Integer) call(registryType, registry, "recipeCount", int.class, new Class<?>[]{applianceType}, appliance(appliance));
                if (count < 0 || count > total) throw new IllegalStateException("Invalid appliance recipe count");
                lines.add(appliance + "=" + count);
            }
            return List.copyOf(lines);
        });
    }

    List<String> groups() {
        return snapshot(() -> {
            List<String> equivalents = keys(call(groupsType, groups, "equivalentTags", List.class));
            List<String> seasonings = keys(call(groupsType, groups, "seasoningTags", List.class));
            if ((Integer) call(groupsType, groups, "equivalentTagCount", int.class) != equivalents.size()
                    || (Integer) call(groupsType, groups, "seasoningTagCount", int.class) != seasonings.size()
                    || !equivalents.equals(keys(call(groupsType, groups, "equivalentTags", List.class)))
                    || !seasonings.equals(keys(call(groupsType, groups, "seasoningTags", List.class))))
                throw new IllegalStateException("Cookery food groups changed");
            var lines = new ArrayList<String>();
            lines.add("Cookery groups · equivalent=" + equivalents.size() + " · seasoning=" + seasonings.size());
            for (String key : equivalents) lines.add("equivalent " + key);
            for (String key : seasonings) lines.add("seasoning " + key);
            return List.copyOf(lines);
        });
    }

    List<String> allowed(String appliance, String id) {
        return snapshot(() -> {
            Object result = call(foodsType, foods, "isAllowed", boolean.class,
                    new Class<?>[]{applianceType, String.class}, appliance(appliance), id);
            return List.of("Cookery allowed · appliance=" + appliance + " · item=" + id + " · allowed=" + result);
        });
    }

    List<String> heat(String id) {
        return snapshot(() -> {
            Object key = call(keyType, null, "of", keyType, new Class<?>[]{String.class}, id);
            exact(key, keyType);
            String first = heatRule(key), second = heatRule(key);
            if (!first.equals(second)) throw new IllegalStateException("Cookery heat rule changed");
            return List.of("Cookery heat · block=" + id + " · " + first,
                    "仅规则元数据；未查询方块或判定世界中的实际温度。");
        });
    }

    private String heatRule(Object key) {
        Object rule = call(heatType, heat, "rule", ruleType, new Class<?>[]{keyType}, key);
        if (rule == null) return "rule=built-in-detection";
        exact(rule, ruleType);
        Object property = call(ruleType, rule, "property", String.class);
        boolean expected = (Boolean) call(ruleType, rule, "expected", boolean.class);
        if (property == null) return "rule=always-hot";
        if (!(property instanceof String name) || name.length() > 64 || !name.matches("[a-z0-9_]+"))
            throw new IllegalStateException("Invalid heat property");
        return "rule=property · property=" + name + " · expected=" + expected;
    }

    List<String> ids(String appliance, String family) {
        return snapshot(() -> recipeIds(recipes(appliance, family), recipeType(family), appliance, family));
    }

    CulinaryCatalog.Summary metadataSummary(CulinaryCatalog.Source source) {
        return snapshot(() -> {
            int total = (Integer) call(registryType, registry, "totalRecipeCount", int.class);
            var counts = new LinkedHashMap<CulinaryCatalog.Group, Integer>();
            var observed = new LinkedHashMap<CulinaryCatalog.Group, List<String>>();
            int counted = 0;
            for (String appliance : APPLIANCES) {
                int applianceCount = 0;
                for (String family : FAMILIES) {
                    if (!supports(appliance, family)) continue;
                    List<String> ids = recipeIds(recipes(appliance, family), recipeType(family), appliance, family);
                    var group = new CulinaryCatalog.Group(source.id(), appliance, family);
                    counts.put(group, ids.size());
                    observed.put(group, ids);
                    applianceCount += ids.size();
                    counted += ids.size();
                    if (counted > MAX_RECIPES) throw new IllegalStateException("Cookery recipe budget exceeded");
                }
                if (applianceCount != (Integer) call(registryType, registry, "recipeCount", int.class,
                        new Class<?>[]{applianceType}, appliance(appliance)))
                    throw new IllegalStateException("Cookery appliance counts disagree");
            }
            if (counted != total || total != (Integer) call(registryType, registry, "totalRecipeCount", int.class))
                throw new IllegalStateException("Cookery recipe counts disagree");
            for (var entry : observed.entrySet()) {
                var group = entry.getKey();
                if (!entry.getValue().equals(recipeIds(recipes(group.appliance(), group.family()),
                        recipeType(group.family()), group.appliance(), group.family())))
                    throw new IllegalStateException("Cookery recipe identities changed");
            }
            return new CulinaryCatalog.Summary(source, counts);
        });
    }

    Optional<CulinaryCatalog.Definition> metadataDefinition(CulinaryCatalog.Key key) {
        return snapshot(() -> {
            String appliance = key.group().appliance(), family = key.group().family();
            List<?> recipes = recipes(appliance, family);
            Class<?> type = recipeType(family);
            List<String> ids = recipeIds(recipes, type, appliance, family);
            Object selected = null;
            for (Object recipe : recipes)
                if (key(call(type, recipe, "id", keyType)).equals(key.id())) selected = recipe;
            Optional<CulinaryCatalog.Definition> result = selected == null ? Optional.empty()
                    : Optional.of(new CulinaryCatalog.Definition(key, metadataFields(selected, type, family)));
            if (!ids.equals(recipeIds(recipes(appliance, family), type, appliance, family)))
                throw new IllegalStateException("Cookery recipe identities changed");
            return result;
        });
    }

    List<String> inspect(String appliance, String family, String id) {
        return snapshot(() -> {
            List<?> recipes = recipes(appliance, family);
            Class<?> type = recipeType(family);
            List<String> ids = recipeIds(recipes, type, appliance, family);
            Object selected = null;
            for (Object recipe : recipes) if (key(call(type, recipe, "id", keyType)).equals(id)) selected = recipe;
            if (selected == null) return List.of("Cookery 配方尚未加载：" + appliance + "/" + family + "/" + id);
            var lines = new ArrayList<String>();
            lines.add("Cookery " + appliance + "/" + family + "/" + id + " · 公开定义元数据");
            copyRecipe(lines, selected, type, family);
            if (!ids.equals(recipeIds(recipes(appliance, family), type, appliance, family)))
                throw new IllegalStateException("Cookery recipe identities changed");
            return List.copyOf(lines);
        });
    }

    private Class<?> recipeType(String family) {
        return switch (family) {
            case "ACCURATE" -> accurateType;
            case "FLEX" -> flexType;
            case "CHOPPING" -> choppingType;
            case "TEAPOT" -> teapotType;
            default -> throw new IllegalArgumentException("Unknown family");
        };
    }

    private List<?> recipes(String appliance, String family) {
        if (!supports(appliance, family))
            throw new IllegalArgumentException("Unsupported appliance and recipe family");
        Object result = switch (family) {
            case "ACCURATE" -> call(registryType, registry, "accurateRecipes", List.class, new Class<?>[]{applianceType}, appliance(appliance));
            case "FLEX" -> call(registryType, registry, "flexRecipes", List.class, new Class<?>[]{applianceType}, appliance(appliance));
            case "CHOPPING" -> call(registryType, registry, "choppingRecipes", List.class);
            case "TEAPOT" -> call(registryType, registry, "teapotRecipes", List.class);
            default -> throw new IllegalArgumentException("Unknown family");
        };
        return list(result, MAX_RECIPES);
    }

    static boolean supports(String appliance, String family) {
        return APPLIANCES.contains(appliance) && FAMILIES.contains(family)
                && (!family.equals("CHOPPING") || appliance.equals("CHOPPING_BOARD"))
                && (!family.equals("TEAPOT") || appliance.equals("TEAPOT"))
                && (!family.equals("FLEX") || List.of("POT", "STOCKPOT").contains(appliance));
    }

    private List<String> recipeIds(List<?> recipes, Class<?> type, String appliance, String family) {
        var result = new TreeSet<String>();
        for (Object recipe : recipes) {
            exact(recipe, type);
            if (family.equals("ACCURATE") || family.equals("FLEX")) {
                Object cook = call(type, recipe, "cook", applianceType);
                if (cook != appliance(appliance)) throw new IllegalStateException("Cookery appliance identity differs");
            }
            if (!result.add(key(call(type, recipe, "id", keyType)))) throw new IllegalStateException("Duplicate recipe identity");
        }
        return List.copyOf(result);
    }

    private void copyRecipe(List<String> lines, Object recipe, Class<?> type, String family) {
        if (!family.equals("FLEX")) lines.add("input=" + key(call(type, recipe, "input", keyType)));
        switch (family) {
            case "ACCURATE" -> {
                lines.add("results=" + results(call(type, recipe, "results", List.class), false));
                lines.add("resultCount=" + number(type, recipe, "resultCount", 1) + " · rotations=" + number(type, recipe, "rotations", 0)
                        + " · cookingTime=" + number(type, recipe, "cookingTime", 0));
                List<?> lore = list(call(type, recipe, "lore", List.class), MAX_MEMBERS);
                for (Object line : lore) if (!(line instanceof String text) || text.length() > 1024)
                    throw new IllegalStateException("Invalid lore metadata");
                lines.add("loreLines=" + lore.size());
            }
            case "FLEX" -> {
                lines.add("result=" + key(call(type, recipe, "result", keyType)));
                Object perfect = call(type, recipe, "perfect", Map.class);
                if (!(perfect instanceof Map<?, ?> map)) throw new IllegalStateException("Invalid ingredient map");
                int size = access.read(map::size);
                if (size < 0 || size > MAX_MEMBERS) throw new IllegalStateException("Ingredient budget exceeded");
                var entries = new TreeSet<String>();
                var members = access.read(map::entrySet);
                var iterator = access.read(members::iterator);
                while (access.read(iterator::hasNext)) {
                    requireCurrent();
                    if (entries.size() >= MAX_MEMBERS) throw new IllegalStateException("Ingredient budget exceeded");
                    var entry = access.read(iterator::next);
                    Object rawWeight = access.read(entry::getValue);
                    if (!(rawWeight instanceof Integer weight) || weight < 1 || weight > 1_000_000)
                        throw new IllegalStateException("Invalid ingredient weight");
                    if (!entries.add(key(access.read(entry::getKey)) + "*" + weight)) throw new IllegalStateException("Duplicate ingredient");
                    requireCurrent();
                }
                if (entries.size() != size) throw new IllegalStateException("Ingredient map changed");
                lines.add("perfect=" + entries);
                lines.add("liquids=" + keys(call(type, recipe, "liquids", List.class)));
                Object carrier = call(type, recipe, "carrier", keyType);
                lines.add("carrier=" + (carrier == null ? "null" : key(carrier)));
                double norm = (Double) call(type, recipe, "norm", double.class);
                if (!Double.isFinite(norm) || norm < 0 || norm > 1_000_000_000) throw new IllegalStateException("Invalid recipe norm");
                String toggles = "useEquivalentFoods=" + call(type, recipe, "useEquivalentFoods", boolean.class)
                        + " · useSeasonings=" + call(type, recipe, "useSeasonings", boolean.class);
                if (version.equals("1.4.0")) toggles += " · allowExtraIngredients=" + call(type, recipe, "allowExtraIngredients", boolean.class);
                lines.add(toggles);
                lines.add("norm=" + norm + " · totalWeight=" + number(type, recipe, "totalWeight", 0)
                        + " · cookingTime=" + number(type, recipe, "cookingTime", 0) + " · stirFryCount=" + number(type, recipe, "stirFryCount", 0));
            }
            case "CHOPPING" -> {
                Object mode = call(type, recipe, "mode", choppingModeType);
                if (!(mode instanceof Enum<?> value) || value.getDeclaringClass() != choppingModeType
                        || !List.of("SINGLE", "SINGLE_EXTRA", "MULTI_RANDOM").contains(value.name()))
                    throw new IllegalStateException("Invalid chopping mode");
                lines.add("stage=" + number(type, recipe, "stage", 0) + " · mode=" + value.name());
                List<?> values = list(call(type, recipe, "values", List.class), MAX_MEMBERS);
                var models = new ArrayList<String>();
                for (Object item : values) {
                    if (!(item instanceof String model) || model.length() > 512) throw new IllegalStateException("Invalid chopping model");
                    models.add(model);
                }
                lines.add("values=" + models);
                lines.add("results=" + results(call(type, recipe, "results", List.class), true));
                lines.add("extras=" + results(call(type, recipe, "extras", List.class), true));
            }
            case "TEAPOT" -> {
                lines.add("fluid=" + key(call(type, recipe, "fluid", keyType)) + " · result=" + key(call(type, recipe, "result", keyType)));
                lines.add("ingredientCount=" + number(type, recipe, "ingredientCount", 1) + " · resultCount=" + number(type, recipe, "resultCount", 1)
                        + " · time=" + number(type, recipe, "time", 0));
            }
            default -> throw new IllegalArgumentException("Unknown family");
        }
    }

    private Map<String, Object> metadataFields(Object recipe, Class<?> type, String family) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("id", key(call(type, recipe, "id", keyType)));
        if (!family.equals("FLEX")) fields.put("input", key(call(type, recipe, "input", keyType)));
        switch (family) {
            case "ACCURATE" -> {
                fields.put("cook", ((Enum<?>) call(type, recipe, "cook", applianceType)).name());
                fields.put("results", metadataResults(call(type, recipe, "results", List.class), false));
                fields.put("rotations", number(type, recipe, "rotations", 0));
                fields.put("resultCount", number(type, recipe, "resultCount", 1));
                fields.put("lore", metadataStrings(call(type, recipe, "lore", List.class), 1024));
                fields.put("cookingTime", number(type, recipe, "cookingTime", 0));
            }
            case "FLEX" -> {
                fields.put("result", key(call(type, recipe, "result", keyType)));
                fields.put("cook", ((Enum<?>) call(type, recipe, "cook", applianceType)).name());
                fields.put("perfect", metadataIngredients(call(type, recipe, "perfect", Map.class)));
                fields.put("liquids", keys(call(type, recipe, "liquids", List.class)));
                Object carrier = call(type, recipe, "carrier", keyType);
                fields.put("carrier", carrier == null ? null : key(carrier));
                fields.put("useEquivalentFoods", call(type, recipe, "useEquivalentFoods", boolean.class));
                fields.put("useSeasonings", call(type, recipe, "useSeasonings", boolean.class));
                if (version.equals("1.4.0")) fields.put("allowExtraIngredients", call(type, recipe, "allowExtraIngredients", boolean.class));
                double norm = (Double) call(type, recipe, "norm", double.class);
                if (!Double.isFinite(norm) || norm < 0 || norm > 1_000_000_000)
                    throw new IllegalStateException("Invalid recipe norm");
                fields.put("norm", norm);
                fields.put("totalWeight", number(type, recipe, "totalWeight", 0));
                fields.put("cookingTime", number(type, recipe, "cookingTime", 0));
                fields.put("stirFryCount", number(type, recipe, "stirFryCount", 0));
            }
            case "CHOPPING" -> {
                fields.put("stage", number(type, recipe, "stage", 0));
                fields.put("values", metadataStrings(call(type, recipe, "values", List.class), 512));
                Object mode = call(type, recipe, "mode", choppingModeType);
                if (!(mode instanceof Enum<?> value) || value.getDeclaringClass() != choppingModeType
                        || !List.of("SINGLE", "SINGLE_EXTRA", "MULTI_RANDOM").contains(value.name()))
                    throw new IllegalStateException("Invalid chopping mode");
                fields.put("mode", value.name());
                fields.put("results", metadataResults(call(type, recipe, "results", List.class), true));
                fields.put("extras", metadataResults(call(type, recipe, "extras", List.class), true));
            }
            case "TEAPOT" -> {
                fields.put("fluid", key(call(type, recipe, "fluid", keyType)));
                fields.put("ingredientCount", number(type, recipe, "ingredientCount", 1));
                fields.put("result", key(call(type, recipe, "result", keyType)));
                fields.put("resultCount", number(type, recipe, "resultCount", 1));
                fields.put("time", number(type, recipe, "time", 0));
            }
            default -> throw new IllegalArgumentException("Unknown family");
        }
        return fields;
    }

    private Map<String, Object> metadataIngredients(Object source) {
        if (!(source instanceof Map<?, ?> values)) throw new IllegalStateException("Invalid ingredient map");
        int size = access.read(values::size);
        if (size < 0 || size > MAX_MEMBERS) throw new IllegalStateException("Ingredient budget exceeded");
        var result = new TreeMap<String, Object>();
        var entries = access.read(values::entrySet);
        var iterator = access.read(entries::iterator);
        while (access.read(iterator::hasNext)) {
            requireCurrent();
            if (result.size() >= MAX_MEMBERS) throw new IllegalStateException("Ingredient budget exceeded");
            var entry = access.read(iterator::next);
            String id = key(access.read(entry::getKey));
            Object rawWeight = access.read(entry::getValue);
            if (!(rawWeight instanceof Integer weight) || weight < 1 || weight > 1_000_000
                    || result.putIfAbsent(id, weight) != null)
                throw new IllegalStateException("Invalid or duplicate ingredient weight");
            requireCurrent();
        }
        if (result.size() != size || access.read(values::size) != size)
            throw new IllegalStateException("Ingredient map changed");
        return result;
    }

    private List<Map<String, Object>> metadataResults(Object source, boolean chopping) {
        Class<?> type = chopping ? choppingResultType : weightedType;
        var result = new ArrayList<Map<String, Object>>();
        for (Object item : list(source, MAX_MEMBERS)) {
            exact(item, type);
            var fields = new LinkedHashMap<String, Object>();
            fields.put("key", key(call(type, item, "key", keyType)));
            if (chopping) fields.put("count", number(type, item, "count", 1));
            fields.put("weight", number(type, item, "weight", 0));
            result.add(fields);
        }
        return result;
    }

    private List<String> metadataStrings(Object source, int maximumLength) {
        var result = new ArrayList<String>();
        for (Object item : list(source, MAX_MEMBERS)) {
            if (!(item instanceof String text) || text.length() > maximumLength)
                throw new IllegalStateException("Invalid text recipe metadata");
            result.add(text);
        }
        return List.copyOf(result);
    }

    private int number(Class<?> type, Object receiver, String name, int minimum) {
        int result = (Integer) call(type, receiver, name, int.class);
        if (result < minimum || result > 1_000_000_000) throw new IllegalStateException("Invalid numeric recipe metadata");
        return result;
    }

    private List<String> results(Object source, boolean chopping) {
        Class<?> type = chopping ? choppingResultType : weightedType;
        var result = new ArrayList<String>();
        for (Object item : list(source, MAX_MEMBERS)) {
            exact(item, type);
            String id = key(call(type, item, "key", keyType));
            int weight = number(type, item, "weight", 0);
            result.add(id + (chopping ? "*" + number(type, item, "count", 1) : "") + "@weight=" + weight);
        }
        return List.copyOf(result);
    }

    private List<String> keys(Object source) {
        var result = new ArrayList<String>();
        var unique = new HashSet<String>();
        for (Object item : list(source, MAX_MEMBERS)) {
            String key = key(item);
            if (!unique.add(key)) throw new IllegalStateException("Duplicate key metadata");
            result.add(key);
        }
        return List.copyOf(result);
    }

    private List<?> list(Object source, int maximum) {
        if (!(source instanceof List<?> values)) throw new IllegalStateException("Invalid Cookery collection");
        requireCurrent();
        int size = access.read(values::size);
        if (size < 0 || size > maximum) throw new IllegalStateException("Cookery collection budget exceeded");
        var result = new ArrayList<Object>(size);
        for (int index = 0; index < size; index++) {
            int offset = index;
            requireCurrent();
            result.add(access.read(() -> values.get(offset)));
            requireCurrent();
        }
        if (access.read(values::size) != size) throw new IllegalStateException("Cookery collection changed");
        requireCurrent();
        return result;
    }

    private String key(Object value) {
        exact(value, keyType);
        Object text = call(keyType, value, "asString", String.class);
        if (!(text instanceof String id)) throw new IllegalStateException("Invalid Cookery key");
        return CookeryUpstreamController.requireId(id);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private Object appliance(String value) { return Enum.valueOf((Class) applianceType, value); }

    private static Object exact(Object value, Class<?> expected) {
        if (value == null || value.getClass() != expected) throw new IllegalStateException("Unexpected Cookery value type");
        return value;
    }
}
