package dev.stargenesis.helstera;

import dev.helstera.api.HelsteraApi;
import dev.stargenesis.integrations.InstalledPlugin;
import dev.stargenesis.integrations.ModelCatalog;
import dev.stargenesis.integrations.EntityProjection;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabCompleter;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Optional;

/** Separate optional artifact. The base plugin never resolves a Helstera class. */
public final class HelsteraCatalogPlugin extends JavaPlugin implements Listener {
    private HelsteraModelCatalog catalog;
    private HelsteraProjectionController projections;
    private HelsteraProjection projectionService;
    private boolean projectionRegistrationPending;
    private boolean projectionClosed;
    private boolean servicesPending, listenersPending;
    private PluginCommand unavailableCommand;
    private CommandExecutor unavailableExecutor;
    private TabCompleter unavailableTabCompleter;

    @Override public void onEnable() {
        try {
            if ((catalog != null || projections != null || projectionService != null || servicesPending || listenersPending
                    || unavailableCommand != null) && !shutdown())
                throw new IllegalStateException("Previous model bridge cleanup is incomplete");
            if (!supportedServer()) throw new IllegalStateException("Model bridge requires Paper 1.21.11; Folia is unsupported.");
            catalog = new HelsteraModelCatalog(Bukkit::isPrimaryThread, this::supportedServer, () -> {
                var plugin = getServer().getPluginManager().getPlugin("helsteraMobs");
                return plugin == null ? null : new InstalledPlugin(plugin.getName(),
                        plugin.getPluginMeta().getVersion(), plugin.isEnabled());
            }, () -> HelsteraApi.isAvailable() ? Optional.of(HelsteraApi.get()) : Optional.empty());
            listenersPending = true;
            getServer().getPluginManager().registerEvents(this, this);
            servicesPending = true;
            getServer().getServicesManager().register(ModelCatalog.class, catalog, this, ServicePriority.Normal);
            unavailableCommand();
            try {
                if (HelsteraApi.isAvailable() && HelsteraApi.get().getInstanceManager().supportsOwnedVisualCleanup()) {
                    projectionService = new HelsteraProjection(Bukkit::isPrimaryThread, catalog,
                            () -> HelsteraApi.isAvailable() ? Optional.of(HelsteraApi.get()) : Optional.empty(), Bukkit::getWorld);
                    projectionClosed = false;
                    projections = new HelsteraProjectionController(this, projectionService);
                    projections.start();
                    projectionRegistrationPending = true;
                    getServer().getServicesManager().register(EntityProjection.class, projectionService, this, ServicePriority.Normal);
                    getLogger().info("Registered bounded passive model projection; behavior registration remains inactive.");
                } else getLogger().info("Model catalog registered; projection requires the owned-visual cleanup patch.");
            } catch (RuntimeException | LinkageError unavailable) {
                getLogger().log(java.util.logging.Level.WARNING, "Model catalog registered; projection unavailable", unavailable);
                if (!closeProjection()) throw new IllegalStateException("Projection startup failed and cleanup is incomplete", unavailable);
                unavailableCommand();
            }
        } catch (RuntimeException | LinkageError failure) {
            getLogger().log(java.util.logging.Level.SEVERE, "Model bridge startup rejected", failure);
            shutdown(); disable();
        }
    }

    private boolean supportedServer() {
        return "Paper".equals(getServer().getName()) && "1.21.11".equals(getServer().getMinecraftVersion());
    }

    private void unavailableCommand() {
        var command = java.util.Objects.requireNonNull(getCommand("genesisprojection"), "Missing genesisprojection command");
        if (!clearUnavailableCommand()) throw new IllegalStateException("Previous unavailable projection command cleanup is incomplete");
        unavailableCommand = command;
        unavailableExecutor = (sender, ignored, label, args) -> {
            if (isEnabled() && Bukkit.isPrimaryThread() && sender.hasPermission("stargenesis.projection"))
                sender.sendMessage("模型预览不可用：需要经过验证的 Helstera 清理能力。");
            return true;
        };
        unavailableTabCompleter = (sender, ignored, label, args) -> java.util.List.of();
        command.setExecutor(unavailableExecutor);
        command.setTabCompleter(unavailableTabCompleter);
    }

