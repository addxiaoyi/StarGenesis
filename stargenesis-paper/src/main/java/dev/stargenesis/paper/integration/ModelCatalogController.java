package dev.stargenesis.paper.integration;

import dev.stargenesis.integrations.ModelCatalog;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;

import java.util.Locale;
import java.util.Objects;
import java.util.function.Supplier;

/** Synchronous read-only command. A service lookup on every request avoids stale providers. */
public final class ModelCatalogController {
    private final Supplier<ModelCatalog> catalog;
    private final Plugin plugin;

    public ModelCatalogController(Supplier<ModelCatalog> catalog) { this(null, catalog); }
    public ModelCatalogController(Plugin plugin, Supplier<ModelCatalog> catalog) {
        this.plugin = plugin; this.catalog = Objects.requireNonNull(catalog);
    }

    public boolean handle(CommandSender sender, String[] args) {
        var access = CatalogCommandAccess.begin(sender, "stargenesis.models", plugin);
        if (access == null) return true;
        String action = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        if (!(action.equals("status") && args.length == 1)
                && !(action.equals("inspect") && args.length == 2)) {
            access.send("/genesis model status · /genesis model inspect <model ID>");
            return true;
        }
        try {
            if (action.equals("inspect")) ModelCatalog.requireId(args[1]);
            ModelCatalog service = access.read(catalog);
            if (service == null) {
                access.send("模型查询桥接未安装或已停用。");
                return true;
            }
            if (action.equals("status")) {
                String provider = access.read(service::integrationId);
                int loaded = access.read(service::loadedModels);
                access.send("模型查询可用 · provider=" + provider + " · loaded=" + loaded);
            } else {
                var result = access.read(() -> service.inspect(args[1]));
                if (result.isEmpty()) access.send("模型尚未加载：" + args[1]);
                else {
                    var model = result.get();
                    access.send("模型 " + model.id() + " · scale=" + model.scale() + " · bones=" + model.bones()
                            + " · hitbox=" + model.hitboxWidth() + "x" + model.hitboxHeight());
                    access.send("动画数量=" + model.animations().size() + " · "
                            + String.join(", ", model.animations().stream().limit(16).toList()));
                }
            }
        } catch (RuntimeException | LinkageError failure) {
            access.send("模型查询暂不可用：" + failure.getClass().getSimpleName());
        }
        return true;
    }
}
