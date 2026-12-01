package dev.stargenesis.paper;

import dev.stargenesis.design.ArenaRuleset;

import java.util.ArrayList;
import java.util.List;

/** Every stored arena field can be inspected in bounded, read-only chat pages. */
final class ArenaCandidateDetails {
    static final int PAGE_SIZE = 20;
    static final int MAX_PAGES = Math.ceilDiv(5 + 64 + 64
            + ArenaRuleset.MAX_TEAMS * (1 + ArenaRuleset.MAX_TEAM_SPAWNS)
            + ArenaRuleset.MAX_OBSTACLES + ArenaRuleset.MAX_OBJECTIVES + ArenaRuleset.Metric.values().length, PAGE_SIZE);

    private ArenaCandidateDetails() { }

    static Page page(ArenaRuleset ruleset, int page) {
        if (page < 1 || page > MAX_PAGES) throw new IllegalArgumentException("Arena candidate page is outside the detail limit");
        var metadata = ruleset.metadata();
        int first = (page - 1) * PAGE_SIZE;
        int totalRows = 0;
        var rows = new ArrayList<String>(PAGE_SIZE);
        if (onPage(totalRows++, first)) rows.add("schema=" + metadata.schemaVersion() + " | width=" + ruleset.width() + " | height=" + ruleset.height()
                + " | durationSteps=" + ruleset.durationSteps() + " | unitBudget=" + ruleset.unitBudget());
        if (onPage(totalRows++, first)) rows.add("source=" + sourceText(metadata.source()));
        if (onPage(totalRows++, first)) rows.add("publicRead=" + metadata.permissions().publicRead() + " | allowClone=" + metadata.permissions().allowClone()
                + " | editors=" + metadata.permissions().editors().size() + " | dependencies=" + metadata.dependencies().size());
        for (var editor : metadata.permissions().editors().stream().sorted(RelayRetryTiming::compareIds).toList()) {
            if (onPage(totalRows++, first)) rows.add("editor=" + editor);
        }
        for (var dependency : metadata.dependencies()) {
            if (onPage(totalRows++, first)) rows.add("dependency=" + dependency.id().value() + "@"
                    + dependency.version() + " #" + dependency.hash());
        }
        if (ruleset.layout() == null) {
            if (onPage(totalRows++, first)) rows.add("layout=none | victory=none | schema-2 upgrade is explicit");
        } else {
            var layout = ruleset.layout();
            if (onPage(totalRows++, first)) rows.add("layout | teams=" + layout.teams().size() + " | spawns="
                    + layout.teams().stream().mapToInt(team -> team.spawns().size()).sum()
                    + " | obstacles=" + layout.obstacles().size() + " | objectives=" + layout.objectives().size());
            if (onPage(totalRows++, first)) rows.add("victory=" + ruleset.victory().combination());
            for (var condition : ruleset.victory().conditions()) {
                if (onPage(totalRows++, first)) rows.add("condition=" + condition.metric() + " >= " + condition.threshold());
            }
            for (ArenaRuleset.Team team : layout.teams()) {
                if (onPage(totalRows++, first)) rows.add("team=" + team.id() + " | spawns=" + team.spawns().size());
                for (int i = 0; i < team.spawns().size(); i++) {
                    if (onPage(totalRows++, first)) rows.add("spawn=" + team.id() + ":" + (i + 1) + " " + cell(team.spawns().get(i)));
                }
            }
            for (int i = 0; i < layout.obstacles().size(); i++) {
                if (onPage(totalRows++, first)) rows.add("obstacle=" + (i + 1) + " " + cell(layout.obstacles().get(i)));
            }
            for (int i = 0; i < layout.objectives().size(); i++) {
                if (onPage(totalRows++, first)) rows.add("objective=" + (i + 1) + " " + cell(layout.objectives().get(i)));
            }
        }
        int pages = Math.max(1, Math.ceilDiv(totalRows, PAGE_SIZE));
        if (page > pages) throw new IllegalArgumentException("Arena candidate page must be within 1.." + pages);
        return new Page(page, pages, totalRows, rows);
    }

    private static boolean onPage(int row, int first) { return row >= first && row < first + PAGE_SIZE; }

    private static String cell(ArenaRuleset.Cell cell) { return "x=" + cell.x() + " y=" + cell.y(); }

    /** Source is authored text; keep control characters from creating extra lines or hiding labels. */
    private static String sourceText(String source) {
        var text = new StringBuilder();
        source.codePoints().forEach(codePoint -> {
            if (codePoint == '\\') text.append("\\\\");
            else if (Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT
                    || codePoint == 0x2028 || codePoint == 0x2029)
                text.append(String.format(java.util.Locale.ROOT, "\\u%04x", codePoint));
            else text.appendCodePoint(codePoint);
        });
        return text.toString();
    }

    record Page(int page, int totalPages, int totalRows, List<String> rows) {
        Page { rows = List.copyOf(rows); }
    }
}
