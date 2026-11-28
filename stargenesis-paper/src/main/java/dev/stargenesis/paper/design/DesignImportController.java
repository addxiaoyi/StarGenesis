package dev.stargenesis.paper.design;

import org.bukkit.entity.Player;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.ArrayList;
import dev.stargenesis.api.design.DesignDocument;
import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.paper.blueprint.BlueprintStore;
import dev.stargenesis.paper.arena.ArenaRulesetStore;
import dev.stargenesis.paper.program.ProgramStore;
import dev.stargenesis.design.TypedProgramCodec;

/** Player entry to an administrator-staged, trusted-key signed design import inbox. */
public final class DesignImportController implements AutoCloseable {
    public static final String PERMISSION = "stargenesis.import";
    static final String BLUEPRINT_PERMISSION = "stargenesis.blueprint";
    static final String ARENA_PERMISSION = "stargenesis.arena";
    static final String PROGRAM_PERMISSION = "stargenesis.program";
    private static final int MAX_PAGES = DesignCommandOutput.pages(SignedDesignPackageStore.MAX_IMPORTS_PER_PLAYER);
    private static final String USAGE = "/genesis design list [page] | install <packageName> | inspect <namespace:id> | clone-blueprint/clone-arena/clone-program <source-id> <new-id> | result <uuid>";
    private static final String INVALID = "设计参数无效，请检查包名、完整设计 ID 和页码（1–" + MAX_PAGES + "）。";
    private final Access store;
    private final DesignCommandRuntime runtime;
    private final SignedBlueprintImportService blueprints;
    private final SignedArenaImportService arenas;
    private final SignedProgramImportService programs;

    public static DesignImportController open(Plugin plugin, Path dataDirectory) throws IOException {
        var store = new SignedDesignPackageStore(dataDirectory);
        var blueprints = blueprintImports(dataDirectory, store);
        var arenas = arenaImports(dataDirectory, store);
        var programs = programImports(dataDirectory, store);
        return new DesignImportController(access(store), DesignCommandRuntime.open(plugin,
                dataDirectory.resolve(".import-commands"), PERMISSION, "/genesis design"), blueprints, arenas, programs);
    }
    /** Synchronous adapter for offline callers; the plugin uses open. */
    public DesignImportController(Path dataDirectory) throws IOException { this(dataDirectory, new SignedDesignPackageStore(dataDirectory)); }
    private DesignImportController(Path dataDirectory, SignedDesignPackageStore store) throws IOException {
        this(access(store), null, blueprintImports(dataDirectory, store), arenaImports(dataDirectory, store), programImports(dataDirectory, store));
    }
    private static SignedBlueprintImportService blueprintImports(Path dataDirectory, SignedDesignPackageStore store) throws IOException {
        return new SignedBlueprintImportService(store, new BlueprintStore(dataDirectory.resolve("blueprints"), new DesignCodec()));
    }
    private static SignedArenaImportService arenaImports(Path dataDirectory, SignedDesignPackageStore store) throws IOException {
        return new SignedArenaImportService(store, new ArenaRulesetStore(dataDirectory.resolve("arenas")));
    }
    private static SignedProgramImportService programImports(Path dataDirectory, SignedDesignPackageStore store) throws IOException {
        return new SignedProgramImportService(store, new ProgramStore(dataDirectory.resolve("programs"), new TypedProgramCodec()));
    }
    DesignImportController(SignedDesignPackageStore store) { this(access(store)); }
    private static Access access(SignedDesignPackageStore store) {
        return new Access() {
            public List<SignedDesignPackageStore.Imported> list(UUID owner) throws IOException { return store.list(owner); }
            public DesignDocument load(UUID owner, DesignId id) throws IOException { return store.load(owner, id); }
            public SignedDesignPackageStore.Imported install(UUID owner, String alias) throws IOException { return store.install(owner, alias); }
        };
    }
    DesignImportController(Access store) { this(store, null); }
    DesignImportController(Access store, DesignCommandRuntime runtime) {
        this(store, runtime, null);
    }
    DesignImportController(Access store, DesignCommandRuntime runtime, SignedBlueprintImportService blueprints) {
        this(store, runtime, blueprints, null);
    }
    DesignImportController(Access store, DesignCommandRuntime runtime, SignedBlueprintImportService blueprints, SignedArenaImportService arenas) {
        this(store, runtime, blueprints, arenas, null);
    }
    DesignImportController(Access store, DesignCommandRuntime runtime, SignedBlueprintImportService blueprints,
                           SignedArenaImportService arenas, SignedProgramImportService programs) {
        this.store = Objects.requireNonNull(store); this.runtime = runtime; this.blueprints = blueprints; this.arenas = arenas;
        this.programs = programs;
    }

