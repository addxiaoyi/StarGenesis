package dev.stargenesis.fixture;

import dev.stargenesis.integrations.AdapterVerification;
import dev.stargenesis.integrations.InstalledPlugin;
import dev.stargenesis.integrations.IntegrationAdapter;
import dev.stargenesis.integrations.IntegrationExtension;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Set;

/** Synthetic read-only SDK fixture. Never install this diagnostic plugin on a live server. */
public final class FixtureProvider extends JavaPlugin {
    private int created;
    private int verified;
    private int closed;
    private String mode;

    @Override
    public void onEnable() {
        mode = getConfig().getString("mode", "normal");
        if (!mode.equals("late-register")) register();
        if (mode.equals("duplicate")) register();
        getLogger().info("SGSDK ENABLE mode=" + mode);
    }

    private void register() {
        getServer().getServicesManager().register(IntegrationExtension.class, new Provider(), this, ServicePriority.Normal);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof ConsoleCommandSender)) return false;
        if (args.length == 1 && args[0].equals("stats")) {
            sender.sendMessage("SGSDK STATS created=" + created + " verified=" + verified + " closed=" + closed);
            return true;
        }
        if (args.length == 1 && args[0].equals("disable")) {
            getServer().getGlobalRegionScheduler().execute(this, () ->
                    getServer().getPluginManager().disablePlugin(this));
            return true;
        }
        if (args.length == 1 && args[0].equals("sync")) {
            getServer().getGlobalRegionScheduler().runDelayed(this,
                    task -> sender.sendMessage("SGSDK SYNC"), 2);
            return true;
        }
        if (args.length == 1 && Set.of("register", "unregister", "replace", "overflow").contains(args[0])) {
            String operation = args[0];
            getServer().getGlobalRegionScheduler().execute(this, () -> {
                if (operation.equals("unregister") || operation.equals("replace"))
                    getServer().getServicesManager().unregisterAll(this);
                if (operation.equals("register") || operation.equals("replace")) register();
                if (operation.equals("overflow")) for (int i = 0; i < 128; i++) register();
                sender.sendMessage("SGSDK MUTATION " + operation);
            });
            return true;
        }
        return false;
    }

    @Override
    public void onDisable() {
        getLogger().info("SGSDK DISABLED created=" + created + " verified=" + verified + " closed=" + closed);
    }

    private final class Provider implements IntegrationExtension {
        @Override public String integrationId() { return mode.equals("wrong-id") ? "extension.other" : "extension.fixture"; }
        @Override public int apiVersion() { return mode.equals("wrong-api") ? API_VERSION + 1 : API_VERSION; }
        @Override public IntegrationAdapter adapter() {
            created++;
            getLogger().info("SGSDK CREATE " + created);
            if (mode.equals("throw-adapter")) throw new IllegalStateException("synthetic adapter construction failure");
            return new IntegrationAdapter() {
                @Override public AdapterVerification verify(InstalledPlugin plugin) {
                    verified++;
                    getLogger().info("SGSDK VERIFY " + verified);
                    if (mode.equals("throw-verify")) throw new IllegalStateException("synthetic verification failure");
                    return new AdapterVerification(true, true, mode.equals("overclaim")
                            ? Set.of("fixture.read", "fixture.write") : Set.of("fixture.read"), "synthetic-sdk-runtime-probe");
                }
                @Override public void close() {
                    closed++;
                    getLogger().info("SGSDK CLOSE " + closed);
                    if (mode.startsWith("throw-close")) throw new IllegalStateException("synthetic cleanup failure");
                }
            };
        }
    }
}
