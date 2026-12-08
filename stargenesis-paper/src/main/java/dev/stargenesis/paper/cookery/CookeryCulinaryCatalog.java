package dev.stargenesis.paper.cookery;

import dev.stargenesis.integrations.CulinaryCatalog;
import org.bukkit.plugin.Plugin;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/** Trusted Paper service; player-facing consumers must enforce their own authorization. */
public final class CookeryCulinaryCatalog implements CulinaryCatalog, AutoCloseable {
    public static final Source SOURCE = new Source("cookery.official", ReflectiveCookeryUpstream.SOURCE_REVISION,
            Consistency.LEASED_GENERATION);
    static final Source SOURCE_140 = new Source("cookery.official", ReflectiveCookeryUpstream.SOURCE_140_REVISION,
            Consistency.LEASED_GENERATION);
    private final Plugin host;
    private Invocation current;
    private volatile boolean closed;

    private static final class Invocation { private volatile boolean active = true; }

    public CookeryCulinaryCatalog(Plugin host) { this.host = Objects.requireNonNull(host); }

    private synchronized Invocation begin() {
        if (closed) throw new IllegalStateException("Cookery culinary catalog is closed");
        if (current != null) {
            current.active = false;
            throw new IllegalStateException("Reentrant Cookery culinary access is forbidden");
        }
        current = new Invocation();
        return current;
    }

    private synchronized void end(Invocation invocation) {
        invocation.active = false;
        if (current == invocation) current = null;
    }

    private <T> Optional<T> read(boolean optional, Function<ReflectiveCookeryUpstream, T> operation) {
        Invocation invocation = begin();
        try {
            var access = CookeryCommandAccess.trusted(host, () -> !closed && invocation.active);
            try {
                var bridge = ReflectiveCookeryUpstream.discover(access);
                if (bridge == null) {
                    if (!access.allowed()) throw new IllegalStateException("Cookery trusted read context changed");
                    if (optional) return Optional.empty();
                    throw new IllegalStateException("Official Cookery is not installed");
                }
                T result = Objects.requireNonNull(operation.apply(bridge), "Cookery metadata result");
                if (!access.validate(bridge::requireCurrent))
                    throw new IllegalStateException("Cookery trusted read context changed before delivery");
                return Optional.of(result);
            } catch (RuntimeException | LinkageError unavailable) {
                if (!access.allowed()) throw new IllegalStateException("Cookery trusted read context changed", unavailable);
                if (optional) return Optional.empty();
                throw unavailable;
            }
        } finally { end(invocation); }
    }

    @Override public List<Source> sources() {
        return read(true, bridge -> bridge.metadataSummary(bridge.source()).source()).map(List::of).orElseGet(List::of);
    }

    @Override public Summary summary(String sourceId) {
        requireSource(sourceId);
        return read(false, bridge -> bridge.metadataSummary(bridge.source())).orElseThrow();
    }

    @Override public List<String> list(Group group) {
        requireGroup(group);
        return read(false, bridge -> bridge.ids(group.appliance(), group.family())).orElseThrow();
    }

    @Override public Optional<Definition> inspect(Key key) {
        Objects.requireNonNull(key, "key");
        requireGroup(key.group());
        CookeryUpstreamController.requireId(key.id());
        return read(false, bridge -> bridge.metadataDefinition(key)).orElseThrow();
    }

    private static void requireSource(String sourceId) {
        if (!SOURCE.id().equals(sourceId)) throw new IllegalArgumentException("Unknown official Cookery source");
    }

    private static void requireGroup(Group group) {
        Objects.requireNonNull(group, "group");
        requireSource(group.sourceId());
        if (!ReflectiveCookeryUpstream.supports(group.appliance(), group.family()))
            throw new IllegalArgumentException("Unsupported official Cookery group");
    }

    @Override public synchronized void close() {
        closed = true;
        if (current != null) current.active = false;
    }
}