    @EventHandler public void onProviderDisabled(PluginDisableEvent event) {
        if (event.getPlugin().getName().equals("helsteraMobs") || event.getPlugin().getName().equals("StarGenesis"))
            disable();
    }
    private void disable() {
        try { getServer().getPluginManager().disablePlugin(this); }
        catch (RuntimeException | LinkageError failure) { getLogger().log(java.util.logging.Level.SEVERE, "Model bridge platform disable failed", failure); }
        finally {
            if (isEnabled()) {
                try { shutdown(); }
                catch (RuntimeException | LinkageError failure) { getLogger().log(java.util.logging.Level.SEVERE, "Model bridge fallback cleanup failed", failure); }
                finally { setEnabled(false); }
            }
        }
    }
    @Override public void onDisable() { shutdown(); }
    private boolean shutdown() {
        boolean clean = closeProjection();
        try { if (catalog != null) { catalog.close(); catalog = null; } }
        catch (RuntimeException | LinkageError failure) {
            clean = false; getLogger().log(java.util.logging.Level.SEVERE, "Model catalog cleanup failed; retained for retry", failure);
        }
        try {
            if (servicesPending) {
                getServer().getServicesManager().unregisterAll(this); servicesPending = false;
                projectionRegistrationPending = false;
            }
        } catch (RuntimeException | LinkageError failure) {
            clean = false; getLogger().log(java.util.logging.Level.SEVERE, "Model bridge unregistration failed; retained for retry", failure);
        }
        try {
            if (listenersPending) { org.bukkit.event.HandlerList.unregisterAll((org.bukkit.plugin.Plugin) this); listenersPending = false; }
        } catch (RuntimeException | LinkageError failure) {
            clean = false; getLogger().log(java.util.logging.Level.SEVERE, "Model bridge listener cleanup failed; retained for retry", failure);
        }
        if (!clearUnavailableCommand()) clean = false;
        if (projectionClosed && projections == null && !projectionRegistrationPending) projectionService = null;
        return clean;
    }

    private boolean clearUnavailableCommand() {
        if (unavailableCommand == null) return true;
        boolean clean = true;
        try {
            if (unavailableExecutor != null && unavailableCommand.getExecutor() == unavailableExecutor)
                unavailableCommand.setExecutor(null);
            unavailableExecutor = null;
        } catch (RuntimeException | LinkageError failure) {
            clean = false; getLogger().log(java.util.logging.Level.SEVERE, "Unavailable projection command cleanup failed; retained for retry", failure);
        }
        try {
            if (unavailableTabCompleter != null && unavailableCommand.getTabCompleter() == unavailableTabCompleter)
                unavailableCommand.setTabCompleter(null);
            unavailableTabCompleter = null;
        } catch (RuntimeException | LinkageError failure) {
            clean = false; getLogger().log(java.util.logging.Level.SEVERE, "Unavailable projection completer cleanup failed; retained for retry", failure);
        }
        if (unavailableExecutor == null && unavailableTabCompleter == null) unavailableCommand = null;
        return clean;
    }

    private boolean closeProjection() {
        boolean clean = true;
        try {
            if (projections != null) { projections.close(); projections = null; projectionClosed = true; }
            else if (projectionService != null && !projectionClosed) { projectionService.close(); projectionClosed = true; }
        }
        catch (RuntimeException | LinkageError failure) {
            clean = false; getLogger().log(java.util.logging.Level.SEVERE, "Projection cleanup failed; retained for retry", failure);
        }
        try {
            if (projectionRegistrationPending) {
                getServer().getServicesManager().unregister(EntityProjection.class, projectionService);
                projectionRegistrationPending = false;
            }
        } catch (RuntimeException | LinkageError failure) {
            clean = false; getLogger().log(java.util.logging.Level.SEVERE, "Projection unregistration failed; retained for retry", failure);
        }
        if (projectionClosed && projections == null && !projectionRegistrationPending) projectionService = null;
        return clean;
    }
}
