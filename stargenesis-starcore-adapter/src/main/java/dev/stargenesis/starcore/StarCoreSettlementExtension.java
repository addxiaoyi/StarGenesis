package dev.stargenesis.starcore;

import dev.stargenesis.integrations.AdapterVerification;
import dev.stargenesis.integrations.InstalledPlugin;
import dev.stargenesis.integrations.IntegrationAdapter;
import dev.stargenesis.integrations.SettlementExecutionExtension;
import dev.stargenesis.integrations.SettlementExecutionGateway;
import dev.stargenesis.integrations.SettlementObserver;
import dev.stargenesis.integrations.SettlementRecoveryExtension;
import java.util.Set;

class StarCoreSettlementExtension implements SettlementRecoveryExtension {
    static final String OBSERVER_ID = "extension.starcore-nation-resource.observe";
    static final String EXECUTOR_ID = "extension.starcore-nation-resource.execute";

    private final StarCoreAdapterPlugin plugin;
    private final StarCoreResourceGateway gateway;
    private final String id;
    private final String capability;

    private StarCoreSettlementExtension(StarCoreAdapterPlugin plugin, StarCoreResourceGateway gateway,
                                       String id, String capability) {
        this.plugin = plugin;
        this.gateway = gateway;
        this.id = id;
        this.capability = capability;
    }

    static SettlementRecoveryExtension observer(StarCoreAdapterPlugin plugin, StarCoreResourceGateway gateway) {
        return new StarCoreSettlementExtension(plugin, gateway, OBSERVER_ID, "settlement.observe");
    }

    static SettlementExecutionExtension executor(StarCoreAdapterPlugin plugin, StarCoreResourceGateway gateway) {
        return new ExecutionExtension(plugin, gateway);
    }

    @Override public String integrationId() { return id; }
    @Override public int apiVersion() { return API_VERSION; }
    @Override public SettlementObserver settlementObserver() { return gateway; }

    @Override
    public IntegrationAdapter adapter() {
        return this::verify;
    }

    private AdapterVerification verify(InstalledPlugin installed) {
        if (!plugin.isEnabled() || !installed.enabled() || !plugin.getName().equals(installed.name())
                || !plugin.getPluginMeta().getVersion().equals(installed.version())
                || plugin.getServer().getPluginManager().getPlugin(plugin.getName()) != plugin)
            throw new IllegalStateException("The current StarCore adapter plugin instance is required");
        gateway.verifyBinding();
        return new AdapterVerification(true, true, Set.of(capability), "starcore-native-v1/current-runtime-binding");
    }

    private static final class ExecutionExtension extends StarCoreSettlementExtension
            implements SettlementExecutionExtension {
        private final StarCoreResourceGateway gateway;

        private ExecutionExtension(StarCoreAdapterPlugin plugin, StarCoreResourceGateway gateway) {
            super(plugin, gateway, EXECUTOR_ID, "settlement.execute");
            this.gateway = gateway;
        }

        @Override public SettlementExecutionGateway settlementGateway() { return gateway; }
    }
}
