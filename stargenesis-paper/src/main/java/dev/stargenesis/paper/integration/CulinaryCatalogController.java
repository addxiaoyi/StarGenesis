package dev.stargenesis.paper.integration;

import dev.stargenesis.integrations.CulinaryCatalog;
import dev.stargenesis.paper.runtime.CommandText;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

public final class CulinaryCatalogController implements AutoCloseable {
    public static final String PERMISSION = "stargenesis.culinary";
    private static final int PAGE_SIZE = 16;
    private static final int MAX_SOURCES = 16;
    private static final List<String> ACTIONS = List.of("sources", "groups", "list", "inspect");
    private static final List<String> SOURCES = List.of("cookery.official", "farmersdelight");
    private static final String USAGE = "/genesis culinary sources | groups <source> [page] | list <source> <appliance> <family> [page] | inspect <source> <appliance> <family> <id> [page]";
    private final Plugin host;
    private final Server server;
    private final CulinaryCatalog catalog;
    private final ThreadLocal<Invocation> invocations = new ThreadLocal<>();
    private volatile boolean closed;

    private static final class Invocation { private volatile boolean active = true; }

    private record Request(String action, String source, CulinaryCatalog.Group group, CulinaryCatalog.Key key, int page) { }

    public CulinaryCatalogController(Plugin host, CulinaryCatalog catalog) {
        this.host = Objects.requireNonNull(host);
        this.catalog = Objects.requireNonNull(catalog);
        server = Objects.requireNonNull(host.getServer());
        if (host.getServer() != server) throw new IllegalStateException("Culinary host server changed");
    }

    private Invocation enter() {
        if (closed) return null;
        Invocation previous = invocations.get();
        if (previous != null) {
            previous.active = false;
            return null;
        }
        var invocation = new Invocation();
        invocations.set(invocation);
        return invocation;
    }

    private void leave(Invocation invocation) {
        invocation.active = false;
        if (invocations.get() == invocation) invocations.remove();
    }

    public boolean handle(CommandSender sender, String[] args) {
        String[] arguments = args == null || args.length > 6 ? null : args.clone();
        Invocation invocation = enter();
        if (invocation == null) return true;
        try {
            Access access = begin(sender, invocation, true);
            if (access == null) return true;
            try {
                Request request = parse(arguments);
                switch (request.action()) {
                    case "sources" -> sources(access);
                    case "groups" -> groups(access, request);
                    case "list" -> list(access, request);
                    case "inspect" -> inspect(access, request);
                    default -> throw new IllegalArgumentException("Unknown culinary action");
                }
            } catch (IllegalArgumentException invalid) {
                access.send(USAGE);
            } catch (RuntimeException | LinkageError unavailable) {
                access.send("共享料理目录暂不可用；仅提供 detached metadata，不执行制作、物品交付或结算。");
            }
        } finally { leave(invocation); }
        return true;
    }

    private void sources(Access access) {
        List<CulinaryCatalog.Source> sources = access.read(() -> {
            List<CulinaryCatalog.Source> supplied = Objects.requireNonNull(catalog.sources());
            int size = supplied.size();
            if (size < 0 || size > MAX_SOURCES) throw new IllegalStateException("Culinary source budget exceeded");
            var copied = new ArrayList<CulinaryCatalog.Source>(size);
            var identities = new HashSet<String>();
            for (int index = 0; index < size; index++) {
                CulinaryCatalog.Source source = Objects.requireNonNull(supplied.get(index));
                if (!identities.add(source.id())) throw new IllegalStateException("Duplicate culinary source");
                copied.add(source);
            }
            if (supplied.size() != size) throw new IllegalStateException("Culinary source list changed");
            copied.sort(Comparator.comparing(CulinaryCatalog.Source::id));
            return List.copyOf(copied);
        });
        if (!access.send("共享料理目录 · sources=" + sources.size() + " · detached metadata")) return;
        for (var source : sources) {
            if (!access.send(source.id() + " · revision=" + source.revision() + " · consistency=" + source.consistency())) return;
        }
    }

    private void groups(Access access, Request request) {
        CulinaryCatalog.Summary summary = access.read(() -> {
            CulinaryCatalog.Summary result = Objects.requireNonNull(catalog.summary(request.source()));
            if (!request.source().equals(result.source().id())) throw new IllegalStateException("Culinary summary source differs");
            return result;
        });
        var groups = summary.byGroup().entrySet().stream()
                .sorted(Comparator.comparing((java.util.Map.Entry<CulinaryCatalog.Group, Integer> entry) -> entry.getKey().appliance())
                        .thenComparing(entry -> entry.getKey().family())).toList();
        if (!access.send("共享料理 " + request.source() + " · revision=" + summary.source().revision()
                + " · consistency=" + summary.source().consistency() + " · groups=" + groups.size()
                + " · page=" + request.page() + " · detached metadata")) return;
        int start = Math.min(groups.size(), (request.page() - 1) * PAGE_SIZE);
        for (int index = start; index < Math.min(groups.size(), start + PAGE_SIZE); index++) {
            var entry = groups.get(index);
            if (!access.send(entry.getKey().appliance() + "/" + entry.getKey().family() + "=" + entry.getValue())) return;
        }
    }

