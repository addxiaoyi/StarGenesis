package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignKind;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.entity.Player;

import java.io.IOException;

/** Read-only discovery. Suggested clones still enter the existing confirmation and validation flow. */
final class DesignLibraryCommands {
    private final DesignLibraryCatalog catalog;

    DesignLibraryCommands(DesignLibraryCatalog catalog) { this.catalog = catalog; }

    void execute(Player player, DesignKind kind, String page) {
        String command = DesignLibraryCatalog.command(kind);
        if (!player.hasPermission("stargenesis." + command)) {
            player.sendMessage(Component.text("StarGenesis: permission denied (stargenesis." + command + ")"));
            return;
        }
        final int number;
        try { number = DesignLibraryCatalog.parsePage(page); }
        catch (IllegalArgumentException failure) {
            player.sendMessage(Component.text(failure.getMessage()));
            return;
        }
        final DesignLibraryCatalog.Page result;
        try { result = catalog.page(player.getUniqueId(), kind, number); }
        catch (DesignLibraryCatalog.PageOutOfRangeException failure) {
            player.sendMessage(Component.text(failure.getMessage()));
            return;
        }
        catch (IOException | IllegalArgumentException | IllegalStateException | SecurityException failure) {
            // Storage failures expose no private metadata, paths, keys or partial counts.
            player.sendMessage(Component.text("设计目录暂不可用，请联系管理员检查归档与作者信任。"));
            return;
        }
        player.sendMessage(Component.text((kind == DesignKind.BLUEPRINT ? "蓝图" : "行为图")
                + "设计目录 " + result.number() + "/" + result.pages() + " | 可见设计 " + result.total()));
        for (var entry : result.entries()) {
            Component row = Component.text(entry.label())
                    .hoverEvent(Component.text("内容 SHA-256 " + entry.contentHash()));
            if (entry.cloneable()) row = row.append(Component.text(" [复制到草稿]")
                    .clickEvent(ClickEvent.suggestCommand(entry.cloneCommand(kind))));
            player.sendMessage(row);
        }
        String prefix = "/genesis " + command + " library ";
        if (result.number() > 1) player.sendMessage(Component.text("[上一页]")
                .clickEvent(ClickEvent.runCommand(prefix + (result.number() - 1))));
        if (result.number() < result.pages()) player.sendMessage(Component.text("[下一页]")
                .clickEvent(ClickEvent.runCommand(prefix + (result.number() + 1))));
    }
}
