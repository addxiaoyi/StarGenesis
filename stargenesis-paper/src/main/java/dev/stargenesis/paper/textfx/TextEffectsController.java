package dev.stargenesis.paper.textfx;

import dev.stargenesis.paper.runtime.CommandText;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Optional recipient-aware text effects, without parsing templates or delivering resource packs. */
public final class TextEffectsController implements AutoCloseable {
    public enum NotificationResult { FALLBACK, SENT, CANCELLED }

    private static final String USAGE = "/genesis textfx status · list · preview <id>";
    private static final String PREVIEW = "StarGenesis · 文字特效预览";
    private final Plugin host;
    private final String notificationEffectId;
    private final Map<CommandSender, Invocation> invocations = new IdentityHashMap<>();
    private final ThreadLocal<Invocation> threadInvocation = new ThreadLocal<>();
    private volatile boolean closed;

    private static final class Invocation { private volatile boolean valid = true; }

    public TextEffectsController(Plugin host) { this(host, null); }

    public TextEffectsController(Plugin host, String notificationEffectId) {
        this.host = Objects.requireNonNull(host);
        if (notificationEffectId != null && !notificationEffectId.isEmpty() && !NodeTextEffectsBridge.validId(notificationEffectId))
            throw new IllegalArgumentException("Invalid notification effect ID");
        this.notificationEffectId = notificationEffectId == null || notificationEffectId.isEmpty() ? null : notificationEffectId;
    }

    public NotificationResult sendNotification(CommandSender recipient, String plainText, BooleanSupplier authorized, BooleanSupplier active) {
        Objects.requireNonNull(recipient);
        Objects.requireNonNull(plainText);
        Objects.requireNonNull(authorized);
        Objects.requireNonNull(active);
        if (closed) return NotificationResult.CANCELLED;
        var invocation = begin(recipient);
        if (invocation == null) return NotificationResult.CANCELLED;
        try {
            if (notificationEffectId == null || !(recipient instanceof org.bukkit.entity.Player)) return NotificationResult.FALLBACK;
            String line = CommandText.plainLine(plainText);
            var access = TextEffectsCommandAccess.begin(host, recipient,
                    () -> !closed && invocation.valid && active.getAsBoolean(), authorized);
            if (access == null) return NotificationResult.CANCELLED;
            try {
                var bridge = NodeTextEffectsBridge.discover(access);
                if (bridge == null) return access.allowed() ? NotificationResult.FALLBACK : NotificationResult.CANCELLED;
                if (!bridge.ids().contains(notificationEffectId))
                    return access.allowed() ? NotificationResult.FALLBACK : NotificationResult.CANCELLED;
                boolean animated = bridge.animated(access.viewer());
                String color = bridge.color(notificationEffectId, animated);
                return access.send(Component.text(line).color(TextColor.fromHexString(color)), bridge::requireCurrent)
                        ? NotificationResult.SENT : NotificationResult.CANCELLED;
            } catch (RuntimeException | LinkageError unavailable) {
                return access.allowed() ? NotificationResult.FALLBACK : NotificationResult.CANCELLED;
            }
        } finally { end(recipient, invocation); }
    }

    private synchronized Invocation begin(CommandSender sender) {
        if (closed || sender == null) return null;
        var thread = threadInvocation.get();
        if (thread != null) { thread.valid = false; return null; }
        var previous = invocations.get(sender);
        if (previous != null) { previous.valid = false; return null; }
        var invocation = new Invocation();
        invocations.put(sender, invocation);
        threadInvocation.set(invocation);
        return invocation;
    }

    private synchronized void end(CommandSender sender, Invocation invocation) {
        if (invocations.get(sender) == invocation) invocations.remove(sender);
        invocation.valid = false;
        if (threadInvocation.get() == invocation) threadInvocation.remove();
    }

    public boolean handle(CommandSender sender, String[] args) {
        String[] arguments = args == null || args.length > 2 ? null : args.clone();
        var invocation = begin(sender);
        if (invocation == null) return true;
        try {
            var access = TextEffectsCommandAccess.begin(host, sender, () -> !closed && invocation.valid);
            if (access == null) return true;
            if (!validArgs(arguments)) { access.send(USAGE); return true; }
            String action = arguments.length == 0 ? "help" : arguments[0].toLowerCase(Locale.ROOT);
            String effectId = arguments.length == 2 ? arguments[1] : null;
            if (!(arguments.length == 1 && (action.equals("status") || action.equals("list")))
                    && !(action.equals("preview") && NodeTextEffectsBridge.validId(effectId))) {
                access.send(USAGE); return true;
            }
            if (action.equals("preview") && access.viewer() == null) {
                access.send("文字特效预览需要当前在线玩家。"); return true;
            }
            try {
                var bridge = NodeTextEffectsBridge.discover(access);
                if (bridge == null) { access.send("文字特效桥接未安装或已停用；普通文本输出不受影响。"); return true; }
                var ids = bridge.ids();
                if (action.equals("status")) {
                    boolean animated = bridge.animated(access.viewer());
                    access.send("文字特效可用 · provider=NodeMCTextEffects 1.0.0 · loaded=" + ids.size()
                            + " · motion=" + (animated ? "animated" : "static"), bridge::requireCurrent);
                } else if (action.equals("list")) {
                    for (int index = 0; index < ids.size(); index += 8) {
                        access.send("文字特效 " + String.join(", ", ids.subList(index, Math.min(ids.size(), index + 8))), bridge::requireCurrent);
                    }
                } else if (!ids.contains(effectId)) {
                    access.send("未知文字特效；使用 /genesis textfx list 查看可用 ID。", bridge::requireCurrent);
                } else {
                    boolean animated = bridge.animated(access.viewer());
                    String color = bridge.color(effectId, animated);
                    var component = Component.text(CommandText.plainLine(PREVIEW)).color(TextColor.fromHexString(color));
                    access.send(component, bridge::requireCurrent);
                }
            } catch (RuntimeException | LinkageError unavailable) {
                access.send("文字特效桥接暂不可用；普通文本输出不受影响。");
            }
        } finally { end(sender, invocation); }
        return true;
    }

    public List<String> complete(CommandSender sender, String[] args) {
        String[] arguments = args == null || args.length > 2 ? null : args.clone();
        var invocation = begin(sender);
        if (invocation == null) return List.of();
        try {
            var access = TextEffectsCommandAccess.begin(host, sender, () -> !closed && invocation.valid);
            if (access == null || !validArgs(arguments)) return List.of();
            if (arguments.length <= 1) {
                String prefix = arguments.length == 0 ? "" : arguments[0].toLowerCase(Locale.ROOT);
                var result = List.of("status", "list", "preview").stream().filter(value -> value.startsWith(prefix)).toList();
                return access.allowed() ? result : List.of();
            }
            if (arguments.length != 2 || !arguments[0].equalsIgnoreCase("preview") || access.viewer() == null) return List.of();
            String prefix = arguments[1];
            var bridge = NodeTextEffectsBridge.discover(access);
            if (bridge == null) return List.of();
            var result = bridge.ids().stream().filter(id -> id.startsWith(prefix)).toList();
            return access.validate(bridge::requireCurrent) ? result : List.of();
        } catch (RuntimeException | LinkageError unavailable) { return List.of(); }
        finally { end(sender, invocation); }
    }

    private static boolean validArgs(String[] args) {
        if (args == null || args.length > 2) return false;
        for (String value : args) if (value == null || value.length() > 32) return false;
        return true;
    }

    @Override public synchronized void close() {
        closed = true;
        for (var invocation : invocations.values()) invocation.valid = false;
        invocations.clear();
    }
}
