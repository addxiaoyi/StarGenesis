package dev.stargenesis.paper.farmersdelight;

import dev.stargenesis.paper.runtime.CommandText;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Supplier;

public final class FarmersDelightController implements AutoCloseable {
    public static final String PERMISSION = "stargenesis.farmersdelight";
    private static final int PAGE_SIZE = 16;
    private static final String USAGE = "/genesis farmers status | list <cooking_pot|cutting_board> [page] | inspect <family> <id>";
    private final Plugin plugin;
    private final Supplier<FarmersDelightCatalog> catalogs;
    private final ThreadLocal<Invocation> invocations = new ThreadLocal<>();
    private volatile boolean closed;

    private static final class Invocation { private boolean active = true; }

    public FarmersDelightController(Plugin plugin) { this(plugin, () -> new ReflectiveFarmersDelightCatalog(plugin)); }

    FarmersDelightController(Plugin plugin, Supplier<FarmersDelightCatalog> catalogs) {
        this.plugin = Objects.requireNonNull(plugin);
        this.catalogs = Objects.requireNonNull(catalogs);
    }

    public boolean handle(CommandSender sender, String[] args) {
        Invocation invocation = enter();
        if (invocation == null) return true;
        try {
            String[] request = args == null || args.length > 4 ? null : args.clone();
            Access access = begin(sender, true, invocation);
            return access == null || execute(request, access);
        } finally { invocation.active = false; invocations.remove(); }
    }

    private Invocation enter() {
        if (closed) return null;
        Invocation current = invocations.get();
        if (current != null) { current.active = false; return null; }
        Invocation invocation = new Invocation();
        invocations.set(invocation);
        return invocation;
    }

    private boolean execute(String[] args, Access access) {
        try {
            if (!valid(args)) { access.send(USAGE); return true; }
            String action = args[0].toLowerCase(Locale.ROOT);
            if (!action.equals("status") && !action.equals("list") && !action.equals("inspect")) {
                access.send(USAGE); return true;
            }
            if (action.equals("status") && args.length != 1
                    || action.equals("list") && args.length != 2 && args.length != 3
                    || action.equals("inspect") && args.length != 3) {
                access.send(USAGE); return true;
            }
            FarmersDelightCatalog.Family family = action.equals("status") ? null : FarmersDelightCatalog.Family.parse(args[1]);
            int page = action.equals("list") && args.length == 3 ? Integer.parseInt(args[2]) : 1;
            if (page < 1 || page > FarmersDelightCatalog.MAX_RECIPES / PAGE_SIZE) throw new IllegalArgumentException("Invalid page");
            if (action.equals("inspect")) FarmersDelightCatalog.requireId(args[2]);
            FarmersDelightCatalog catalog = access.read(catalogs);
            if (catalog == null) throw new IllegalStateException("Catalog is unavailable");
            switch (action) {
                case "status" -> {
                    var summary = access.read(catalog, catalog::summary);
                    access.send("Farmer's Delight 只读目录 · provider=" + ReflectiveFarmersDelightCatalog.PROVIDER_NAME
                            + " · version=" + ReflectiveFarmersDelightCatalog.PROVIDER_VERSION + " · api=4");
                    access.send("cooking_pot=" + summary.cookingPot() + " · cutting_board=" + summary.cuttingBoard());
                    access.send("公开元数据；无原子配方快照保证，不执行制作或输出概率计算。");
                }
                case "list" -> {
                    List<String> ids = access.read(catalog, () -> catalog.ids(family));
                    if (ids.size() > FarmersDelightCatalog.MAX_RECIPES) throw new IllegalStateException("Recipe budget exceeded");
                    access.send("Farmer's Delight " + family.token() + " · total=" + ids.size() + " · page=" + page);
                    int start = Math.min(ids.size(), (page - 1) * PAGE_SIZE);
                    for (int index = start; index < Math.min(ids.size(), start + PAGE_SIZE); index++) access.send(ids.get(index));
                }
                case "inspect" -> {
                    var result = access.read(catalog, () -> catalog.inspect(family, args[2]));
                    if (result.isEmpty()) { access.send("配方尚未加载：" + args[2]); break; }
                    var recipe = result.orElseThrow();
                    access.send("Farmer's Delight " + family.token() + "/" + recipe.id() + " · 公开元数据");
                    access.send("ingredients=" + recipe.ingredients());
                    access.send("tools=" + recipe.tools());
                    access.send("container=" + recipe.container());
                    access.send("results=" + recipe.results());
                    access.send("cookTimeTicks=" + recipe.cookTimeTicks() + " · experience=" + recipe.experience());
                    access.send("category=" + recipe.category());
                    access.send("ingredients/tools 为上游文本投影；不含完整 NBT、数量与概率匹配语义。");
                }
                default -> throw new IllegalStateException("Unknown FarmersDelight command");
            }
        } catch (IllegalArgumentException invalid) {
            access.send("Farmer's Delight 参数无效，请检查类别、ID 和页码。");
        } catch (RuntimeException | LinkageError unavailable) {
            access.send("Farmer's Delight 目录暂不可用：" + unavailable.getClass().getSimpleName());
        }
        return true;
    }