    private void list(Access access, Request request) {
        List<String> ids = access.read(() -> {
            List<String> supplied = Objects.requireNonNull(catalog.list(request.group()));
            int size = supplied.size();
            if (size < 0 || size > CulinaryCatalog.MAX_RECIPES) throw new IllegalStateException("Culinary recipe budget exceeded");
            var copied = new ArrayList<String>(size);
            var identities = new HashSet<String>();
            for (int index = 0; index < size; index++) {
                String id = new CulinaryCatalog.Key(request.group(), supplied.get(index)).id();
                if (!identities.add(id)) throw new IllegalStateException("Duplicate culinary recipe");
                copied.add(id);
            }
            if (supplied.size() != size) throw new IllegalStateException("Culinary recipe list changed");
            return List.copyOf(copied);
        });
        if (!access.send("共享料理 " + groupName(request.group()) + " · total=" + ids.size()
                + " · page=" + request.page() + " · detached metadata")) return;
        int start = Math.min(ids.size(), (request.page() - 1) * PAGE_SIZE);
        for (int index = start; index < Math.min(ids.size(), start + PAGE_SIZE); index++) {
            if (!access.send(ids.get(index))) return;
        }
    }

    private void inspect(Access access, Request request) {
        var definition = access.read(() -> Objects.requireNonNull(catalog.inspect(request.key())).map(value -> {
            if (!request.key().equals(value.key())) throw new IllegalStateException("Culinary definition key differs");
            return value;
        }));
        if (definition.isEmpty()) {
            access.send("配方元数据未提供：" + groupName(request.group()) + "/" + request.key().id());
            return;
        }
        var fields = definition.orElseThrow().fields().entrySet().stream().sorted(java.util.Map.Entry.comparingByKey()).toList();
        if (fields.size() > CulinaryCatalog.MAX_MEMBERS) throw new IllegalStateException("Culinary field budget exceeded");
        if (!access.send("共享料理 " + groupName(request.group()) + "/" + request.key().id()
                + " · fields=" + fields.size() + " · page=" + request.page() + " · detached metadata")) return;
        int start = Math.min(fields.size(), (request.page() - 1) * PAGE_SIZE);
        for (int index = start; index < Math.min(fields.size(), start + PAGE_SIZE); index++) {
            var entry = fields.get(index);
            if (!access.send(entry.getKey() + "=" + entry.getValue())) return;
        }
    }

    private static String groupName(CulinaryCatalog.Group group) {
        return group.sourceId() + "/" + group.appliance() + "/" + group.family();
    }

    private static Request parse(String[] args) {
        if (!validArgs(args, false)) throw new IllegalArgumentException("Invalid culinary arguments");
        String action = args[0].toLowerCase(Locale.ROOT);
        if (action.equals("sources") && args.length == 1) return new Request(action, null, null, null, 1);
        if (action.equals("groups") && (args.length == 2 || args.length == 3)) {
            String source = new CulinaryCatalog.Group(args[1], "POT", "ACCURATE").sourceId();
            return new Request(action, source, null, null, page(args, 2, CulinaryCatalog.MAX_GROUPS));
        }
        if (action.equals("list") && (args.length == 4 || args.length == 5)) {
            var group = new CulinaryCatalog.Group(args[1], args[2], args[3]);
            return new Request(action, group.sourceId(), group, null, page(args, 4, CulinaryCatalog.MAX_RECIPES));
        }
        if (action.equals("inspect") && (args.length == 5 || args.length == 6)) {
            var group = new CulinaryCatalog.Group(args[1], args[2], args[3]);
            var key = new CulinaryCatalog.Key(group, args[4]);
            return new Request(action, group.sourceId(), group, key, page(args, 5, CulinaryCatalog.MAX_MEMBERS));
        }
        throw new IllegalArgumentException("Invalid culinary command");
    }

    private static int page(String[] args, int index, int budget) {
        if (args.length == index) return 1;
        if (!args[index].matches("[0-9]{1,3}")) throw new IllegalArgumentException("Invalid culinary page");
        int page = Integer.parseInt(args[index]);
        if (page < 1 || page > (budget + PAGE_SIZE - 1) / PAGE_SIZE) throw new IllegalArgumentException("Invalid culinary page");
        return page;
    }

