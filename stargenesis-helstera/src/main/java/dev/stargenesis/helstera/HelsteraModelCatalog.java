package dev.stargenesis.helstera;

import dev.helstera.api.Helstera;
import dev.helstera.api.model.ModelRegistry;
import dev.stargenesis.integrations.AdapterVerification;
import dev.stargenesis.integrations.InstalledPlugin;
import dev.stargenesis.integrations.ModelCatalog;

import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/** Uses the compiled upstream API; retains no engine, registry, model or listener across calls. */
public final class HelsteraModelCatalog implements ModelCatalog {
    public static final String SOURCE_REVISION = "9298292538dc9d7c5ee800ff7e03f4c10e34ba97";
    private final BooleanSupplier primaryThread;
    private final BooleanSupplier supportedServer;
    private final Supplier<InstalledPlugin> inventory;
    private final Supplier<Optional<Helstera>> api;
    private boolean closed;
    private boolean reading;

    public HelsteraModelCatalog(BooleanSupplier primaryThread, BooleanSupplier supportedServer,
                               Supplier<InstalledPlugin> inventory, Supplier<Optional<Helstera>> api) {
        this.primaryThread = Objects.requireNonNull(primaryThread);
        this.supportedServer = Objects.requireNonNull(supportedServer);
        this.inventory = Objects.requireNonNull(inventory);
        this.api = Objects.requireNonNull(api);
    }

    @Override public String integrationId() { return "helstera"; }

    @Override public synchronized AdapterVerification verify(InstalledPlugin plugin) {
        requireProvider(plugin);
        return read(ignored -> new AdapterVerification(true, true, Set.of("model.inspect"),
                "helstera-model-catalog/" + SOURCE_REVISION));
    }

    @Override public synchronized int loadedModels() {
        return read(registry -> {
            int count = registry.count();
            if (count < 0) throw new IllegalStateException("Invalid model count");
            return count;
        });
    }

    @Override public synchronized Optional<ModelInfo> inspect(String modelId) {
        ModelCatalog.requireId(modelId);
        return read(registry -> {
            var observed = Objects.requireNonNull(registry.get(modelId), "Missing model lookup result");
            var result = observed.map(model -> {
                if (!modelId.equals(model.id())) throw new IllegalStateException("Model identity mismatch");
                var hitbox = Objects.requireNonNull(model.hitbox(), "hitbox");
                return new ModelInfo(modelId, model.scale(), model.allBones().size(),
                        hitbox.width(), hitbox.height(), model.animationNames());
            });
            var current = Objects.requireNonNull(registry.get(modelId), "Missing model lookup result");
            if (observed.orElse(null) != current.orElse(null))
                throw new IllegalStateException("Model was loaded, unloaded or replaced during inspection");
            return result;
        });
    }

    private <T> T read(Function<ModelRegistry, T> action) {
        if (reading) throw new IllegalStateException("Reentrant model reads are forbidden");
        reading = true;
        try {
            var captured = snapshot();
            requireCurrent(captured);
            T result = action.apply(captured.registry());
            requireCurrent(captured);
            return result;
        } finally { reading = false; }
    }

    private record Snapshot(Helstera api, ModelRegistry registry) { }

    private void requireCurrent(Snapshot captured) {
        var current = snapshot();
        if (captured.api() != current.api() || captured.registry() != current.registry())
            throw new IllegalStateException("Helstera API or model registry changed during the read");
    }

    private Snapshot snapshot() {
        requireContext();
        requireProvider(inventory.get());
        requireOpen();
        Helstera root = api.get().orElseThrow(() -> new IllegalStateException("Helstera API is not ready"));
        if (!"1.0.0".equals(root.apiVersion())) throw new IllegalStateException("Helstera API version is not audited");
        var registry = Objects.requireNonNull(root.getModelRegistry(), "Helstera model registry is not ready");
        requireProvider(inventory.get());
        if (api.get().orElse(null) != root) throw new IllegalStateException("Helstera API changed during acquisition");
        requireContext();
        return new Snapshot(root, registry);
    }

    private void requireOpen() {
        if (closed) throw new IllegalStateException("Model bridge is closed");
    }

    private void requireContext() {
        requireOpen();
        if (!primaryThread.getAsBoolean()) throw new IllegalStateException("Model bridge requires the Paper main thread");
        if (!supportedServer.getAsBoolean()) throw new IllegalStateException("Model bridge requires verified Paper 1.21.11");
        requireOpen();
    }

    private static void requireProvider(InstalledPlugin plugin) {
        if (plugin == null || !plugin.enabled() || !"helsteraMobs".equals(plugin.name())
                || !"1.0.0".equals(plugin.version()))
            throw new IllegalStateException("Helstera provider is missing, disabled or not audited");
    }

    /** No provider calls during close: the provider may already have unregistered its API. */
    @Override public synchronized void close() { closed = true; }
}