    public List<String> complete(CommandSender sender, String[] args) {
        Invocation invocation = enter();
        if (invocation == null) return List.of();
        try {
            String[] request = args == null || args.length > 4 ? null : args.clone();
            Access access = begin(sender, false, invocation);
            if (access == null || !valid(request)) return List.of();
            List<String> choices = request.length == 1 ? List.of("status", "list", "inspect")
                    : request.length == 2 && (request[0].equalsIgnoreCase("list") || request[0].equalsIgnoreCase("inspect"))
                    ? List.of("cooking_pot", "cutting_board") : List.of();
            String prefix = request[request.length - 1].toLowerCase(Locale.ROOT);
            return access.allowed() ? choices.stream().filter(value -> value.startsWith(prefix)).toList() : List.of();
        } finally { invocation.active = false; invocations.remove(); }
    }

    private static boolean valid(String[] args) {
        if (args == null || args.length == 0 || args.length > 4) return false;
        for (String value : args) if (value == null || value.length() > 256) return false;
        return true;
    }

    private Access begin(CommandSender sender, boolean denial, Invocation invocation) {
        try {
            Access access = new Access(sender, invocation);
            if (!access.context()) return null;
            if (access.allowed()) return access;
            if (denial && access.context()) access.deliver("StarGenesis: permission denied (" + PERMISSION + ")");
        } catch (RuntimeException | LinkageError unavailable) { }
        return null;
    }

    private final class Access {
        private final CommandSender sender;
        private final Server server;
        private final Invocation invocation;
        private FarmersDelightCatalog delivered;
        private boolean invalid;

        private Access(CommandSender sender, Invocation invocation) {
            this.sender = sender; this.invocation = invocation; server = plugin.getServer();
        }

        private boolean context() {
            if (closed || !invocation.active || !plugin.isEnabled() || plugin.getServer() != server || sender.getServer() != server
                    || !server.isPrimaryThread() || !"Paper".equals(server.getName())
                    || !"1.21.11".equals(server.getMinecraftVersion())) return false;
            if (sender instanceof Player player)
                return server.isOwnedByCurrentRegion(player) && player.isOnline()
                        && server.getPlayer(player.getUniqueId()) == player;
            return true;
        }

        private boolean allowed() {
            if (invalid) return false;
            try { if (context() && sender.hasPermission(PERMISSION) && context()) return true; }
            catch (RuntimeException | LinkageError unavailable) { }
            invalid = true;
            return false;
        }

        private <T> T read(Supplier<T> operation) {
            if (!allowed()) throw new IllegalStateException("Catalog authorization changed");
            T value = operation.get();
            if (!allowed()) throw new IllegalStateException("Catalog authorization changed");
            return value;
        }

        private <T> T read(FarmersDelightCatalog catalog, Supplier<T> operation) {
            T value = read(operation);
            delivered = catalog;
            if (!current()) throw new IllegalStateException("Catalog provider changed before delivery");
            return value;
        }

        private boolean current() {
            if (!allowed()) return false;
            try {
                if (delivered != null) delivered.requireCurrent();
                if (!context()) { invalid = true; return false; }
                if (delivered != null) delivered.requireCurrent();
                return !invalid && !closed && invocation.active;
            } catch (RuntimeException | LinkageError unavailable) { invalid = true; return false; }
        }

        private void send(String line) { if (current()) deliver(line); }
        private void deliver(String line) {
            try { sender.sendMessage(CommandText.plainLine(line)); }
            catch (RuntimeException | LinkageError unavailable) { invalid = true; }
        }
    }

    @Override public void close() { closed = true; }
}
