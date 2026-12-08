package dev.stargenesis.paper.farmersdelight;

import dev.stargenesis.integrations.CulinaryCatalog;
import org.bukkit.Server;
import org.bukkit.plugin.Plugin;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/** Detached public metadata; no atomic snapshot, recipe execution or inventory access. */
public final class FarmersDelightCulinaryCatalog implements CulinaryCatalog, AutoCloseable {
    public static final Source SOURCE = new Source("farmersdelight", ReflectiveFarmersDelightCatalog.SOURCE_REVISION,
            Consistency.OBSERVED_READ);
    private final Plugin host;
    private final Supplier<FarmersDelightCatalog> catalogs;
    private Invocation current;
    private boolean closed;

    private static final class Invocation {
        private Server server;
        private boolean active = true;
    }

    public FarmersDelightCulinaryCatalog(Plugin host) {
        this(host, () -> new ReflectiveFarmersDelightCatalog(host));
    }

    FarmersDelightCulinaryCatalog(Plugin host, Supplier<FarmersDelightCatalog> catalogs) {
        this.host = Objects.requireNonNull(host);
        this.catalogs = Objects.requireNonNull(catalogs);
    }

    private Invocation begin() {
        if (closed) throw new IllegalStateException("Culinary source is closed");
        if (current != null) {
            current.active = false;
            throw new IllegalStateException("Reentrant culinary read");
        }
        var invocation = new Invocation();
        current = invocation;
        return invocation;
    }

    private void requireActive(Invocation invocation) {
        if (closed || current != invocation || !invocation.active)
            throw new IllegalStateException("Culinary source invocation changed");
    }

    private void requireContext(Invocation invocation) {
        requireActive(invocation);
        if (!host.isEnabled()
                || invocation.server == null || host.getServer() != invocation.server
                || !invocation.server.isPrimaryThread() || !"Paper".equals(invocation.server.getName())
                || !"1.21.11".equals(invocation.server.getMinecraftVersion()))
            throw new IllegalStateException("Culinary source context changed");
        requireActive(invocation);
    }

    private synchronized <T> T read(Function<FarmersDelightCatalog, T> operation, boolean optional, T unavailable) {
        Invocation invocation = begin();
        try {
            invocation.server = host.getServer();
            requireContext(invocation);
            try {
                FarmersDelightCatalog catalog = Objects.requireNonNull(catalogs.get(), "catalog");
                requireContext(invocation);
                T result = operation.apply(catalog);
                catalog.requireCurrent();
                requireContext(invocation);
                catalog.requireCurrent();
                requireActive(invocation);
                return result;
            } catch (RuntimeException | LinkageError failure) {
                requireContext(invocation);
                if (optional) return unavailable;
                throw failure;
            }
        } finally {
            invocation.active = false;
            if (current == invocation) current = null;
        }
    }

    @Override public List<Source> sources() {
        return read(catalog -> { summary(catalog); return List.of(SOURCE); }, true, List.of());
    }

    @Override public Summary summary(String sourceId) {
        requireSource(sourceId);
        return read(this::summary, false, null);
    }

    private Summary summary(FarmersDelightCatalog catalog) {
        var summary = catalog.summary();
        if (summary.cookingPot() < 0 || summary.cuttingBoard() < 0
                || (long) summary.cookingPot() + summary.cuttingBoard() > FarmersDelightCatalog.MAX_RECIPES)
            throw new IllegalStateException("FarmersDelight recipe budget exceeded");
        var counts = new LinkedHashMap<Group, Integer>();
        counts.put(group(FarmersDelightCatalog.Family.COOKING_POT), summary.cookingPot());
        counts.put(group(FarmersDelightCatalog.Family.CUTTING_BOARD), summary.cuttingBoard());
        return new Summary(SOURCE, counts);
    }

    @Override public List<String> list(Group group) {
        FarmersDelightCatalog.Family family = family(group);
        return read(catalog -> {
            List<String> supplied = Objects.requireNonNull(catalog.ids(family));
            if (supplied.size() > FarmersDelightCatalog.MAX_RECIPES)
                throw new IllegalStateException("FarmersDelight recipe budget exceeded");
            List<String> ids = List.copyOf(supplied);
            if (ids.size() > FarmersDelightCatalog.MAX_RECIPES || ids.stream().distinct().count() != ids.size())
                throw new IllegalStateException("Invalid FarmersDelight recipe identities");
            ids.forEach(FarmersDelightCatalog::requireId);
            return ids;
        }, false, null);
    }

    @Override public Optional<Definition> inspect(Key key) {
        Objects.requireNonNull(key);
        FarmersDelightCatalog.Family family = family(key.group());
        return read(catalog -> catalog.inspect(family, key.id()).map(value -> {
            if (!key.id().equals(value.id()) || family != value.family())
                throw new IllegalStateException("FarmersDelight recipe identity changed");
            var fields = new LinkedHashMap<String, Object>();
            fields.put("ingredients", value.ingredients());
            fields.put("tools", value.tools());
            fields.put("container", item(value.container()));
            fields.put("results", value.results().stream().map(FarmersDelightCulinaryCatalog::item).toList());
            fields.put("cookTimeTicks", value.cookTimeTicks());
            fields.put("experience", value.experience());
            fields.put("category", value.category());
            return new Definition(key, fields);
        }), false, null);
    }

    private static Map<String, Object> item(FarmersDelightCatalog.Item item) {
        if (item == null) return null;
        return Map.of("id", item.id(), "material", item.material(), "amount", item.amount());
    }

    private static Group group(FarmersDelightCatalog.Family family) {
        return new Group(SOURCE.id(), family.name(), family.name());
    }

    private static FarmersDelightCatalog.Family family(Group group) {
        Objects.requireNonNull(group);
        requireSource(group.sourceId());
        var family = FarmersDelightCatalog.Family.valueOf(group.family());
        if (!group.equals(group(family))) throw new IllegalArgumentException("Unsupported FarmersDelight group");
        return family;
    }

    private static void requireSource(String sourceId) {
        if (!SOURCE.id().equals(sourceId)) throw new IllegalArgumentException("Unknown culinary source");
    }

    @Override public synchronized void close() {
        closed = true;
        if (current != null) current.active = false;
    }
}
