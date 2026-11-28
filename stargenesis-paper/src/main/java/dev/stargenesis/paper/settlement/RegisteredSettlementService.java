package dev.stargenesis.paper.settlement;

import org.bukkit.Server;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;

import java.util.Objects;
import java.util.function.Function;

/** Lazy per-request service pin. Observed withdrawal/replacement irrevocably retires this handle. */
final class RegisteredSettlementService<T> {
    private final Plugin host;
    private final Server server;
    private final String name;
    private final Class<T> type;
    private RegisteredServiceProvider<T> selected;
    private boolean withdrawn;

    RegisteredSettlementService(Plugin host, String name, Class<T> type) {
        this.host = Objects.requireNonNull(host);
        server = Objects.requireNonNull(host.getServer());
        this.name = Objects.requireNonNull(name);
        this.type = Objects.requireNonNull(type);
    }

    private void requireCurrent() {
        if (withdrawn) throw new IllegalStateException("Settlement service registration was withdrawn");
        try {
            requireHost();
            RegisteredServiceProvider<T> found = null;
            for (var candidate : server.getServicesManager().getRegistrations(type)) {
                if (!name.equals(candidate.getPlugin().getName())) continue;
                if (found != null) throw new IllegalStateException("Settlement service registration is ambiguous");
                found = candidate;
            }
            if (found == null || found.getPlugin() == host || !found.getPlugin().isEnabled())
                throw new IllegalStateException("Settlement service is unavailable");
            requireHost();
            if (selected == null) selected = found;
            if (selected != found) throw new IllegalStateException("Settlement service registration changed");
        } catch (RuntimeException | Error failure) {
            withdrawn = true;
            throw failure;
        }
    }

    private void requireHost() {
        if (!host.isEnabled() || host.getServer() != server)
            throw new IllegalStateException("Settlement execution host is unavailable");
    }

    <R> R call(Function<T, R> action) {
        requireCurrent();
        try { return action.apply(selected.getProvider()); }
        finally { requireCurrent(); }
    }
}