    private static boolean validArgs(String[] args, boolean completion) {
        if (args == null || args.length < 1 || args.length > 6) return false;
        for (int index = 0; index < args.length; index++) {
            String value = args[index];
            if (value == null || value.length() > 256 || (!completion || index < args.length - 1) && value.isBlank()
                    || value.codePoints().anyMatch(point -> Character.isISOControl(point)
                    || Character.getType(point) == Character.FORMAT || Character.getType(point) == Character.SURROGATE
                    || Character.getType(point) == Character.LINE_SEPARATOR || Character.getType(point) == Character.PARAGRAPH_SEPARATOR)) return false;
        }
        return true;
    }

    public List<String> complete(CommandSender sender, String[] args) {
        String[] arguments = args == null || args.length > 6 ? null : args.clone();
        Invocation invocation = enter();
        if (invocation == null) return List.of();
        try {
            Access access = begin(sender, invocation, false);
            if (access == null || !validArgs(arguments, true)) return List.of();
            List<String> choices = arguments.length == 1 ? ACTIONS
                    : arguments.length == 2 && List.of("groups", "list", "inspect").contains(arguments[0].toLowerCase(Locale.ROOT))
                    ? SOURCES : List.of();
            String prefix = arguments[arguments.length - 1].toLowerCase(Locale.ROOT);
            List<String> result = choices.stream().filter(value -> value.startsWith(prefix)).toList();
            return access.allowed() ? result : List.of();
        } finally { leave(invocation); }
    }

    private Access begin(CommandSender sender, Invocation invocation, boolean denial) {
        try {
            var access = new Access(Objects.requireNonNull(sender), invocation);
            if (access.allowed()) return access;
            if (denial) access.denied();
        } catch (RuntimeException | LinkageError unavailable) { }
        return null;
    }

    private final class Access {
        private final CommandSender sender;
        private final Invocation invocation;
        private final UUID playerId;
        private boolean invalid;
        private boolean permissionDenied;

        private Access(CommandSender sender, Invocation invocation) {
            this.sender = sender;
            this.invocation = invocation;
            if (!baseContext()) throw new IllegalStateException("Culinary sender context is unavailable");
            if (sender instanceof Player player) {
                if (!server.isOwnedByCurrentRegion(player) || !player.isOnline())
                    throw new IllegalStateException("Culinary player region is unavailable");
                playerId = Objects.requireNonNull(player.getUniqueId());
            } else playerId = null;
            if (!context()) throw new IllegalStateException("Culinary sender connection changed");
        }

        private boolean baseContext() {
            return !closed && invocation.active && invocations.get() == invocation && host.isEnabled()
                    && host.getServer() == server && sender.getServer() == server && server.isPrimaryThread()
                    && "Paper".equals(server.getName()) && "1.21.11".equals(server.getMinecraftVersion())
                    && host.isEnabled() && host.getServer() == server
                    && !closed && invocation.active && invocations.get() == invocation;
        }

        private boolean context() {
            try {
                boolean valid = baseContext();
                if (valid && sender instanceof Player player)
                    valid = server.isOwnedByCurrentRegion(player) && player.isOnline()
                            && playerId.equals(player.getUniqueId()) && server.getPlayer(playerId) == player && baseContext();
                valid = valid && !closed && invocation.active && invocations.get() == invocation;
                if (!valid) invalid = true;
                return valid;
            } catch (RuntimeException | LinkageError unavailable) { invalid = true; return false; }
        }

        private boolean allowed() {
            if (invalid || !context()) return false;
            try {
                if (!sender.hasPermission(PERMISSION)) {
                    permissionDenied = true;
                    invalid = true;
                    return false;
                }
                if (!invalid && context()) return true;
            } catch (RuntimeException | LinkageError unavailable) { }
            invalid = true;
            return false;
        }

        private void denied() {
            if (!permissionDenied || !context()) return;
            try { sender.sendMessage(CommandText.plainLine("StarGenesis: permission denied (" + PERMISSION + ")")); }
            catch (RuntimeException | LinkageError unavailable) { invalid = true; }
        }

        private <T> T read(Supplier<T> operation) {
            if (!allowed()) throw new IllegalStateException("Culinary authorization changed");
            T result = operation.get();
            if (!allowed()) throw new IllegalStateException("Culinary authorization changed");
            return result;
        }

        private boolean send(String line) {
            if (!allowed()) return false;
            try { sender.sendMessage(CommandText.plainLine(line)); }
            catch (RuntimeException | LinkageError unavailable) { invalid = true; return false; }
            return allowed();
        }
    }

    @Override public void close() { closed = true; }
}
