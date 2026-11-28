package dev.stargenesis.paper.design;

import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.ArrayList;

/** Operator entry point for adding and revoking publisher trust roots. */
public final class PublisherTrustController implements AutoCloseable {
    public static final String PERMISSION = "stargenesis.publishers";
    // Legacy stores may contain4096 revoked identities plus32 active keys.
    private static final int MAX_PAGES = DesignCommandOutput.pages(PublisherKeyStore.MAX_REVOKED_KEYS + PublisherKeyStore.MAX_KEYS);
    private static final String USAGE = "/genesis design publishers list [page] | add <keyId> <fileAlias> | revoke <keyId> <reason> | migrate-history | result <uuid>";
    private static final String INVALID = "公钥参数无效，请检查 keyId、文件别名、撤销原因和页码（1–" + MAX_PAGES + "）。";
    private final Access store;
    private final DesignCommandRuntime runtime;

    public static PublisherTrustController open(Plugin plugin, Path dataDirectory) throws IOException {
        var store = new PublisherKeyStore(dataDirectory.resolve("trusted-publishers"));
        return new PublisherTrustController(access(store), DesignCommandRuntime.open(plugin,
                dataDirectory.resolve(".publisher-commands"), PERMISSION, "/genesis design publishers"));
    }

    /** Synchronous adapter for offline callers; the plugin uses open. */
    public PublisherTrustController(Path dataDirectory) throws IOException {
        this(new PublisherKeyStore(dataDirectory.resolve("trusted-publishers")));
    }
    PublisherTrustController(PublisherKeyStore store) { this(access(store)); }
    private static Access access(PublisherKeyStore store) {
        return new Access() {
            public List<PublisherKeyStore.PublisherEntry> listEntries() throws IOException { return store.listEntries(); }
            public PublisherKeyStore.PublisherEntry addFromInbox(String keyId, String alias) throws IOException { return store.addFromInbox(keyId, alias); }
            public PublisherKeyStore.PublisherEntry revoke(String keyId, String reason) throws IOException { return store.revoke(keyId, reason); }
            public PublisherKeyStore.HistoryCapacity migrateLegacyHistory() throws IOException { return store.migrateLegacyHistory(); }
        };
    }
    PublisherTrustController(Access store) { this(store, null); }
    PublisherTrustController(Access store, DesignCommandRuntime runtime) {
        this.store = Objects.requireNonNull(store); this.runtime = runtime;
    }

    public boolean handle(CommandSender sender, String[] args) {
        if (runtime != null && !runtime.canAddress(sender)) return true;
        if (!authorized(sender)) {
            DesignCommandOutput.deliver(sender, "StarGenesis: permission denied (" + PERMISSION + ")");
            return true;
        }
        try {
            DesignCommandOutput.boundedArguments(args);
            if (args.length == 2 && args[0].equalsIgnoreCase("result")) {
                send(sender, runtime == null ? List.of("此入口没有后台结果。") : runtime.poll(sender, args[1]));
                return true;
            }
            if (args.length == 0 || (args.length == 1 || args.length == 2) && args[0].equalsIgnoreCase("list")) {
                int page = args.length == 2 ? DesignCommandOutput.page(args[1], MAX_PAGES) : 1;
                dispatch(sender, () -> list(page));
                return true;
            }
            if (args.length == 1 && args[0].equalsIgnoreCase("migrate-history")) {
                dispatch(sender, () -> {
                    var capacity = store.migrateLegacyHistory();
                    return List.of(capacity.migrated()
                            ? "旧信任库迁移已完成：撤销容量=" + capacity.revocationCapacity() + "，已预留公钥=" + capacity.reservedKeys()
                                + "。原历史保留，新增公钥额度不增加。"
                            : "当前信任库已有足够撤销名额，无需迁移。");
                });
                return true;
            }
            if (args.length == 3 && args[0].equalsIgnoreCase("add")) {
                String key = args[1], alias = args[2];
                dispatch(sender, () -> {
                    var entry = store.addFromInbox(key, alias);
                    return List.of("Publisher trust root active " + entry.keyId() + " sha256=" + entry.fingerprint());
                });
                return true;
            }
            if (args.length >= 3 && args[0].equalsIgnoreCase("revoke")) {
                String key = args[1], reason = String.join(" ", Arrays.copyOfRange(args, 2, args.length));
                dispatch(sender, () -> {
                    var entry = store.revoke(key, reason);
                    return List.of("Publisher trust root revoked " + entry.keyId() + " sha256=" + entry.fingerprint());
                });
                return true;
            }
        } catch (IllegalArgumentException invalid) { send(sender, List.of(INVALID)); return true; }
        send(sender, List.of(USAGE, "Stage public PEM files under plugins/StarGenesis/publisher-inbox/<fileAlias>.pub."));
        return true;
    }

