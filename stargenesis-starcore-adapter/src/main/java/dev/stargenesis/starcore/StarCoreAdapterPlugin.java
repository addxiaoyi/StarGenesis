package dev.stargenesis.starcore;

import dev.starcore.starcore.StarCorePlugin;
import dev.starcore.starcore.module.resource.NationResourceTransferService;
import dev.stargenesis.integrations.IntegrationExtension;
import java.util.Set;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

public final class StarCoreAdapterPlugin extends JavaPlugin {
    @Override
    public void onEnable() {
        saveDefaultConfig();
        try {
            Plugin installed = getServer().getPluginManager().getPlugin("StarCore");
            if (!(installed instanceof StarCorePlugin starCore))
                throw new IllegalStateException("The supported StarCore plugin is required");
            String authorityDomainId = getConfig().getString("authority-domain-id", "");
            if (authorityDomainId.isBlank()) {
                String current = starCore.context().serviceRegistry()
                        .require(NationResourceTransferService.class).authorityId();
                getLogger().info("StarCore resource authority ID: " + current
                        + ". Set authority-domain-id to register the settlement extensions.");
                return;
            }
            Set<String> allowedResources = Set.copyOf(getConfig().getStringList("allowed-resources"));
            if (allowedResources.isEmpty() || !NationResourceTransferService.RESOURCE_IDS.containsAll(allowedResources))
                throw new IllegalArgumentException("allowed-resources must select StarCore national resource IDs");
            StarCoreResourceGateway gateway = new StarCoreResourceGateway(this, starCore,
                    authorityDomainId, allowedResources);
            var services = getServer().getServicesManager();
            services.register(IntegrationExtension.class,
                    StarCoreSettlementExtension.observer(this, gateway), this, ServicePriority.Normal);
            services.register(IntegrationExtension.class,
                    StarCoreSettlementExtension.executor(this, gateway), this, ServicePriority.Normal);
            getLogger().info("Registered independent StarCore settlement.observe and settlement.execute extensions.");
        } catch (RuntimeException | LinkageError failure) {
            getLogger().severe("StarCore settlement adapter initialization failed: " + failure.getMessage());
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    @Override
    public void onDisable() {
        getServer().getServicesManager().unregisterAll(this);
    }
}
