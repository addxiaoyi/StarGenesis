package dev.stargenesis.paper.cookery;

import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

public final class CookeryUpstreamController implements AutoCloseable {
    private static final String USAGE = "/genesis cookery status · list <appliance> <family> [page] · inspect <appliance> <family> <id> · groups · allowed <appliance> <id> · heat <id>";
    private static final List<String> ACTIONS = List.of("status", "list", "inspect", "groups", "allowed", "heat");
    private static final int PAGE_SIZE = 8;
    private final Plugin plugin;
    private Invocation current;
    private volatile boolean closed;

    private static final class Invocation { private volatile boolean active = true; }

    public CookeryUpstreamController(Plugin plugin) { this.plugin = Objects.requireNonNull(plugin); }

    private synchronized Invocation begin() {
        if (closed) return null;
        if (current != null) { current.active = false; return null; }
        current = new Invocation();
        return current;
    }

    private synchronized void end(Invocation invocation) {
        invocation.active = false;
        if (current == invocation) current = null;
    }

    public boolean handle(CommandSender sender, String[] args) {
        var invocation = begin();
        if (invocation == null) return true;
        try {
            String[] request = args == null || args.length > 4 ? null : args.clone();
            var access = CookeryCommandAccess.begin(plugin, sender, () -> !closed && invocation.active);
            if (access == null) return true;
            if (!valid(request) || !shape(request)) { access.send(USAGE); return true; }
            try {
                String action = request[0].toLowerCase(Locale.ROOT);
                validateArguments(request, action);
                var bridge = ReflectiveCookeryUpstream.discover(access);
                if (bridge == null) { access.send("官方 Cookery 未安装；需要 KaleidoscopeCookeryPlugin 1.3.0/1.4.0 与 CraftEngine 26.9/26.9.1。"); return true; }
                List<String> lines = switch (action) {
                    case "status" -> bridge.status();
                    case "groups" -> bridge.groups();
                    case "allowed" -> bridge.allowed(appliance(request[1]), requireId(request[2]));
                    case "heat" -> bridge.heat(requireId(request[1]));
                    case "list" -> {
                        String appliance = appliance(request[1]), family = family(request[2]);
                        int page = request.length == 4 ? page(request[3]) : 1;
                        var ids = bridge.ids(appliance, family);
                        int pages = Math.max(1, (ids.size() + PAGE_SIZE - 1) / PAGE_SIZE);
                        if (page > pages) throw new IllegalArgumentException("Page is outside catalog");
                        int start = (page - 1) * PAGE_SIZE;
                        var output = new java.util.ArrayList<String>();
                        output.add("Cookery " + appliance + "/" + family + " · " + ids.size() + " recipes · page=" + page + "/" + pages);
                        for (int index = start; index < Math.min(ids.size(), start + PAGE_SIZE); index++) output.add(ids.get(index));
                        yield List.copyOf(output);
                    }
                    case "inspect" -> bridge.inspect(appliance(request[1]), family(request[2]), requireId(request[3]));
                    default -> throw new IllegalArgumentException("Unknown action");
                };
                for (String line : lines) access.send(line, bridge::requireCurrent);
            } catch (IllegalArgumentException invalid) { access.send("Cookery 参数无效；请检查器具、四种官方配方类别、ID 和页码。"); }
            catch (RuntimeException | LinkageError unavailable) { access.send("官方 Cookery 目录暂不可用；请确认上游版本、资源加载状态与主线程环境。"); }
        } finally { end(invocation); }
        return true;
    }

    public List<String> complete(CommandSender sender, String[] args) {
        var invocation = begin();
        if (invocation == null) return List.of();
        try {
            String[] request = args == null || args.length > 4 ? null : args.clone();
            var access = CookeryCommandAccess.begin(plugin, sender, () -> !closed && invocation.active);
            if (access == null || !valid(request)) return List.of();
            List<String> choices;
            ReflectiveCookeryUpstream catalog = null;
            if (request.length <= 1) choices = ACTIONS;
            else if (request.length == 2 && List.of("list", "inspect", "allowed").contains(request[0].toLowerCase(Locale.ROOT)))
                choices = ReflectiveCookeryUpstream.APPLIANCES;
            else if (request.length == 3 && (request[0].equalsIgnoreCase("list") || request[0].equalsIgnoreCase("inspect"))) {
                appliance(request[1]); choices = ReflectiveCookeryUpstream.FAMILIES;
            } else if (request.length == 4 && request[0].equalsIgnoreCase("inspect")) {
                catalog = ReflectiveCookeryUpstream.discover(access);
                if (catalog == null) return List.of();
                choices = catalog.ids(appliance(request[1]), family(request[2]));
            } else return List.of();
            String prefix = request.length == 0 ? "" : request[request.length - 1].toLowerCase(Locale.ROOT);
            var result = choices.stream().filter(value -> value.toLowerCase(Locale.ROOT).startsWith(prefix)).limit(64).toList();
            return (catalog == null ? access.allowed() : access.validate(catalog::requireCurrent)) ? result : List.of();
        } catch (RuntimeException | LinkageError unavailable) { return List.of(); }
        finally { end(invocation); }
    }

    private static boolean valid(String[] args) {
        if (args == null || args.length > 4) return false;
        for (String value : args) if (value == null || value.length() > 256) return false;
        return true;
    }

    private static boolean shape(String[] args) {
        if (args.length == 0) return false;
        return switch (args[0].toLowerCase(Locale.ROOT)) {
            case "status", "groups" -> args.length == 1;
            case "heat" -> args.length == 2;
            case "allowed" -> args.length == 3;
            case "list" -> args.length == 3 || args.length == 4;
            case "inspect" -> args.length == 4;
            default -> false;
        };
    }

    private static void validateArguments(String[] args, String action) {
        switch (action) {
            case "allowed" -> { appliance(args[1]); requireId(args[2]); }
            case "heat" -> requireId(args[1]);
            case "list", "inspect" -> {
                String appliance = appliance(args[1]), family = family(args[2]);
                if ((family.equals("CHOPPING") && !appliance.equals("CHOPPING_BOARD"))
                        || (family.equals("TEAPOT") && !appliance.equals("TEAPOT"))
                        || (family.equals("FLEX") && !List.of("POT", "STOCKPOT").contains(appliance)))
                    throw new IllegalArgumentException("Unsupported appliance and family");
                if (action.equals("inspect")) requireId(args[3]);
                else if (args.length == 4) page(args[3]);
            }
            default -> { }
        }
    }

    private static String appliance(String value) {
        String result = value.toUpperCase(Locale.ROOT);
        if (!ReflectiveCookeryUpstream.APPLIANCES.contains(result)) throw new IllegalArgumentException("Unknown appliance");
        return result;
    }

    private static String family(String value) {
        String result = value.toUpperCase(Locale.ROOT);
        if (!ReflectiveCookeryUpstream.FAMILIES.contains(result)) throw new IllegalArgumentException("Unknown recipe family");
        return result;
    }

    private static int page(String value) {
        if (!value.matches("[1-9][0-9]{0,3}")) throw new IllegalArgumentException("Invalid page");
        return Integer.parseInt(value);
    }

    static String requireId(String value) {
        if (value == null || value.length() > 256 || !value.matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))
            throw new IllegalArgumentException("Invalid namespaced key");
        return value;
    }

    @Override public synchronized void close() {
        closed = true;
        if (current != null) current.active = false;
    }
}
