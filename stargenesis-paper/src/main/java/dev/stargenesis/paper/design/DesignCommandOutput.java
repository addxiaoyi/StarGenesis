package dev.stargenesis.paper.design;

import org.bukkit.command.CommandSender;
import java.util.List;
import java.util.Locale;

/** Bounded synchronous command responses; authorization is rechecked before each line. */
final class DesignCommandOutput {
    static final int PAGE_SIZE = 8;
    private DesignCommandOutput() { }

    static boolean authorized(CommandSender sender, String permission) {
        try { return sender.hasPermission(permission); }
        catch (RuntimeException | LinkageError unavailable) { return false; }
    }

    static boolean begin(CommandSender sender, String permission) {
        if (authorized(sender, permission)) return true;
        deliver(sender, "StarGenesis: permission denied (" + permission + ")");
        return false;
    }

    static void send(CommandSender sender, String permission, String... lines) {
        send(sender, permission, List.of(lines));
    }

    static void send(CommandSender sender, String permission, List<String> lines) {
        for (String line : lines) {
            if (!authorized(sender, permission) || !deliver(sender, line)) break;
        }
    }

    static boolean deliver(CommandSender sender, String line) {
        try { sender.sendMessage(text(line)); return true; }
        catch (RuntimeException | LinkageError unavailable) { return false; }
    }

    static int page(String raw, int maximum) {
        if (raw == null || !raw.matches("[1-9][0-9]{0,2}")) throw new IllegalArgumentException("Invalid page");
        int page = Integer.parseInt(raw);
        if (page > maximum) throw new IllegalArgumentException("Page exceeds capacity");
        return page;
    }

    static void boundedArguments(String[] args) {
        if (args.length > 260) throw new IllegalArgumentException("Too many arguments");
        int length = 0;
        for (String arg : args) {
            if (arg == null || arg.length() > 1024) throw new IllegalArgumentException("Invalid argument length");
            length += arg.length() + 1;
            if (length > 1024) throw new IllegalArgumentException("Command arguments exceed budget");
        }
    }

    static int pages(int entries) { return Math.max(1, (entries + PAGE_SIZE - 1) / PAGE_SIZE); }

    static List<String> complete(List<String> options, String prefix) {
        String normalized = prefix.toLowerCase(Locale.ROOT);
        return options.stream().filter(value -> value.startsWith(normalized)).limit(PAGE_SIZE).toList();
    }

    static String text(String value) {
        StringBuilder result = new StringBuilder();
        int count = 0;
        for (int offset = 0; offset < value.length();) {
            if (count++ == 511) { result.append('…'); break; }
            int point = value.codePointAt(offset);
            offset += Character.charCount(point);
            int type = Character.getType(point);
            result.appendCodePoint(Character.isISOControl(point) || type == Character.FORMAT
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR || point == '§' ? ' ' : point);
        }
        return result.toString();
    }
}
