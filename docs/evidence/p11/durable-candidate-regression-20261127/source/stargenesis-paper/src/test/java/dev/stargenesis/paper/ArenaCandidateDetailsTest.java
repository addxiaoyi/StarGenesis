package dev.stargenesis.paper;

import dev.stargenesis.api.design.*;
import dev.stargenesis.design.ArenaRuleset;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class ArenaCandidateDetailsTest {
    private DesignMetadata metadata(int schema) {
        return new DesignMetadata(new DesignId("review:maximum"), schema, "1.0.0", new UUID(0, 1), "review-source", List.of(), "", new DesignPermissions(false, false, Set.of()));
    }

    @Test void fullFormatBudgetRemainsReachableAcrossAllDetailPages() {
        var editors = IntStream.range(1, 65).mapToObj(i -> new UUID(0, i + 100)).collect(Collectors.toSet());
        var dependencies = IntStream.range(0, 64).mapToObj(i -> new DesignDependency(new DesignId("review:source/" + i), "1.0.0", "a".repeat(64))).toList();
        var m = metadata(2);
        var metadata = new DesignMetadata(m.id(), 2, m.version(), m.author(), m.source(), dependencies, "", new DesignPermissions(true, false, editors));
        var teams = IntStream.range(0, 8).mapToObj(i -> new ArenaRuleset.Team("team" + i,
                IntStream.range(0, 16).mapToObj(x -> new ArenaRuleset.Cell(x, i)).toList())).toList();
        var obstacles = IntStream.range(0, 512).mapToObj(i -> new ArenaRuleset.Cell(i % 16, 16 + i / 16)).toList();
        var objectives = IntStream.range(0, 16).mapToObj(i -> new ArenaRuleset.Cell(i, 48)).toList();
        var victory = new ArenaRuleset.Victory(ArenaRuleset.Combination.ALL, List.of(
                new ArenaRuleset.Condition(ArenaRuleset.Metric.CONTROLLED_OBJECTIVES, 16),
                new ArenaRuleset.Condition(ArenaRuleset.Metric.OBJECTIVE_POINTS, 1152000)));
        // Inspect all representable fields, even if a stored candidate later fails semantic approval checks.
        var rules = new ArenaRuleset(metadata, 128, 128, 72000, 64, new ArenaRuleset.Layout(obstacles, teams, objectives), victory);
        var first = ArenaCandidateDetails.page(rules, 1); assertEquals(40, first.totalPages()); assertEquals(ArenaCandidateDetails.MAX_PAGES, first.totalPages());
        List<String> rows = new ArrayList<>();
        for (int page = 1; page <= first.totalPages(); page++) {
            var result = ArenaCandidateDetails.page(rules, page); assertTrue(result.rows().size() <= 20);
            assertEquals(799, result.totalRows()); rows.addAll(result.rows());
            assertThrows(UnsupportedOperationException.class, () -> result.rows().clear());
        }
        assertEquals(799, rows.size()); assertEquals(799, rows.stream().distinct().count());
        assertTrue(rows.contains("spawn=team7:16 x=15 y=7")); assertTrue(rows.contains("obstacle=512 x=15 y=47"));
        assertTrue(rows.contains("objective=16 x=15 y=48")); assertTrue(rows.contains("condition=OBJECTIVE_POINTS >= 1152000"));
        assertEquals(64, rows.stream().filter(r -> r.startsWith("editor=")).count());
        assertEquals(64, rows.stream().filter(r -> r.startsWith("dependency=")).count());
        assertThrows(IllegalArgumentException.class, () -> ArenaCandidateDetails.page(rules, 41));
    }

    @Test void legacyDetailsAndInvalidPagesNeverInventMapOrVictory() {
        var rules = new ArenaRuleset(metadata(1), 16, 16, 1200, 4);
        var page = ArenaCandidateDetails.page(rules, 1);
        assertEquals(4, page.totalRows()); assertEquals(1, page.totalPages());
        assertTrue(page.rows().contains("layout=none | victory=none | schema-2 upgrade is explicit"));
        assertFalse(page.rows().stream().anyMatch(r -> r.startsWith("spawn=") || r.startsWith("condition=")));
        for (int invalid : List.of(0, -1, 2, Integer.MAX_VALUE))
            assertThrows(IllegalArgumentException.class, () -> ArenaCandidateDetails.page(rules, invalid));
    }

    @Test void sourceControlsCannotForgeRowsAndEscapesRemainUnambiguous() {
        var m = metadata(1);
        var source = new DesignMetadata(m.id(), 1, m.version(), m.author(),
                "来源🌍\\u000a\n\r\t\u0000\u202e\u2028decision=APPROVE", m.dependencies(), "", m.permissions());
        var rules = new ArenaRuleset(source, 16, 16, 1200, 4);
        assertEquals("source=来源🌍\\\\u000a\\u000a\\u000d\\u0009\\u0000\\u202e\\u2028decision=APPROVE",
                ArenaCandidateDetails.page(rules, 1).rows().get(1));
    }
}