    public boolean handle(Player player, String[] args) {
        if (runtime != null && !runtime.canAddress(player)) return true;
        if (!authorized(player, PERMISSION)) {
            DesignCommandOutput.deliver(player, "StarGenesis: permission denied (" + PERMISSION + ")");
            return true;
        }
        try {
            DesignCommandOutput.boundedArguments(args);
            if (args.length == 2 && args[0].equalsIgnoreCase("result")) {
                send(player, runtime == null ? List.of("此入口没有后台结果。") : runtime.poll(player, args[1]));
                return true;
            }
            if ((args.length == 1 || args.length == 2) && args[0].equalsIgnoreCase("list")) {
                int page = args.length == 2 ? DesignCommandOutput.page(args[1], MAX_PAGES) : 1;
                UUID owner = player.getUniqueId();
                dispatch(player, () -> list(owner, page));
                return true;
            }
            if (args.length == 2 && args[0].equalsIgnoreCase("inspect")) {
                UUID owner = player.getUniqueId();
                var id = new DesignId(args[1]);
                dispatch(player, () -> {
                    var document = store.load(owner, id);
                    return List.of(document.kind() + " " + document.metadata().id().value()
                            + " v" + document.metadata().version() + " · publisher hash=" + document.metadata().hash(),
                            "author=" + document.metadata().author() + " · source=" + document.metadata().source()
                            + " · dependencies=" + document.metadata().dependencies().size()
                            + " · publicRead=" + document.metadata().permissions().publicRead()
                            + " · allowClone=" + document.metadata().permissions().allowClone());
                });
                return true;
            }
            if (args.length == 2 && args[0].equalsIgnoreCase("install")) {
                UUID owner = player.getUniqueId();
                String alias = args[1];
                dispatch(player, () -> {
                    var imported = store.install(owner, alias);
                    return List.of("签名设计已导入到个人库 " + imported.id().value() + " · " + imported.kind()
                            + " v" + imported.version() + " · publisher=" + imported.publisherKeyId()
                            + " · hash=" + imported.documentHash());
                });
                return true;
            }
            boolean cloneBlueprint = args.length == 3 && args[0].equalsIgnoreCase("clone-blueprint") && blueprints != null;
            boolean cloneArena = args.length == 3 && args[0].equalsIgnoreCase("clone-arena") && arenas != null;
            boolean cloneProgram = args.length == 3 && args[0].equalsIgnoreCase("clone-program") && programs != null;
            if (cloneBlueprint || cloneArena || cloneProgram) {
                String permission = cloneBlueprint ? BLUEPRINT_PERMISSION : cloneArena ? ARENA_PERMISSION : PROGRAM_PERMISSION;
                if (!authorized(player, permission)) {
                    send(player, List.of("StarGenesis: permission denied (" + permission + ")"));
                    return true;
                }
                UUID owner = player.getUniqueId();
                var sourceId = new DesignId(args[1]);
                var targetId = new DesignId(args[2]);
                if (sourceId.equals(targetId)) throw new IllegalArgumentException("Clone must use a new design ID");
                Operation operation = () -> {
                    if (cloneProgram) {
                        var saved = programs.cloneProgram(owner, sourceId, targetId);
                        return List.of("已保存私有程序 " + saved.id().value() + " · hash=" + saved.hash(),
                                "编辑：/genesis program open " + saved.id().value());
                    }
                    DesignDocument saved = cloneBlueprint ? blueprints.cloneBlueprint(owner, sourceId, targetId) : arenas.cloneArena(owner, sourceId, targetId);
                    return List.of((cloneBlueprint ? "已保存私有蓝图 " : "已保存私有竞技规则草稿 ") + saved.metadata().id().value() + " · hash=" + saved.metadata().hash(),
                            "编辑：/genesis " + (cloneBlueprint ? "blueprint" : "arena") + " open " + saved.metadata().id().value());
                };
                if (runtime == null) {
                    if (authorized(player, PERMISSION) && authorized(player, permission)) send(player, perform(operation));
                } else send(player, runtime.submit(player, permission, () -> perform(operation)));
                return true;
            }
        } catch (IllegalArgumentException invalid) { send(player, List.of(INVALID)); return true; }
        send(player, List.of(USAGE, "只能导入管理员暂存且由受信 Ed25519 公钥验证的签名设计。"));
        return true;
    }

