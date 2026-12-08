package net.momirealms.craftengine.bukkit.plugin;

import net.momirealms.craftengine.core.plugin.ResourceOperationCoordinator;
import org.bukkit.plugin.java.JavaPlugin;

public final class BukkitCraftEngine {
    public static BukkitCraftEngine current;
    public boolean fullyLoaded = true;
    public boolean enabling;
    public boolean reloading;
    public boolean stopping;
    public boolean disabled;
    public ResourceOperationCoordinator coordinator = new ResourceOperationCoordinator();
    private final JavaPlugin plugin;

    public BukkitCraftEngine(JavaPlugin plugin) { this.plugin = plugin; }
    public static BukkitCraftEngine instance() { return current; }
    public JavaPlugin javaPlugin() { return plugin; }
    public boolean isFullyLoaded() { return fullyLoaded; }
    public boolean isEnabling() { return enabling; }
    public boolean isReloading() { return reloading; }
    public boolean isStopping() { return stopping; }
    public boolean isDisabled() { return disabled; }
    public ResourceOperationCoordinator resourceOperations() { return coordinator; }
}
