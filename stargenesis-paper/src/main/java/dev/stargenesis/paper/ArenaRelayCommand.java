package dev.stargenesis.paper;

import dev.stargenesis.sim.ArenaMatchWorld.Action;

import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/** A finite command grammar. Delayed roster operations must name the observed room revision. */
record ArenaRelayCommand(String verb, UUID roomId, long expected, String slot, UUID target,
                         Action action, int page, Viewport viewport, List<String> arguments) {
    private static final Pattern SLOT = Pattern.compile("[a-z][a-z0-9_-]{0,31}:[1-9][0-9]?");
    private static final Pattern NONNEGATIVE_INTEGER = Pattern.compile("0|[1-9][0-9]{0,18}");

    static ArenaRelayCommand parse(List<String> arguments) {
        List<String> args = List.copyOf(arguments);
        if (args.isEmpty()) throw new IllegalArgumentException(usage());
        String verb = args.getFirst();
        if (verb.equals("rooms") && (args.size() == 1 || args.size() == 2))
            return new ArenaRelayCommand(verb, null, 0, null, null, null,
                    args.size() == 1 ? 1 : (int) number(args.get(1), 1, ArenaMatchService.MAX_ROOM_PAGES), null, args);
        if (args.size() < 2) throw new IllegalArgumentException(usage());
        UUID room = uuid(args.get(1));
        if (verb.equals("roster") && (args.size() == 2 || args.size() == 3))
            return new ArenaRelayCommand(verb, room, 0, null, null, null,
                    args.size() == 2 ? 1 : rosterPage(args.get(2)), null, args);
        if ((verb.equals("match") || verb.equals("spectate")) && args.size() == 2)
            return new ArenaRelayCommand(verb, room, 0, null, null, null, 0, null, args);
        if (verb.equals("spectate") && args.size() == 4)
            return new ArenaRelayCommand(verb, room, 0, null, null, null, 0,
                    new Viewport(coordinate(args.get(2)), coordinate(args.get(3))), args);
        if (verb.equals("act") && args.size() == 4)
            return new ArenaRelayCommand(verb, room, number(args.get(2), 0, 72_000), null, null,
                    ArenaMatchService.parseAction(args.get(3)), 0, null, args);
        if (args.size() >= 3) {
            long revision = number(args.get(2), 0, Long.MAX_VALUE - 1);
            if (verb.equals("join") && args.size() == 4 && SLOT.matcher(args.get(3)).matches())
                return new ArenaRelayCommand(verb, room, revision, args.get(3), null, null, 0, null, args);
            if (verb.equals("kick") && args.size() == 4)
                return new ArenaRelayCommand(verb, room, revision, null, uuid(args.get(3)), null, 0, null, args);
            if (List.of("ready", "leave", "stop").contains(verb) && args.size() == 3)
                return new ArenaRelayCommand(verb, room, revision, null, null, null, 0, null, args);
        }
        throw new IllegalArgumentException(usage());
    }

    record Viewport(int x, int y) { }

    static int coordinate(String value) {
        return (int) number(value, 0, dev.stargenesis.design.ArenaRuleset.MAX_DIMENSION - 1);
    }

    static int rosterPage(String value) {
        return (int) number(value, 1, ArenaMatchService.MAX_ROSTER_PAGES);
    }

    private static UUID uuid(String value) {
        UUID id = UUID.fromString(value);
        if (!id.toString().equals(value)) throw new IllegalArgumentException("Use a canonical room/player UUID");
        return id;
    }

    private static long number(String value, long min, long max) {
        if (!NONNEGATIVE_INTEGER.matcher(value).matches()) throw new IllegalArgumentException("Invalid nonnegative integer");
        long parsed = Long.parseLong(value);
        if (parsed < min || parsed > max) throw new IllegalArgumentException("Number outside allowed range");
        return parsed;
    }

    static String usage() {
        return "rooms [page] | match <room> | roster <room> [page] | spectate <room> [x y] | join <room> <revision> <slot> | "
                + "ready/leave/stop <room> <revision> | kick <room> <revision> <player-uuid> | act <room> <tick> <action>";
    }
}
