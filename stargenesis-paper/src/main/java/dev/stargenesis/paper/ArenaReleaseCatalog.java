package dev.stargenesis.paper;

import dev.stargenesis.design.ArenaRuleset;

import java.io.IOException;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;

/** A read-only, actor-specific page derived from one validated release snapshot. */
final class ArenaReleaseCatalog {
    static final int PAGE_SIZE = 20;
    static final int MAX_PAGES = Math.ceilDiv(PublishedDesignStore.MAX_RELEASES, PAGE_SIZE);

    private ArenaReleaseCatalog() { }

    static int parsePage(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,2}"))
            throw new IllegalArgumentException("规则目录页码须为 1.." + MAX_PAGES + " 的整数。");
        int page = Integer.parseInt(value);
        requirePage(page);
        return page;
    }

    static Page page(List<ArenaRuleset> releases, UUID actor, int page) throws IOException {
        requirePage(page);
        if (releases.size() > PublishedDesignStore.MAX_RELEASES)
            throw new IOException("Published release catalog exceeds its finite file budget");
        List<ArenaRuleset> sorted = releases.stream().sorted(Comparator
                .comparing((ArenaRuleset rules) -> rules.metadata().id().value())
                .thenComparing(rules -> rules.metadata().version(),
                        (first, second) -> PublishedDesignStore.compareVersions(second, first))).toList();
        var latest = new HashMap<String, ArenaRuleset>();
        ArenaRuleset previous = null;
        for (ArenaRuleset rules : sorted) {
            String id = rules.metadata().id().value();
            ArenaRuleset current = latest.putIfAbsent(id, rules);
            if (current != null && (!current.metadata().author().equals(rules.metadata().author())
                    || previous.metadata().version().equals(rules.metadata().version())))
                throw new IOException("Published design history has conflicting authors or versions");
            previous = rules;
        }
        List<Entry> visible = sorted.stream().map(rules -> {
            ArenaRuleset current = latest.get(rules.metadata().id().value());
            boolean mayEdit = current.metadata().permissions().mayEdit(actor, current.metadata().author());
            if (!rules.metadata().permissions().publicRead() && !mayEdit) return null;
            boolean isLatest = current == rules;
            return new Entry(rules, isLatest, isLatest && mayEdit);
        }).filter(java.util.Objects::nonNull).toList();
        int pages = Math.max(1, Math.ceilDiv(visible.size(), PAGE_SIZE));
        if (page > pages) throw new IllegalArgumentException("规则目录页码须在 1.." + pages + " 之间。");
        int start = (page - 1) * PAGE_SIZE;
        return new Page(page, pages, visible.size(), visible.subList(start, Math.min(start + PAGE_SIZE, visible.size())));
    }

    private static void requirePage(int page) {
        if (page < 1 || page > MAX_PAGES)
            throw new IllegalArgumentException("规则目录页码须为 1.." + MAX_PAGES + " 的整数。");
    }

    record Page(int number, int pages, int total, List<Entry> entries) {
        Page { entries = List.copyOf(entries); }
    }

    record Entry(ArenaRuleset ruleset, boolean latest, boolean editable) {
        boolean playable() { return ruleset.metadata().permissions().publicRead() && ruleset.layout() != null; }
        boolean cloneable() { return ruleset.metadata().permissions().publicRead() && ruleset.metadata().permissions().allowClone(); }

        String label() {
            var metadata = ruleset.metadata();
            return metadata.id().value() + "@" + metadata.version() + " #" + metadata.hash().substring(0, 12)
                    + " | " + (metadata.permissions().publicRead() ? "公开" : "私有")
                    + " | " + (latest ? "最新" : "历史") + (ruleset.layout() == null ? " | 需升级地图" : "");
        }

        String playCommand() { return "/genesis arena play " + identity(); }
        String editCommand() { return "/genesis arena edit " + identity(); }
        String cloneCommand() { return "/genesis arena clone " + identity(); }
        private String identity() { return ruleset.metadata().id().value() + " " + ruleset.metadata().version(); }
    }
}
