package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.IdempotentSettlementPort;
import dev.stargenesis.integrations.SettlementOperation;
import org.bukkit.Server;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;

import java.util.Objects;

/** One worker request pins one exact registration; an offline historical retry never resolves it. */
final class RegisteredSettlementReviewPort implements IdempotentSettlementPort {
    private final Plugin host;
    private final Server server;
    private final String providerName;
    private RegisteredServiceProvider<IdempotentSettlementPort> selected;
    private boolean withdrawn;

    RegisteredSettlementReviewPort(Plugin host, String providerName) {
        this.host = Objects.requireNonNull(host);
        server = Objects.requireNonNull(host.getServer());
        this.providerName = Objects.requireNonNull(providerName);
    }

    private RegisteredServiceProvider<IdempotentSettlementPort> current() {
        requireHost();
        RegisteredServiceProvider<IdempotentSettlementPort> found = null;
        for (var registration : server.getServicesManager().getRegistrations(IdempotentSettlementPort.class)) {
            if (!providerName.equals(registration.getPlugin().getName())) continue;
            if (found != null) throw new IllegalStateException("Settlement review provider registration is ambiguous");
            found = registration;
        }
        if (found == null || found.getPlugin() == host || !found.getPlugin().isEnabled())
            throw new IllegalStateException("Settlement review provider is unavailable");
        requireHost();
        return found;
    }

    private void requireHost() {
        if (!host.isEnabled() || host.getServer() != server)
            throw new IllegalStateException("Settlement review host is unavailable");
    }

    private void requireCurrent() {
        if (withdrawn) throw new IllegalStateException("Settlement review provider registration was withdrawn");
        try {
            if (selected == null || current() != selected)
                throw new IllegalStateException("Settlement review provider registration changed");
        } catch (RuntimeException | LinkageError unavailable) {
            withdrawn = true;
            throw unavailable;
        }
    }

    @Override public Capability capability() { return recoveryDescriptor().capability(); }

    @Override public RecoveryDescriptor recoveryDescriptor() {
        if (selected == null) selected = current();
        requireCurrent();
        try { return selected.getProvider().recoveryDescriptor(); }
        finally { requireCurrent(); }
    }

    @Override public Observation inspect(SettlementOperation operation) {
        requireCurrent();
        try { return selected.getProvider().inspect(operation); }
        finally { requireCurrent(); }
    }

    @Override public Outcome apply(SettlementOperation operation) {
        throw new UnsupportedOperationException("Settlement review cannot apply external assets");
    }
}
