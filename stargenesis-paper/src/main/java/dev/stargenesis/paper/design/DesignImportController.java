package dev.stargenesis.paper.design;

import org.bukkit.entity.Player;
import org.bukkit.command.CommandSender;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.ArrayList;
import dev.stargenesis.api.design.DesignDocument;
import dev.stargenesis.api.design.DesignId;

/** Player entry to an administrator-staged, trusted-key signed design import inbox. */
public final class DesignImportController {
    public static final String PERMISSION = "stargenesis.import";
    private static final int MAX_PAGES = DesignCommandOutput.pages(SignedDesignPackageStore.MAX_IMPORTS_PER_PLAYER);
    private static final String USAGE = "/genesis design list [page] | install <packageName> | inspect <namespace:id>";
    private final Access store;

    public DesignImportController(Path dataDirectory) throws IOException {
        this(new SignedDesignPackageStore(dataDirectory));
    }

    DesignImportController(SignedDesignPackageStore store) {
        this(new Access() {
            public List<SignedDesignPackageStore.Imported> list(UUID owner) throws IOException { return store.list(owner); }
            public DesignDocument load(UUID owner, DesignId id) throws IOException { return store.load(owner, id); }
            public SignedDesignPackageStore.Imported install(UUID owner, String alias) throws IOException { return store.install(owner, alias); }
        });
    }

    DesignImportController(Access store) { this.store = Objects.requireNonNull(store); }

    public boolean handle(Player player, String[] args) {
        if (!DesignCommandOutput.begin(player, PERMISSION)) return true;
        try {
            if ((args.length == 1 || args.length == 2) && args[0].equalsIgnoreCase("list")) {
                int page = args.length == 2 ? DesignCommandOutput.page(args[1], MAX_PAGES) : 1;
                List<SignedDesignPackageStore.Imported> imports = store.list(player.getUniqueId());
                int pages = DesignCommandOutput.pages(imports.size());
                if (page > pages) {
                    DesignCommandOutput.send(player, PERMISSION, "页码超出范围：1–" + pages + "。");
                    return true;
                }
                if (imports.isEmpty()) { DesignCommandOutput.send(player, PERMISSION, "没有已导入的签名设计。page=1/1"); return true; }
                var lines = new ArrayList<String>();
                lines.add("私有签名设计 " + imports.size() + "/" + SignedDesignPackageStore.MAX_IMPORTS_PER_PLAYER + " · page=" + page + "/" + pages);
                for (var item : imports.subList((page - 1) * DesignCommandOutput.PAGE_SIZE,
                        Math.min(page * DesignCommandOutput.PAGE_SIZE, imports.size())))
                    lines.add(item.id().value() + " " + item.kind() + " v" + item.version() + " · publisher="
                            + item.publisherKeyId() + " · hash=" + item.documentHash().substring(0, 12));
                if (page < pages) lines.add("下一页：/genesis design list " + (page + 1));
                DesignCommandOutput.send(player, PERMISSION, lines);
                return true;
            }
            if (args.length == 2 && args[0].equalsIgnoreCase("inspect")) {
                var document = store.load(player.getUniqueId(), new DesignId(args[1]));
                DesignCommandOutput.send(player, PERMISSION, document.kind() + " " + document.metadata().id().value()
                        + " v" + document.metadata().version() + " · publisher hash="
                        + document.metadata().hash(),
                        "author=" + document.metadata().author() + " · source=" + document.metadata().source()
                        + " · dependencies=" + document.metadata().dependencies().size()
                        + " · publicRead=" + document.metadata().permissions().publicRead()
                        + " · allowClone=" + document.metadata().permissions().allowClone());
                return true;
            }
            if (args.length == 2 && args[0].equalsIgnoreCase("install")) {
                SignedDesignPackageStore.Imported imported = store.install(player.getUniqueId(), args[1]);
                DesignCommandOutput.send(player, PERMISSION, "签名设计已导入到个人库 " + imported.id().value() + " · " + imported.kind()
                        + " v" + imported.version() + " · publisher=" + imported.publisherKeyId()
                        + " · hash=" + imported.documentHash());
                return true;
            }
        } catch (IllegalArgumentException invalid) {
            DesignCommandOutput.send(player, PERMISSION, "设计参数无效，请检查包名、完整设计 ID 和页码（1–" + MAX_PAGES + "）。");
            return true;
        } catch (IOException | SecurityException failure) {
            DesignCommandOutput.send(player, PERMISSION, "设计操作未确认完成，请检查签名、信任状态和个人库并重试原命令。");
            return true;
        }
        DesignCommandOutput.send(player, PERMISSION, USAGE, "只能导入管理员暂存且由受信 Ed25519 公钥验证的签名设计。");
        return true;
    }

    public List<String> complete(CommandSender sender, String[] args) {
        boolean canImport = sender instanceof Player && DesignCommandOutput.authorized(sender, PERMISSION);
        if (args.length == 1) {
            var options = new ArrayList<String>();
            if (canImport) options.addAll(List.of("list", "install", "inspect"));
            if (DesignCommandOutput.authorized(sender, PublisherTrustController.PERMISSION)) options.add("publishers");
            return DesignCommandOutput.complete(options, args[0]);
        }
        if (canImport && args.length == 2 && args[0].equalsIgnoreCase("list"))
            return DesignCommandOutput.complete(List.of("1", "2", "3", "4", "5", "6", "7", "8"), args[1]);
        return List.of();
    }

    interface Access {
        List<SignedDesignPackageStore.Imported> list(UUID owner) throws IOException;
        DesignDocument load(UUID owner, DesignId id) throws IOException;
        SignedDesignPackageStore.Imported install(UUID owner, String alias) throws IOException;
    }
}
