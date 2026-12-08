package dev.stargenesis.craftengine;

import dev.stargenesis.integrations.InstalledPlugin;
import dev.stargenesis.integrations.ItemCatalog;
import dev.stargenesis.paper.integration.ItemStackBridge;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

public final class CraftEngineBridgePlugin extends JavaPlugin implements Listener {
    private CraftEngineBridge bridge;
    private boolean servicesPending, listenersPending;
    private boolean supportedServer() {
        return "Paper".equals(getServer().getName()) && "1.21.11".equals(getServer().getMinecraftVersion());
    }
    @Override public void onEnable() {
        try {
            if ((bridge != null || servicesPending || listenersPending) && !shutdown())
                throw new IllegalStateException("Previous item bridge cleanup is incomplete");
            if (!supportedServer()) throw new IllegalStateException("Item bridge requires Paper 1.21.11; Folia is not verified.");
            bridge = new CraftEngineBridge(Bukkit::isPrimaryThread, this::supportedServer, () -> {
                var plugin = getServer().getPluginManager().getPlugin("CraftEngine");
                return plugin == null ? null : new InstalledPlugin(plugin.getName(), plugin.getPluginMeta().getVersion(), plugin.isEnabled());
            }, CraftEngineAccess::current, () -> Bukkit.getUnsafe().getDataVersion());
            listenersPending = true;
            getServer().getPluginManager().registerEvents(this, this);
            servicesPending = true;
            getServer().getServicesManager().register(ItemCatalog.class, bridge, this, ServicePriority.Normal);
            getServer().getServicesManager().register(ItemStackBridge.class, bridge, this, ServicePriority.Normal);
            getLogger().info("Item bridge registered; requests wait for fully loaded resources and use detached stacks.");
        } catch (RuntimeException | LinkageError failure) {
            getLogger().log(java.util.logging.Level.SEVERE, "Item bridge startup rejected", failure);
            shutdown(); disable();
        }
    }
    @EventHandler public void onProviderDisabled(PluginDisableEvent event) {
        String name = event.getPlugin().getName();
        if (name.equals("CraftEngine") || name.equals("StarGenesis")) disable();
    }
    private void disable() {
        try { getServer().getPluginManager().disablePlugin(this); }
        catch (RuntimeException | LinkageError failure) { getLogger().log(java.util.logging.Level.SEVERE, "Item bridge platform disable failed", failure); }
        finally {
            if (isEnabled()) {
                try { shutdown(); }
                catch (RuntimeException | LinkageError failure) { getLogger().log(java.util.logging.Level.SEVERE, "Item bridge fallback cleanup failed", failure); }
                finally { setEnabled(false); }
            }
        }
    }
    @Override public void onDisable() { shutdown(); }
    private boolean shutdown() {
        boolean clean = true;
        try { if (bridge != null) { bridge.close(); bridge = null; } }
        catch (RuntimeException | LinkageError failure) {
            clean = false; getLogger().log(java.util.logging.Level.SEVERE, "Item bridge cleanup failed; retained for retry", failure);
        }
        try {
            if (servicesPending) {
                getServer().getServicesManager().unregisterAll(this);
                servicesPending = false;
            }
        } catch (RuntimeException | LinkageError failure) {
            clean = false; getLogger().log(java.util.logging.Level.SEVERE, "Item bridge unregistration failed; retained for retry", failure);
        }
        try {
            if (listenersPending) { org.bukkit.event.HandlerList.unregisterAll((org.bukkit.plugin.Plugin) this); listenersPending = false; }
        } catch (RuntimeException | LinkageError failure) {
            clean = false; getLogger().log(java.util.logging.Level.SEVERE, "Item bridge listener cleanup failed; retained for retry", failure);
        }
        return clean;
    }
}