    private List<String> list(UUID owner, int page) throws IOException {
        var imports = store.list(owner);
        int pages = DesignCommandOutput.pages(imports.size());
        if (page > pages) return List.of("页码超出范围：1–" + pages + "。");
        if (imports.isEmpty()) return List.of("没有已导入的签名设计。page=1/1");
        var lines = new ArrayList<String>();
        lines.add("私有签名设计 " + imports.size() + "/" + SignedDesignPackageStore.MAX_IMPORTS_PER_PLAYER + " · page=" + page + "/" + pages);
        for (var item : imports.subList((page - 1) * DesignCommandOutput.PAGE_SIZE,
                Math.min(page * DesignCommandOutput.PAGE_SIZE, imports.size())))
            lines.add(item.id().value() + " " + item.kind() + " v" + item.version() + " · publisher="
                    + item.publisherKeyId() + " · hash=" + item.documentHash().substring(0, 12));
        if (page < pages) lines.add("下一页：/genesis design list " + (page + 1));
        return List.copyOf(lines);
    }
    private void dispatch(Player player, Operation action) {
        if (runtime == null) send(player, perform(action));
        else send(player, runtime.submit(player, () -> perform(action)));
    }
    private List<String> perform(Operation action) {
        try { return action.run(); }
        catch (IllegalArgumentException invalid) { return List.of(INVALID); }
        catch (IOException | SecurityException failure) {
            return List.of("设计操作未确认完成，请检查签名、信任状态和个人库并重试原命令。");
        }
    }
    private boolean authorized(CommandSender sender, String permission) {
        return runtime == null ? DesignCommandOutput.authorized(sender, permission) : runtime.authorized(sender, permission);
    }
    private void send(CommandSender sender, List<String> lines) {
        if (runtime == null) DesignCommandOutput.send(sender, PERMISSION, lines);
        else runtime.send(sender, lines);
    }

    public List<String> complete(CommandSender sender, String[] args) {
        boolean canImport = sender instanceof Player && authorized(sender, PERMISSION);
        if (args.length == 1) {
            var options = new ArrayList<String>();
            if (canImport) options.addAll(runtime == null ? List.of("list", "install", "inspect") : List.of("list", "install", "inspect", "result"));
            if (canImport && blueprints != null && authorized(sender, BLUEPRINT_PERMISSION)) options.add("clone-blueprint");
            if (canImport && arenas != null && authorized(sender, ARENA_PERMISSION)) options.add("clone-arena");
            if (canImport && programs != null && authorized(sender, PROGRAM_PERMISSION)) options.add("clone-program");
            if (authorized(sender, PublisherTrustController.PERMISSION)) options.add("publishers");
            return DesignCommandOutput.complete(options, args[0]);
        }
        if (canImport && args.length == 2 && args[0].equalsIgnoreCase("list"))
            return DesignCommandOutput.complete(List.of("1", "2", "3", "4", "5", "6", "7", "8"), args[1]);
        return List.of();
    }

    public boolean isStopped() { return runtime == null || runtime.isStopped(); }
    @Override public void close() { if (runtime != null) runtime.shutdown(Duration.ofSeconds(5), Duration.ofSeconds(1)); }
    @FunctionalInterface private interface Operation { List<String> run() throws IOException; }
    interface Access {
        List<SignedDesignPackageStore.Imported> list(UUID owner) throws IOException;
        DesignDocument load(UUID owner, DesignId id) throws IOException;
        SignedDesignPackageStore.Imported install(UUID owner, String alias) throws IOException;
    }
}
