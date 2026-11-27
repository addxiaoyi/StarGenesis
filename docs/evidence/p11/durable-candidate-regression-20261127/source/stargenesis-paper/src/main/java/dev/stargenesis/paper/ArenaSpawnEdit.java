package dev.stargenesis.paper;

import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.ArenaRulesetEditorSession;

/** A bounded edit to the player's draft; preview/save retain the full arena validation gate. */
record ArenaSpawnEdit(String team, int slot, ArenaRuleset.Cell cell) {
    static ArenaSpawnEdit parse(String[] args) {
        if (args.length < 2 || !args[1].equalsIgnoreCase("spawn"))
            throw new IllegalArgumentException(usage());
        boolean remove = args.length == 5 && args[2].equalsIgnoreCase("remove");
        if (!remove && args.length != 6) throw new IllegalArgumentException(usage());
        String team = args[remove ? 3 : 2];
        if (!team.matches("[a-z][a-z0-9_-]{0,23}"))
            throw new IllegalArgumentException("队伍名须以小写字母开头，只含小写字母、数字、_ 或 -，最多 24 字符。");
        int slot = number(args[remove ? 4 : 3], 1, ArenaRuleset.MAX_TEAM_SPAWNS);
        return new ArenaSpawnEdit(team, slot, remove ? null : new ArenaRuleset.Cell(
                number(args[4], 0, ArenaRuleset.MAX_DIMENSION - 1),
                number(args[5], 0, ArenaRuleset.MAX_DIMENSION - 1)));
    }

    private static int number(String value, int minimum, int maximum) {
        if (!value.matches("0|[1-9][0-9]{0,2}"))
            throw new IllegalArgumentException("编号和坐标须为范围内的十进制整数。");
        int parsed = Integer.parseInt(value);
        if (parsed < minimum || parsed > maximum)
            throw new IllegalArgumentException("数值须在 " + minimum + ".." + maximum + " 内。");
        return parsed;
    }

    void apply(ArenaRulesetEditorSession session) {
        if (cell == null) session.removeSpawn(team, slot);
        else session.putSpawn(team, slot, cell);
    }

    static String usage() {
        return "用法：/genesis arena spawn <队伍> <出生位> <x> <y> 或 /genesis arena spawn remove <队伍> <出生位>";
    }
}
