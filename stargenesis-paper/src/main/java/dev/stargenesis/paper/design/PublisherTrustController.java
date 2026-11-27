package dev.stargenesis.paper.design;

import org.bukkit.command.CommandSender;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.ArrayList;

/** Operator entry point for adding and revoking publisher trust roots. */
public final class PublisherTrustController {
    public static final String PERMISSION = "stargenesis.publishers";
    // Legacy stores may contain4096 revoked identities plus32 active keys.
    private static final int MAX_PAGES = DesignCommandOutput.pages(PublisherKeyStore.MAX_REVOKED_KEYS + PublisherKeyStore.MAX_KEYS);
    private static final String USAGE = "/genesis design publishers list [page] | add <keyId> <fileAlias> | revoke <keyId> <reason>";
    private final Access store;

    public PublisherTrustController(Path dataDirectory) throws IOException {
        this(new PublisherKeyStore(dataDirectory.resolve("trusted-publishers")));
    }

    PublisherTrustController(PublisherKeyStore store) {
        this(new Access() {
            public List<PublisherKeyStore.PublisherEntry> listEntries() throws IOException { return store.listEntries(); }
            public PublisherKeyStore.PublisherEntry addFromInbox(String keyId, String alias) throws IOException { return store.addFromInbox(keyId, alias); }
            public PublisherKeyStore.PublisherEntry revoke(String keyId, String reason) throws IOException { return store.revoke(keyId, reason); }
        });
    }

    PublisherTrustController(Access store) { this.store = Objects.requireNonNull(store); }

    public boolean handle(CommandSender sender, String[] args) {
        if (!DesignCommandOutput.begin(sender, PERMISSION)) return true;
        try {
            if (args.length == 0 || (args.length == 1 || args.length == 2) && args[0].equalsIgnoreCase("list")) {
                int page = args.length == 2 ? DesignCommandOutput.page(args[1], MAX_PAGES) : 1;
                var entries = store.listEntries();
                int pages = DesignCommandOutput.pages(entries.size());
                if (page > pages) {
                    DesignCommandOutput.send(sender, PERMISSION, "页码超出范围：1–" + pages + "。");
                    return true;
                }
                if (entries.isEmpty()) {
                    DesignCommandOutput.send(sender, PERMISSION, "没有配置 publisher trust root。page=1/1");
                    return true;
                }
                var lines = new ArrayList<String>();
                lines.add("Publisher trust roots · total=" + entries.size() + " · page=" + page + "/" + pages);
                for (var entry : entries.subList((page - 1) * DesignCommandOutput.PAGE_SIZE,
                        Math.min(page * DesignCommandOutput.PAGE_SIZE, entries.size()))) {
                    if (entry.trusted()) {
                        lines.add("TRUSTED " + entry.keyId() + " sha256=" + entry.fingerprint());
                    } else {
                        lines.add("REVOKED " + entry.keyId() + " sha256=" + entry.fingerprint()
                                + " at=" + entry.revokedAt() + " reason=" + entry.reason());
                    }
                }
                if (page < pages) lines.add("下一页：/genesis design publishers list " + (page + 1));
                DesignCommandOutput.send(sender, PERMISSION, lines);
                return true;
            }
            if (args.length == 3 && args[0].equalsIgnoreCase("add")) {
                var entry = store.addFromInbox(args[1], args[2]);
                DesignCommandOutput.send(sender, PERMISSION, "Publisher trust root active " + entry.keyId() + " sha256=" + entry.fingerprint());
                return true;
            }
            if (args.length >= 3 && args[0].equalsIgnoreCase("revoke")) {
                String reason = String.join(" ", Arrays.copyOfRange(args, 2, args.length));
                var entry = store.revoke(args[1], reason);
                DesignCommandOutput.send(sender, PERMISSION, "Publisher trust root revoked " + entry.keyId() + " sha256=" + entry.fingerprint());
                return true;
            }
        } catch (IllegalArgumentException invalid) {
            DesignCommandOutput.send(sender, PERMISSION, "公钥参数无效，请检查 keyId、文件别名、撤销原因和页码（1–" + MAX_PAGES + "）。");
            return true;
        } catch (IOException | SecurityException failure) {
            DesignCommandOutput.send(sender, PERMISSION, "公钥操作未确认完成，请检查信任库并重试原命令。");
            return true;
        }
        DesignCommandOutput.send(sender, PERMISSION, USAGE,
                "Stage public PEM files under plugins/StarGenesis/publisher-inbox/<fileAlias>.pub.");
        return true;
    }

    public List<String> complete(CommandSender sender, String[] args) {
        if (!DesignCommandOutput.authorized(sender, PERMISSION)) return List.of();
        if (args.length == 1) return DesignCommandOutput.complete(List.of("list", "add", "revoke"), args[0]);
        if (args.length == 2 && args[0].equalsIgnoreCase("list"))
            return DesignCommandOutput.complete(List.of("1", "2", "3", "4", "5", "6", "7", "8"), args[1]);
        return List.of();
    }

    interface Access {
        List<PublisherKeyStore.PublisherEntry> listEntries() throws IOException;
        PublisherKeyStore.PublisherEntry addFromInbox(String keyId, String alias) throws IOException;
        PublisherKeyStore.PublisherEntry revoke(String keyId, String reason) throws IOException;
    }
}
