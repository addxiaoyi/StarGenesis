package dev.stargenesis.fixture;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Method;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/** Test-only trusted plugin. Never install on a live server. */
public final class ArenaInputFixture extends JavaPlugin {
    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof ConsoleCommandSender) || args.length != 4) return false;
        UUID room = UUID.fromString(args[0]), actor = UUID.fromString(args[1]), other = UUID.fromString(args[2]);
        long tick = Long.parseLong(args[3]);
        getServer().getGlobalRegionScheduler().execute(this, () -> {
            try {
                var genesis = getServer().getPluginManager().getPlugin("StarGenesis");
                var field = genesis.getClass().getDeclaredField("arenaMatches");
                field.setAccessible(true);
                Object service = field.get(genesis);
                var status = method(service.getClass(), "status", UUID.class, UUID.class, Consumer.class);
                // Local operations enqueue for a later global tick: all four permits stay held here.
                for (int i = 0; i < 4; i++) status.invoke(service, room, actor, output(sender, "accepted-" + i));
                var action = Class.forName("dev.stargenesis.sim.ArenaMatchWorld$Action", true, genesis.getClass().getClassLoader());
                var act = method(service.getClass(), "act", UUID.class, UUID.class, long.class, action, Consumer.class);
                act.invoke(service, room, actor, tick, action.getField("WAIT").get(null), output(sender, "blocked-local-action"));
                var grammar = Class.forName("dev.stargenesis.paper.ArenaRelayCommand", true, genesis.getClass().getClassLoader());
                Object relayed = method(grammar, "parse", List.class).invoke(null, List.of("act", room.toString(), Long.toString(tick), "wait"));
                method(service.getClass(), "executeRelayed", UUID.class, grammar, long.class, Consumer.class)
                        .invoke(service, actor, relayed, System.currentTimeMillis() + 30_000, output(sender, "blocked-peer-action"));
                status.invoke(service, room, other, output(sender, "other-player"));
                status.invoke(service, UUID.randomUUID(), other, output(sender, "invalid-room"));
            } catch (Exception failure) {
                sender.sendMessage("SGINPUT ERROR " + failure);
                getLogger().log(java.util.logging.Level.SEVERE, "Arena input fixture failed", failure);
            }
        });
        return true;
    }

    private static Method method(Class<?> type, String name, Class<?>... parameters) throws Exception {
        Method method = type.getDeclaredMethod(name, parameters);
        method.setAccessible(true);
        return method;
    }

    private static Consumer<String> output(CommandSender sender, String tag) {
        return response -> sender.sendMessage("SGINPUT " + tag + " | " + (response == null ? "RETRY" : response));
    }
}
