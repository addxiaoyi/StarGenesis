package dev.stargenesis.paper;

import dev.stargenesis.api.sim.SimulationBudget;
import dev.stargenesis.api.sim.SimulationWorld;
import dev.stargenesis.integrations.IntegrationStatus;
import dev.stargenesis.paper.settlement.SettlementDiagnosticsController;
import dev.stargenesis.paper.settlement.SettlementExecutionController;
import dev.stargenesis.paper.settlement.SettlementMigrationController;
import dev.stargenesis.paper.settlement.SettlementReviewController;
import dev.stargenesis.paper.runtime.CommandText;
import dev.stargenesis.paper.textfx.TextEffectsController.NotificationResult;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;

/** Root command routes shared by the plugin and direct host tests. */
final class GenesisCommands implements CommandExecutor, TabCompleter, AutoCloseable {
    interface Host {
        Plugin plugin();
        boolean handle(String route, CommandSender sender, String[] args);
        List<String> complete(String route, CommandSender sender, String[] args);
        String version();
        SimulationBudget budget();
        long stepDuration();
        boolean labAvailable();
        String labAvailabilityReason();
        boolean settlementEnabled();
        List<IntegrationStatus> statuses();
        List<IntegrationStatus> inspectCapabilities();
        List<String> radioProtocols();
        List<String> playerNames(Player viewer);
        default NotificationResult sendBrandLine(CommandSender sender, String text, BooleanSupplier authorized, BooleanSupplier active) {
            return NotificationResult.FALLBACK;
        }
    }
    private final Host host;
    private volatile boolean closed;
    GenesisCommands(Host host) { this.host = java.util.Objects.requireNonNull(host); }
    @Override public void close() { closed = true; }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (closed || !valid(args)) return true;
        String[] request = args.clone();
        String sub = request.length == 0 ? "help" : request[0].toLowerCase(Locale.ROOT);
        var access = GenesisCommandAccess.begin(host.plugin(), () -> !closed, sender, true, permissions(sender, sub, request));
        if (access == null) return true;
        try { return execute(sender, request, access); }
        catch (RuntimeException | LinkageError failure) {
            log(java.util.logging.Level.WARNING, "Root command failed", failure);
            access.send("命令未能完成；请稍后重试或联系管理员检查日志。");
            return true;
        }
    }

    private boolean execute(CommandSender sender, String[] args, GenesisCommandAccess access) {
        String sub = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("model")) return host.handle("model", sender, Arrays.copyOfRange(args, 1, args.length));
        if (sub.equals("item")) return host.handle("item", sender, Arrays.copyOfRange(args, 1, args.length));
        if (sub.equals("recipe")) return host.handle("recipe", sender, Arrays.copyOfRange(args, 1, args.length));
        if (sub.equals("cookery") || sub.equals("farmers") || sub.equals("culinary") || sub.equals("instrument") || sub.equals("textfx"))
            return host.handle(sub, sender, Arrays.copyOfRange(args, 1, args.length));
        if (sub.equals("settlement")) return host.handle("settlement", sender, Arrays.copyOfRange(args, 1, args.length));
        if (sub.equals("lab")) {
            if (!(sender instanceof Player player)) { access.send("StarGenesis lab requires a player; use /genesis status for server diagnostics."); return true; }
            return host.handle("lab", player, Arrays.copyOfRange(args, 1, args.length));
        }
        if (sub.equals("blueprint")) {
            if (!(sender instanceof Player player)) { access.send("StarGenesis blueprint editing requires an in-game player."); return true; }
            return host.handle("blueprint", player, Arrays.copyOfRange(args, 1, args.length));
        }
        if (sub.equals("program")) {
            if (!(sender instanceof Player player)) { access.send("StarGenesis program editing requires an in-game player."); return true; }
            return host.handle("program", player, Arrays.copyOfRange(args, 1, args.length));
        }
        if (sub.equals("radio")) {
            if (!(sender instanceof Player player)) { access.send("StarGenesis radio requires an in-game player."); return true; }
            return host.handle("radio", player, Arrays.copyOfRange(args, 1, args.length));
        }
        if (sub.equals("ecology")) {
            if (!(sender instanceof Player player)) { access.send("StarGenesis ecology requires an in-game player."); return true; }
            return host.handle("ecology", player, Arrays.copyOfRange(args, 1, args.length));
        }
        if (sub.equals("factory")) {
            if (!(sender instanceof Player player)) { access.send("StarGenesis factory requires an in-game player."); return true; }
            return host.handle("factory", player, Arrays.copyOfRange(args, 1, args.length));
        }
        if (sub.equals("arena")) {
            if (!(sender instanceof Player player)) { access.send("StarGenesis arena editing requires an in-game player."); return true; }
            return host.handle("arena", player, Arrays.copyOfRange(args, 1, args.length));
        }
        if (sub.equals("design")) {
            if (args.length > 1 && args[1].equalsIgnoreCase("publishers"))
                return host.handle("publishers", sender, Arrays.copyOfRange(args, 2, args.length));
            if (!(sender instanceof Player player)) { access.send("StarGenesis signed design import requires an in-game player."); return true; }
            return host.handle("design", player, Arrays.copyOfRange(args, 1, args.length));
        }
        if (sub.equals("status") && args.length == 1) {
            if (!sendBrandLine(sender, access, "StarGenesis " + access.read(host::version)
                    + " | foundation accepted; automated workflows available, human acceptance pending | engine=" + SimulationWorld.ENGINE_VERSION)) return true;
            access.send("Design schema=1 | simulation-worker=" + (access.read(host::labAvailable) ? "scheduled" : "inactive")
                    + " | real-settlement=" + (access.read(host::settlementEnabled) ? "configured" : "disabled") + " | integrations=" + access.read(host::statuses).size());
            access.send("P1 resource lab=" + access.read(host::labAvailabilityReason) + " | P2 blueprint editor=available | P3 typed program editor=available");
            access.send("P3 programs run in a replayable resource sandbox; Minecraft world mutations remain disabled.");
            access.send("P4 virtual radio=available | /genesis radio");
            access.send("P5 closed ecology=available | /genesis ecology dashboard");
            access.send("P6 four-seat simulated factory=available | /genesis factory dashboard");
            access.send("P7 licensed arena catalog=available | /genesis arena catalog");
            access.send("P8 simultaneous territory match=available | /genesis arena match matches");
            access.send("P9 durable saga contract=available, execution=" + (access.read(host::settlementEnabled) ? "configured" : "disabled") + " | /genesis settlement");
            access.send("P10 signed Ed25519 design import=available | /genesis design list");
        } else if (sub.equals("debug") && args.length == 2 && args[1].equalsIgnoreCase("capabilities")) {
            access.send("StarGenesis capabilities (current providers; installed != active):");
            access.read(host::inspectCapabilities).forEach(s -> access.send(s.toString()));
        } else if (sub.equals("debug") && args.length == 2 && args[1].equalsIgnoreCase("budgets")) {
            access.send("StarGenesis budgets: stepMillis=" + access.read(host::stepDuration) + " " + access.read(host::budget));
        } else {
            if (!sendBrandLine(sender, access, "StarGenesis - 玩家发明规则，世界检验发明。")) return true;
            access.send("/genesis status - current foundation and capability state");
            access.send("/genesis lab start [seed] [agents] | stop | replay | resume | status - virtual resource experiment");
            access.send("/genesis blueprint - create, edit, preview, undo, and save private virtual structures");
            access.send("/genesis program - edit and debug a private typed program in a virtual context");
            access.send("/genesis radio - install the virtual radio endpoint, send and receive protocol messages");
            access.send("/genesis ecology - program matter, advance a private closed ecosystem, inspect and replay it");
            access.send("/genesis factory - form a two-player organization, bid, place simulated orders, recover and replay");
            access.send("/genesis arena - create, license, submit for review, and play approved ArenaRulesets");
            access.send("/genesis design - install and inspect administrator-staged signed design packages");
            access.send("/genesis design publishers - operator-managed publisher trust roots and key rotation");
            access.send("/genesis model status | inspect <id> - optional read-only model catalog");
            access.send("/genesis item status | inspect <namespace:item> | held - optional item metadata and own held-state inspection");
            access.send("/genesis recipe status | list <appliance> <family> [page] | inspect <appliance> <family> <namespace:id> - recipe metadata");
            if (access.permits("stargenesis.cookery"))
                access.send("/genesis cookery - official Cookery recipe and ingredient extension metadata");
            if (access.permits("stargenesis.farmersdelight"))
                access.send("/genesis farmers - optional FarmersDelight recipe metadata");
            if (access.permits("stargenesis.culinary"))
                access.send("/genesis culinary - browse detached culinary metadata by provider and native group");
            if (access.permits("stargenesis.instruments"))
                access.send("/genesis instrument - control your own held QLInstruments score");
            if (access.permits("stargenesis.textfx"))
                access.send("/genesis textfx - inspect and preview optional text effects");
            if (access.permits(SettlementDiagnosticsController.PERMISSION))
                access.send("/genesis settlement status | inspect <saga-uuid> | reviews <saga-uuid> [page] | review <saga-uuid> <review-uuid> | migration <saga-uuid> - saved evidence");
            if (sender instanceof Player && access.permits(SettlementMigrationController.PERMISSION))
                access.send("/genesis settlement migration-status | migrate <saga-uuid> <migration-uuid> <revision> <source-sha256> <credits-authority> <credits-history> <item-authority> <item-history> <case> | migrate-result <receipt-uuid> | migrate-cancel <receipt-uuid>");
            if (sender instanceof Player && access.permits(SettlementExecutionController.PERMISSION))
                access.send("/genesis settlement execution-status | begin <saga-uuid> <seller-uuid> <credits> <item-id> <count> <expires-at> | advance <saga-uuid> <revision> | execute-result <receipt-uuid> | execute-cancel <receipt-uuid>");
            if (sender instanceof Player && access.permits(SettlementReviewController.PERMISSION))
                access.send("/genesis settlement review-status | reconcile <saga-uuid> <review-uuid> <revision> <logical-tick> <case> | reconcile-result <receipt-uuid>");
            access.send("/genesis debug capabilities | /genesis debug budgets - operator diagnostics");
            access.send("/genesis help - this help. Laboratory score cannot create real inventory or money.");
        }
        return true;
    }

    private boolean sendBrandLine(CommandSender sender, GenesisCommandAccess access, String line) {
        if (!access.allowed()) return false;
        String text = CommandText.plainLine(line);
        NotificationResult result;
        try {
            result = host.sendBrandLine(sender, text, access::allowed, access::current);
        } catch (RuntimeException | LinkageError unavailable) { access.cancel(); return false; }
        if (result == null || result == NotificationResult.CANCELLED) { access.cancel(); return false; }
        if (result == NotificationResult.FALLBACK) access.send(text);
        return access.current();
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (closed || !valid(args) || args.length == 0) return List.of();
        String[] request = args.clone();
        String[] permissionArgs = request.length == 2 && request[0].equalsIgnoreCase("design") ? new String[]{"design"} : request;
        var access = GenesisCommandAccess.begin(host.plugin(), () -> !closed, sender, false,
                request.length == 1 ? new String[0] : permissions(sender, request[0].toLowerCase(Locale.ROOT), permissionArgs));
        if (access == null) return List.of();
        if (request.length > 1 && !canUse(sender, access, request[0].toLowerCase(Locale.ROOT))) return List.of();
        try {
            List<String> options = access.read(() -> suggestions(sender, request, access));
            String prefix = request[request.length - 1].toLowerCase(Locale.ROOT);
            var filtered = options.stream().filter(java.util.Objects::nonNull)
                    .filter(value -> value.length() <= 256 && value.matches("[A-Za-z0-9_:./-]+"))
                    .filter(value -> value.toLowerCase(Locale.ROOT).startsWith(prefix))
                    .filter(value -> request.length != 1 || canUse(sender, access, value))
                    .filter(value -> !managedSuggestion(request, value) || access.permits(management(request)))
                    .filter(value -> request.length != 3 || !request[0].equalsIgnoreCase("arena") || !request[1].equalsIgnoreCase("review")
                            || value.equals("status") || access.permits("stargenesis.arena.review"))
                    .distinct().limit(128).toList();
            return access.allowed() ? filtered : List.of();
        } catch (RuntimeException | LinkageError failure) {
            log(java.util.logging.Level.FINE, "Root completion unavailable", failure);
            return List.of();
        }
    }

    private void log(java.util.logging.Level level, String message, Throwable failure) {
        try { host.plugin().getLogger().log(level, message, failure); }
        catch (RuntimeException | LinkageError unavailable) { }
    }

    private List<String> suggestions(CommandSender sender, String[] args, GenesisCommandAccess access) {
        if (args.length > 1 && List.of("cookery", "farmers", "culinary", "instrument", "textfx").contains(args[0].toLowerCase(Locale.ROOT)))
            return host.complete(args[0].toLowerCase(Locale.ROOT), sender, Arrays.copyOfRange(args, 1, args.length));
        if (args.length > 1 && args[0].equalsIgnoreCase("settlement"))
            return host.complete("settlement", sender, Arrays.copyOfRange(args, 1, args.length));
        if (args.length > 2 && args[0].equalsIgnoreCase("design") && args[1].equalsIgnoreCase("publishers"))
            return host.complete("publishers", sender, Arrays.copyOfRange(args, 2, args.length));
        if (args.length == 2 && args[0].equalsIgnoreCase("design")) {
            var options = new java.util.ArrayList<String>();
            if (sender instanceof Player && access.permits("stargenesis.import"))
                options.addAll(host.complete("design", sender, Arrays.copyOfRange(args, 1, args.length)));
            if (access.permits("stargenesis.publishers")) options.add("publishers");
            return options;
        }
        if (args.length > 2 && args[0].equalsIgnoreCase("design"))
            return host.complete("design", sender, Arrays.copyOfRange(args, 1, args.length));
        if (args[0].equalsIgnoreCase("recipe")) {
            if (args.length == 2) return List.of("status", "list", "inspect");
            if (args.length >= 3 && (args[1].equalsIgnoreCase("list") || args[1].equalsIgnoreCase("inspect"))) {
                if (args.length == 3) return Arrays.stream(dev.stargenesis.integrations.RecipeCatalog.Appliance.values()).map(Enum::name).toList();
                if (args.length == 4) {
                    var appliance = dev.stargenesis.integrations.RecipeCatalog.Appliance.valueOf(args[2].toUpperCase(Locale.ROOT));
                    return Arrays.stream(dev.stargenesis.integrations.RecipeCatalog.Family.values()).filter(family -> {
                        try { new dev.stargenesis.integrations.RecipeCatalog.Key(appliance, family, "genesis:validation"); return true; }
                        catch (IllegalArgumentException incompatible) { return false; }
                    }).map(Enum::name).toList();
                }
            }
            return List.of();
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("radio") && args[1].equalsIgnoreCase("send"))
            return List.of("fields", "contract");
        if (args.length == 4 && args[0].equalsIgnoreCase("radio") && args[1].equalsIgnoreCase("send") && args[2].equals("fields"))
            return java.util.stream.Stream.concat(access.read(host::radioProtocols).stream(), java.util.stream.Stream.of("contract")).toList();
        if (args.length == 6 && args[0].equalsIgnoreCase("radio") && args[1].equalsIgnoreCase("ack"))
            return java.util.stream.Stream.concat(access.read(host::radioProtocols).stream(), java.util.stream.Stream.of("contract")).toList();
        List<String> options = args.length == 1 ? List.of("help", "status", "debug", "lab", "blueprint", "program", "radio", "ecology", "factory", "arena", "design", "model", "item", "recipe", "cookery", "farmers", "culinary", "instrument", "textfx", "settlement")
                : args.length == 2 && args[0].equalsIgnoreCase("item") && access.permits("stargenesis.items") ? List.of("status", "inspect", "held")
                : args.length == 2 && args[0].equalsIgnoreCase("model") ? List.of("status", "inspect")
                : args.length == 2 && args[0].equalsIgnoreCase("lab") ? List.of("start", "stop", "replay", "resume", "status")
                : args.length == 2 && args[0].equalsIgnoreCase("blueprint")
                ? List.of("create", "clone", "list", "open", "close", "add", "move", "rotate", "connect", "disconnect", "remove", "undo", "preview", "save", "access", "version")
                : args.length == 3 && args[0].equalsIgnoreCase("blueprint") && args[1].equalsIgnoreCase("access")
                ? List.of("public", "clone", "editor", "revoke")
                : args.length == 4 && args[0].equalsIgnoreCase("blueprint") && args[1].equalsIgnoreCase("access")
                    && (args[2].equalsIgnoreCase("public") || args[2].equalsIgnoreCase("clone"))
                ? List.of("on", "off")
                : args.length == 4 && args[0].equalsIgnoreCase("blueprint") && args[1].equalsIgnoreCase("add")
                ? List.of("genesis:core", "genesis:frame", "genesis:solar_panel", "genesis:sensor", "genesis:wheel", "genesis:thruster", "genesis:wing")
                : args.length == 2 && args[0].equalsIgnoreCase("program")
                ? List.of("create", "list", "open", "close", "add", "replace", "remove", "undo", "save", "status", "show", "catalog", "context", "sensor", "resource", "signal", "breakpoint", "run", "step", "continue", "simulate")
                : args.length == 2 && args[0].equalsIgnoreCase("radio")
                ? List.of("chip", "join", "leave", "send", "inbox", "ack", "contract", "status", "rotate")
                : args.length == 3 && args[0].equalsIgnoreCase("radio") && args[1].equalsIgnoreCase("chip")
                ? access.read(host::radioProtocols)
                : args.length == 7 && args[0].equalsIgnoreCase("radio") && args[1].equalsIgnoreCase("send") && args[2].equalsIgnoreCase("contract")
                ? List.of("offer", "accept", "fulfill", "reject", "cancel")
                : args.length == 2 && args[0].equalsIgnoreCase("ecology")
                ? List.of("start", "program", "step", "dashboard", "replay", "reset")
                : args.length == 3 && args[0].equalsIgnoreCase("ecology") && args[1].equalsIgnoreCase("program")
                ? List.of("producer", "grazer", "decomposer")
                : args.length == 3 && args[0].equalsIgnoreCase("ecology") && args[1].equalsIgnoreCase("step")
                ? List.of("1", "5", "10", "20")
                : args.length == 4 && args[0].equalsIgnoreCase("ecology") && args[1].equalsIgnoreCase("start")
                ? List.of("500", "1024", "1536")
                : args.length == 2 && args[0].equalsIgnoreCase("factory")
                ? List.of("invite", "accept", "leave", "start", "bid", "order", "step", "dashboard", "replay", "matches", "select", "prune", "reset")
                : args.length == 3 && args[0].equalsIgnoreCase("factory")
                && List.of("select", "prune", "reset").contains(args[1].toLowerCase(java.util.Locale.ROOT))
                ? List.of("factory-")
                : args.length == 4 && args[0].equalsIgnoreCase("factory") && args[1].equalsIgnoreCase("order")
                ? List.of("press", "mill", "assembly")
                : args.length == 3 && args[0].equalsIgnoreCase("factory") && args[1].equalsIgnoreCase("step")
                ? List.of("1", "5", "10")
                : args.length == 2 && args[0].equalsIgnoreCase("arena")
                ? List.of("create", "clone", "list", "catalog", "open", "close", "set", "access", "dep", "undo", "preview", "save", "publish", "review", "match")
                : args.length == 3 && args[0].equalsIgnoreCase("arena") && args[1].equalsIgnoreCase("review")
                ? List.of("pending", "status", "show", "approve", "reject")
                : args.length == 3 && args[0].equalsIgnoreCase("arena") && args[1].equalsIgnoreCase("match")
                ? List.of("invite", "accept", "leave", "start", "pass", "claim", "withdraw", "dashboard", "replay", "watch", "unwatch", "select", "matches", "prune")
                : args.length == 4 && args[0].equalsIgnoreCase("arena") && args[1].equalsIgnoreCase("match") && args[2].equalsIgnoreCase("invite")
                ? access.read(() -> host.playerNames((Player) sender))
                : args.length == 5 && args[0].equalsIgnoreCase("arena") && args[1].equalsIgnoreCase("match") && args[2].equalsIgnoreCase("invite")
                ? List.of("cedar", "ember")
                : args.length == 4 && args[0].equalsIgnoreCase("arena") && args[1].equalsIgnoreCase("match") && args[2].equalsIgnoreCase("start")
                ? List.of("genesis:arena_ruleset")
                : args.length == 5 && args[0].equalsIgnoreCase("arena") && args[1].equalsIgnoreCase("match") && args[2].equalsIgnoreCase("start")
                ? List.of("1.0.0")
                : args.length == 4 && args[0].equalsIgnoreCase("arena") && args[1].equalsIgnoreCase("match") && args[2].equalsIgnoreCase("claim")
                ? List.of("0", "1", "2", "3")
                : args.length == 5 && args[0].equalsIgnoreCase("arena") && args[1].equalsIgnoreCase("match") && args[2].equalsIgnoreCase("claim")
                ? List.of("0", "1", "2", "3")
                : args.length == 6 && args[0].equalsIgnoreCase("arena") && args[1].equalsIgnoreCase("match") && args[2].equalsIgnoreCase("claim")
                ? List.of("1", "2", "3", "4")
                : args.length == 4 && args[0].equalsIgnoreCase("arena") && args[1].equalsIgnoreCase("match")
                && List.of("watch", "select", "prune").contains(args[2].toLowerCase(java.util.Locale.ROOT))
                ? List.of("arena-")
                : args.length == 3 && args[0].equalsIgnoreCase("arena") && args[1].equalsIgnoreCase("access")
                ? List.of("public", "clone", "editor", "revoke")
                : args.length == 3 && args[0].equalsIgnoreCase("arena") && args[1].equalsIgnoreCase("set")
                ? List.of("width", "height", "duration", "units", "version")
                : args.length == 3 && args[0].equalsIgnoreCase("arena") && args[1].equalsIgnoreCase("dep")
                ? List.of("add", "remove")
                : args.length == 4 && args[0].equalsIgnoreCase("program") && args[1].equalsIgnoreCase("add")
                ? Arrays.stream(dev.stargenesis.design.PrimitiveCatalog.Operation.values()).map(Enum::name).toList()
                : args.length == 4 && args[0].equalsIgnoreCase("program") && args[1].equalsIgnoreCase("sensor")
                ? List.of("boolean", "integer", "vector", "resource")
                : args.length == 4 && args[0].equalsIgnoreCase("program") && args[1].equalsIgnoreCase("breakpoint")
                ? List.of("on", "off")
                : args.length == 2 && args[0].equalsIgnoreCase("debug") && access.permits("stargenesis.debug")
                ? List.of("capabilities", "budgets") : List.of();
        return options;
    }

    private static boolean valid(String[] args) {
        return args != null && args.length <= 64 && Arrays.stream(args).allMatch(a -> a != null && a.length() <= 4096);
    }
    private static String[] permissions(CommandSender sender, String sub, String[] args) {
        String permission = switch (sub) {
            case "help", "status", "debug", "lab", "blueprint", "program", "radio", "ecology", "factory", "arena" -> "stargenesis." + sub;
            case "model" -> "stargenesis.models";
            case "item" -> "stargenesis.items";
            case "recipe" -> "stargenesis.recipes";
            case "cookery" -> "stargenesis.cookery";
            case "farmers" -> "stargenesis.farmersdelight";
            case "culinary" -> "stargenesis.culinary";
            case "instrument" -> "stargenesis.instruments";
            case "textfx" -> "stargenesis.textfx";
            case "design" -> args.length > 1 && args[1].equalsIgnoreCase("publishers") ? "stargenesis.publishers" : "stargenesis.import";
            case "settlement" -> SettlementDiagnosticsController.PERMISSION;
            default -> "stargenesis.help";
        };
        if (sub.equals("settlement") && sender instanceof Player)
            return new String[]{permission, SettlementReviewController.PERMISSION, SettlementExecutionController.PERMISSION, SettlementMigrationController.PERMISSION};
        if (sub.equals("design") && (args.length <= 1 || args.length == 2 && args[1].isEmpty()))
            return sender instanceof Player ? new String[]{"stargenesis.import", "stargenesis.publishers"} : new String[]{"stargenesis.publishers"};
        return new String[]{permission};
    }
    private static boolean canUse(CommandSender sender, GenesisCommandAccess access, String command) {
        if (!(sender instanceof Player) && List.of("lab", "blueprint", "program", "radio", "ecology", "factory", "arena").contains(command)) return false;
        if (command.equals("design")) return access.permits("stargenesis.publishers") || sender instanceof Player && access.permits("stargenesis.import");
        for (String permission : permissions(sender, command, new String[]{command})) if (access.permits(permission)) return true;
        return false;
    }
    private static boolean managedSuggestion(String[] args, String value) {
        return args.length == 2 && args[0].equalsIgnoreCase("radio") && value.equals("rotate")
                || args.length == 2 && args[0].equalsIgnoreCase("factory") && List.of("prune", "reset").contains(value)
                || args.length == 3 && args[0].equalsIgnoreCase("arena") && args[1].equalsIgnoreCase("match") && value.equals("prune");
    }
    private static String management(String[] args) { return "stargenesis." + args[0].toLowerCase(Locale.ROOT) + ".manage"; }
}
