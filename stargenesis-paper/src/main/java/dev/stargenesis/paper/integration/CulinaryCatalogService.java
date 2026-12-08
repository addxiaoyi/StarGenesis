package dev.stargenesis.paper.integration;

import dev.stargenesis.integrations.CulinaryCatalog;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Routes explicit provider-qualified reads without taking ownership of providers. */
public final class CulinaryCatalogService implements CulinaryCatalog, AutoCloseable {
    private final Map<String, CulinaryCatalog> providers;
    private Invocation current;
    private boolean closed;

    private static final class Invocation { private boolean active = true; }

    public CulinaryCatalogService(Map<String, CulinaryCatalog> providers) {
        if (providers.isEmpty() || providers.size() > MAX_GROUPS)
            throw new IllegalArgumentException("Invalid culinary provider count");
        var copied = new LinkedHashMap<String, CulinaryCatalog>();
        providers.forEach((id, provider) -> {
            new Group(id, "POT", "ACCURATE");
            copied.put(id, Objects.requireNonNull(provider));
        });
        this.providers = java.util.Collections.unmodifiableMap(copied);
    }

    private Invocation begin() {
        if (closed) throw new IllegalStateException("Culinary service is closed");
        if (current != null) {
            current.active = false;
            throw new IllegalStateException("Reentrant culinary service call");
        }
        current = new Invocation();
        return current;
    }

    private void requireCurrent(Invocation invocation) {
        if (closed || current != invocation || !invocation.active)
            throw new IllegalStateException("Culinary service call was invalidated");
    }

    private <T> T read(java.util.function.Supplier<T> operation) {
        Invocation invocation = begin();
        try {
            T value = operation.get();
            requireCurrent(invocation);
            return value;
        } finally {
            invocation.active = false;
            if (current == invocation) current = null;
        }
    }

    private CulinaryCatalog provider(String sourceId) {
        var provider = providers.get(sourceId);
        if (provider == null) throw new IllegalArgumentException("Unknown culinary source");
        return provider;
    }

    @Override public synchronized List<Source> sources() {
        return read(() -> {
            var sources = new ArrayList<Source>();
            providers.forEach((id, provider) -> {
                requireCurrent(current);
                List<Source> supplied = Objects.requireNonNull(provider.sources());
                if (supplied.size() > 1) throw new IllegalStateException("Culinary provider returned too many sources");
                List<Source> available = List.copyOf(supplied);
                if (available.size() > 1 || available.stream().anyMatch(source -> !id.equals(source.id())))
                    throw new IllegalStateException("Culinary provider returned a different source");
                sources.addAll(available);
            });
            return List.copyOf(sources);
        });
    }

    @Override public synchronized Summary summary(String sourceId) {
        return read(() -> {
            Summary summary = Objects.requireNonNull(provider(sourceId).summary(sourceId));
            if (!sourceId.equals(summary.source().id())) throw new IllegalStateException("Culinary summary source changed");
            return summary;
        });
    }

    @Override public synchronized List<String> list(Group group) {
        Objects.requireNonNull(group);
        return read(() -> {
            List<String> supplied = Objects.requireNonNull(provider(group.sourceId()).list(group));
            if (supplied.size() > MAX_RECIPES) throw new IllegalStateException("Culinary recipe budget exceeded");
            List<String> ids = List.copyOf(supplied);
            if (ids.size() > MAX_RECIPES || ids.stream().distinct().count() != ids.size())
                throw new IllegalStateException("Invalid culinary recipe identities");
            ids.forEach(id -> new Key(group, id));
            return ids;
        });
    }

    @Override public synchronized Optional<Definition> inspect(Key key) {
        Objects.requireNonNull(key);
        return read(() -> Objects.requireNonNull(provider(key.group().sourceId()).inspect(key)).map(definition -> {
            if (!key.equals(definition.key())) throw new IllegalStateException("Culinary definition identity changed");
            return definition;
        }));
    }

    @Override public synchronized void close() {
        closed = true;
        if (current != null) current.active = false;
    }
}
