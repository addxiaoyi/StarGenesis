package dev.stargenesis.paper.instrument;

import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

public final class InstrumentController implements AutoCloseable {
    private static final List<String> ACTIONS = List.of("status", "open", "play", "playing", "pause", "seek", "stop");
    private static final String USAGE = "/genesis instrument status · open · play [part] · playing · pause · seek <measure:0–9999> · stop";
    private final Plugin plugin;
    private final QlInstrumentsBridge bridge;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ThreadLocal<Boolean> busy = new ThreadLocal<>();

    public InstrumentController(Plugin plugin) { this(plugin, new QlInstrumentsBridge(plugin)); }

    InstrumentController(Plugin plugin, QlInstrumentsBridge bridge) {
        this.plugin = Objects.requireNonNull(plugin);
        this.bridge = Objects.requireNonNull(bridge);
    }

    public boolean handle(CommandSender sender, String[] args) {
        if (closed.get() || Boolean.TRUE.equals(busy.get())) return true;
        busy.set(true);
        InstrumentAccess access = null;
        try {
            String[] arguments = args == null || args.length > 2 ? null : args.clone();
            if (!(sender instanceof Player player)) {
                if (!closed.get() && plugin.isEnabled() && sender.hasPermission(InstrumentAccess.PERMISSION)
                        && !closed.get() && plugin.isEnabled() && sender.hasPermission(InstrumentAccess.PROVIDER_PERMISSION)
                        && !closed.get() && plugin.isEnabled())
                    sender.sendMessage("乐器命令需要当前在线玩家，在所属区域执行。");
                return true;
            }
            access = new InstrumentAccess(plugin, player, closed::get);
            if (!access.allowed()) { access.denied(); return true; }
            Request request = parse(arguments);
            if (request == null) {
                access.send(USAGE);
                access.send("曲谱编辑通过 open 打开上游界面；不提供作品ID访问或个人曲库。seek 从第0小节开始计数。");
                return true;
            }
            Object result = bridge.execute(request.operation(), player, access.playerId(), request.part(),
                    request.measure(), access::require, access::requireConnected);
            access.send(switch (request.operation()) {
                case STATUS -> "QLInstruments API可用 · version=" + QlInstrumentsBridge.VERSION
                        + " · source=" + QlInstrumentsBridge.SOURCE.substring(0, 12) + " · 尚未表示实服验收完成";
                case OPEN -> "REQUESTED：已请求打开当前主手曲谱，上游继续校验物品与作者。";
                case PLAY -> "REQUESTED：已提交当前手持演奏请求，尚未确认开始。";
                case PLAYING -> "当前玩家 playing=" + result;
                case PAUSE -> "已提交当前玩家演奏的暂停/恢复操作。";
                case SEEK -> "已提交演奏跳转 · zeroBasedMeasure=" + request.measure();
                case STOP -> "已请求停止当前演奏；尚在加载的演奏请求仍可能随后开始。";
            });
        } catch (RuntimeException | LinkageError unavailable) {
            if (access != null) access.send("乐器操作未确认完成：接口不可用、权限或连接已改变（"
                    + unavailable.getClass().getSimpleName().substring(0, Math.min(48, unavailable.getClass().getSimpleName().length())) + "）。");
        } finally { busy.remove(); }
        return true;
    }

    public List<String> complete(CommandSender sender, String[] args) {
        if (closed.get() || Boolean.TRUE.equals(busy.get())) return List.of();
        busy.set(true);
        try {
            String[] arguments = args == null || args.length > 1 ? null : args.clone();
            if (!(sender instanceof Player player) || arguments == null || arguments.length != 1
                    || arguments[0] == null || arguments[0].length() > 16) return List.of();
            var access = new InstrumentAccess(plugin, player, closed::get);
            access.require();
            String prefix = arguments[0].toLowerCase(Locale.ROOT);
            List<String> result = ACTIONS.stream().filter(action -> action.startsWith(prefix)).toList();
            access.require();
            return result;
        } catch (RuntimeException | LinkageError unavailable) { return List.of(); }
        finally { busy.remove(); }
    }

    private record Request(QlInstrumentsBridge.Operation operation, String part, int measure) { }

    private static Request parse(String[] args) {
        if (args == null || args.length < 1 || args.length > 2) return null;
        for (String argument : args) if (argument == null || argument.isBlank() || argument.length() > 64) return null;
        String action = args[0].toLowerCase(Locale.ROOT);
        if (!ACTIONS.contains(action)) return null;
        String part = "";
        int measure = 0;
        if (action.equals("seek")) {
            if (args.length != 2 || !args[1].matches("[0-9]{1,4}")) return null;
            measure = Integer.parseInt(args[1]);
        } else if (action.equals("play")) {
            if (args.length == 2) {
                if (!args[1].matches("[A-Za-z0-9_.:-]{1,64}")) return null;
                part = args[1];
            }
        } else if (args.length != 1) return null;
        return new Request(QlInstrumentsBridge.Operation.valueOf(action.toUpperCase(Locale.ROOT)), part, measure);
    }

    @Override public void close() {
        closed.set(true);
        bridge.close();
    }
}
