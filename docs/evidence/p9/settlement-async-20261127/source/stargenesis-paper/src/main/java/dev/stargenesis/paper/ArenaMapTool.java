package dev.stargenesis.paper;

import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.ArenaRulesetEditorSession;

import java.util.ArrayList;
import java.util.List;

/** Stable team/slot identities keep selections independent of their positions in the palette. */
record ArenaMapTool(Kind kind, String team, int slot) {
    enum Kind { OBSTACLE, OBJECTIVE, SPAWN }
    static final int PAGE_SIZE = 45;
    static final ArenaMapTool OBSTACLE = new ArenaMapTool(Kind.OBSTACLE, "", 0);
    static final ArenaMapTool OBJECTIVE = new ArenaMapTool(Kind.OBJECTIVE, "", 0);

    static List<ArenaMapTool> all(ArenaRuleset ruleset) {
        List<ArenaMapTool> tools = new ArrayList<>(List.of(OBSTACLE, OBJECTIVE));
        if (ruleset.layout() != null) for (var team : ruleset.layout().teams()) {
            int slots = Math.min(ArenaRuleset.MAX_TEAM_SPAWNS, team.spawns().size() + 1);
            for (int slot = 1; slot <= slots; slot++) tools.add(new ArenaMapTool(Kind.SPAWN, team.id(), slot));
        }
        return List.copyOf(tools);
    }

    String label() {
        return switch (kind) {
            case OBSTACLE -> "障碍";
            case OBJECTIVE -> "目标";
            case SPAWN -> team + " 出生位 " + slot;
        };
    }

    ArenaRuleset.Cell existingCell(ArenaRuleset ruleset) {
        if (kind != Kind.SPAWN || ruleset.layout() == null) return null;
        return ruleset.layout().teams().stream().filter(value -> value.id().equals(team))
                .filter(value -> slot <= value.spawns().size()).map(value -> value.spawns().get(slot - 1))
                .findFirst().orElse(null);
    }

    void apply(ArenaRulesetEditorSession session, ArenaRuleset.Cell cell) {
        switch (kind) {
            case OBSTACLE -> session.toggleObstacle(cell);
            case OBJECTIVE -> session.toggleObjective(cell);
            case SPAWN -> session.putSpawn(team, slot, cell);
        }
    }
}