    private List<String> list(int page) throws IOException {
        var entries = store.listEntries();
        int pages = DesignCommandOutput.pages(entries.size());
        if (page > pages) return List.of("页码超出范围：1–" + pages + "。");
        if (entries.isEmpty()) return List.of("没有配置 publisher trust root。page=1/1");
        var lines = new ArrayList<String>();
        lines.add("Publisher trust roots · total=" + entries.size() + " · page=" + page + "/" + pages);
        for (var entry : entries.subList((page - 1) * DesignCommandOutput.PAGE_SIZE,
                Math.min(page * DesignCommandOutput.PAGE_SIZE, entries.size()))) {
            if (entry.trusted()) lines.add("TRUSTED " + entry.keyId() + " sha256=" + entry.fingerprint());
            else lines.add("REVOKED " + entry.keyId() + " sha256=" + entry.fingerprint()
                    + " at=" + entry.revokedAt() + " reason=" + entry.reason());
        }
        if (page < pages) lines.add("下一页：/genesis design publishers list " + (page + 1));
        return List.copyOf(lines);
    }

    private void dispatch(CommandSender sender, Operation action) {
        if (runtime == null) send(sender, perform(action));
        else send(sender, runtime.submit(sender, () -> perform(action)));
    }
    private List<String> perform(Operation action) {
        try { return action.run(); }
        catch (IllegalArgumentException invalid) { return List.of(INVALID); }
        catch (IOException | SecurityException failure) {
            return List.of("公钥操作未确认完成，请检查信任库并重试原命令。");
        }
    }
    private boolean authorized(CommandSender sender) {
        return runtime == null ? DesignCommandOutput.authorized(sender, PERMISSION) : runtime.authorized(sender);
    }
    private void send(CommandSender sender, List<String> lines) {
        if (runtime == null) DesignCommandOutput.send(sender, PERMISSION, lines);
        else runtime.send(sender, lines);
    }

    public List<String> complete(CommandSender sender, String[] args) {
        if (!authorized(sender)) return List.of();
        if (args.length == 1) return DesignCommandOutput.complete(runtime == null ? List.of("list", "add", "revoke", "migrate-history")
                : List.of("list", "add", "revoke", "migrate-history", "result"), args[0]);
        if (args.length == 2 && args[0].equalsIgnoreCase("list"))
            return DesignCommandOutput.complete(List.of("1", "2", "3", "4", "5", "6", "7", "8"), args[1]);
        return List.of();
    }

    public boolean isStopped() { return runtime == null || runtime.isStopped(); }
    @Override public void close() { if (runtime != null) runtime.shutdown(Duration.ofSeconds(5), Duration.ofSeconds(1)); }
    @FunctionalInterface private interface Operation { List<String> run() throws IOException; }
    interface Access {
        List<PublisherKeyStore.PublisherEntry> listEntries() throws IOException;
        PublisherKeyStore.PublisherEntry addFromInbox(String keyId, String alias) throws IOException;
        PublisherKeyStore.PublisherEntry revoke(String keyId, String reason) throws IOException;
        PublisherKeyStore.HistoryCapacity migrateLegacyHistory() throws IOException;
    }
}
