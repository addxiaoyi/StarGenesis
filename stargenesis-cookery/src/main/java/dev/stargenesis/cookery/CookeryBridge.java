package dev.stargenesis.cookery;

import dev.stargenesis.integrations.*;
import net.kaleidoscope.cookery.recipe.FoodRecipeRegistry;
import net.momirealms.craftengine.core.plugin.ResourceOperationCoordinator;
import java.util.*;
import java.util.function.*;

/** Main-thread admission, actual CE resource lease, and one pinned registry view per query. */
public final class CookeryBridge implements RecipeCatalog {
    public static final String SOURCE_REVISION = "7aca215fca067314d1593dd287621f96fb8913e4";
    private final BooleanSupplier primaryThread, supportedServer;
    private final Supplier<InstalledPlugin> cookery, craftengine;
    private final Supplier<CookeryAccess> provider;
    private boolean closed, reading;

    CookeryBridge(BooleanSupplier primaryThread, BooleanSupplier supportedServer,
                  Supplier<InstalledPlugin> cookery, Supplier<InstalledPlugin> craftengine, Supplier<CookeryAccess> provider) {
        this.primaryThread = Objects.requireNonNull(primaryThread);
        this.supportedServer = Objects.requireNonNull(supportedServer);
        this.cookery = Objects.requireNonNull(cookery); this.craftengine = Objects.requireNonNull(craftengine);
        this.provider = Objects.requireNonNull(provider);
    }
    private void thread() {
        if (!primaryThread.getAsBoolean()) throw new IllegalStateException("Recipe bridge requires the Paper main thread");
    }
    private static void requirePlugin(InstalledPlugin plugin, String name, String version) {
        if (plugin == null || !plugin.enabled() || !name.equals(plugin.name()) || !version.equals(plugin.version()))
            throw new IllegalStateException(name + " is missing, disabled or not audited");
    }
    private void requireOpen() {
        if (closed) throw new IllegalStateException("Recipe bridge is closed");
    }
    private void requireContext() {
        requireOpen();
        thread();
        if (!supportedServer.getAsBoolean()) throw new IllegalStateException("Recipe bridge requires verified Paper 1.21.11");
        requireOpen();
    }
    private void requireProviders() {
        requirePlugin(cookery.get(), "KaleidoscopeCookeryPlugin", "1.3.0");
        requirePlugin(craftengine.get(), "CraftEngine", "26.9.1");
    }
    private record Snapshot(Object identity, Object resourceIdentity, FoodRecipeRegistry registry,
                            ResourceOperationCoordinator resources) { }
    private Snapshot snapshot() {
        requireContext();
        requireProviders();
        requireOpen();
        var access = Objects.requireNonNull(provider.get(), "Cookery API is unavailable");
        var identity = Objects.requireNonNull(access.identity(), "Cookery identity is unavailable");
        var resourceIdentity = Objects.requireNonNull(access.resourceIdentity(), "CraftEngine identity is unavailable");
        var registry = Objects.requireNonNull(access.registry(), "Recipe registry is unavailable");
        var resources = Objects.requireNonNull(access.resources(), "Recipe resource coordinator is unavailable");
        if (!access.ready() || registry.isConfigurationLoading()) throw new IllegalStateException("Recipe provider is loading or stopping");
        // A provider callback can close or replace a service even on the main thread.
        requireProviders();
        var latest = Objects.requireNonNull(provider.get(), "Cookery API is unavailable");
        if (latest.identity() != identity || latest.resourceIdentity() != resourceIdentity
                || latest.registry() != registry || latest.resources() != resources)
            throw new IllegalStateException("Recipe provider changed during acquisition");
        requireContext();
        return new Snapshot(identity, resourceIdentity, registry, resources);
    }
    private void requireCurrent(Snapshot captured) {
        var current = snapshot();
        if (current.identity() != captured.identity() || current.resourceIdentity() != captured.resourceIdentity()
                || current.registry() != captured.registry() || current.resources() != captured.resources())
            throw new IllegalStateException("Recipe provider changed during read");
    }
    private synchronized <T> T read(Function<FoodRecipeRegistry, T> action) {
        if (reading) throw new IllegalStateException("Reentrant recipe bridge access is forbidden");
        reading = true;
        try {
            var captured = snapshot();
            try (var lease = captured.resources().acquire()) {
                requireCurrent(captured);
                var registry = captured.registry();
                long before = registry.generation();
                T result = registry.readSnapshot(() -> {
                    // Bounds precede list allocations by the provider's public metadata methods.
                    int count = registry.totalRecipeCount();
                    if (count < 0 || count > MAX_RECIPES) throw new IllegalStateException("Recipe registry budget exceeded");
                    return action.apply(registry);
                });
                requireCurrent(captured);
                if (registry.generation() != before) throw new IllegalStateException("Recipe registry changed during read");
                return result;
            }
        } finally { reading = false; }
    }
    @Override public String integrationId() { return "senluo.cookery"; }
    @Override public AdapterVerification verify(InstalledPlugin installed) {
        requirePlugin(installed, "KaleidoscopeCookeryPlugin", "1.3.0");
        summary();
        return new AdapterVerification(true, true, Set.of("cookery.read"), SOURCE_REVISION);
    }
    @Override public Summary summary() {
        return read(registry -> {
            var counts = new EnumMap<Appliance, Integer>(Appliance.class);
            for (var appliance : Appliance.values()) counts.put(appliance, registry.recipeCount(RecipeCopies.appliance(appliance)));
            return new Summary(registry.totalRecipeCount(), counts);
        });
    }
    @Override public List<String> list(Appliance appliance, Family family) {
        new Key(appliance, family, "stargenesis:validation");
        return read(registry -> RecipeCopies.ids(registry, appliance, family));
    }
    @Override public Optional<Definition> inspect(Key key) {
        Objects.requireNonNull(key);
        return read(registry -> RecipeCopies.inspect(registry, key));
    }
    @Override public synchronized void close() { thread(); closed = true; }
}
