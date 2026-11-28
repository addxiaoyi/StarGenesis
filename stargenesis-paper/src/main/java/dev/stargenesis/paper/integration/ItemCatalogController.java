package dev.stargenesis.paper.integration;

import dev.stargenesis.integrations.ItemCatalog;
import dev.stargenesis.integrations.ItemPayload;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;

import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

/** Operator queries copy metadata or the sender's own held stack; no inventory writes. */
public final class ItemCatalogController {
    private final Supplier<ItemCatalog> catalog;
    private final Function<Player, ItemPayload> held;
    private final Plugin plugin;

    public ItemCatalogController(Supplier<ItemCatalog> catalog, Function<Player, ItemPayload> held) {
        this.catalog = Objects.requireNonNull(catalog);
        this.held = Objects.requireNonNull(held);
        this.plugin = null;
    }
    public ItemCatalogController(Plugin plugin, Supplier<ItemCatalog> catalog) {
        this.plugin = Objects.requireNonNull(plugin); this.catalog = Objects.requireNonNull(catalog); this.held = null;
    }
    public boolean handle(CommandSender sender, String[] args) {
        var access = CatalogCommandAccess.begin(sender, "stargenesis.items", plugin);
        if (access == null) return true;
        String action = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        if (!(args.length == 1 && (action.equals("status") || action.equals("held")))
                && !(args.length == 2 && action.equals("inspect"))) {
            access.send("/genesis item status · inspect <namespace:item> · held"); return true;
        }
        try {
            if (action.equals("held")) {
                if (!(sender instanceof Player player)) { access.send("手持物品查询需要在线玩家。"); return true; }
                var snapshot = access.read(() -> held == null ? captureHeld(player, access) : held.apply(player));
                access.send("手持物品 " + snapshot.itemId() + " · amount=" + snapshot.amount()
                        + " · material=" + snapshot.material() + " · bytes=" + snapshot.size()
                        + " · sha256=" + snapshot.sha256());
                return true;
            }
            if (action.equals("inspect")) ItemCatalog.requireId(args[1]);
            var service = access.read(catalog);
            if (service == null) { access.send("物品桥接未安装或已停用。"); return true; }
            if (action.equals("status")) {
                String provider = access.read(service::integrationId);
                int loaded = access.read(service::loadedItems);
                access.send("物品桥接可用 · provider=" + provider + " · loaded=" + loaded);
            }
            else {
                var result = access.read(() -> service.inspect(args[1]));
                if (result.isEmpty()) access.send("物品尚未加载：" + args[1]);
                else {
                    var item = result.orElseThrow();
                    access.send("物品 " + item.id() + " · material=" + item.material() + " · vanillaOverride=" + item.vanillaOverride());
                    access.send("标签数量=" + item.tags().size() + " · " + String.join(", ", item.tags().stream().limit(16).toList()));
                }
            }
        } catch (RuntimeException | LinkageError unavailable) {
            access.send("物品桥接暂不可用：" + unavailable.getClass().getSimpleName());
        }
        return true;
    }

    private ItemPayload captureHeld(Player player, CatalogCommandAccess access) {
        var registration = access.read(() -> plugin.getServer().getServicesManager().getRegistration(ItemStackBridge.class));
        requireBridge(registration, access);
        var inventory = access.read(player::getInventory);
        var stack = access.read(inventory::getItemInMainHand);
        requireBridge(registration, access);
        var snapshot = access.read(() -> registration.getProvider().capture(stack));
        requireBridge(registration, access);
        return snapshot;
    }

    private void requireBridge(RegisteredServiceProvider<ItemStackBridge> registration, CatalogCommandAccess access) {
        if (registration == null || !access.read(() -> registration.getPlugin().isEnabled())
                || access.read(() -> plugin.getServer().getServicesManager().getRegistration(ItemStackBridge.class)) != registration)
            throw new IllegalStateException("Item bridge is unavailable or changed");
    }
}
