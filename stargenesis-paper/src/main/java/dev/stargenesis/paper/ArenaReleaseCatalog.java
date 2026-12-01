package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignDocument;
import dev.stargenesis.design.ArenaRuleset;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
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

    static Page page(List<? extends DesignDocument> releases, UUID actor, int page) throws IOException {
        requirePage(page);
        if (releases.size() > PublishedDesignStore.MAX_RELEASES)
            throw new IOException("Published release catalog exceeds its finite file budget");
        List<ArenaRuleset> sorted = releases.stream().map(ArenaRuleset.class::cast).sorted(Comparator
                .comparing((ArenaRuleset rules) -> rules.metadata().id().value())
                .thenComparing(rules -> rules.metadata().version(),
                        (first, second) -> PublishedDesignStore.compareVersions(second, first))).toList();
        ArenaRuleset current = null;
        ArenaRuleset previous = null;
        for (ArenaRuleset rules : sorted) {
            String id = rules.metadata().id().value();
            if (current == null || !current.metadata().id().value().equals(id)) current = rules;
            else if (!current.metadata().author().equals(rules.metadata().author())
                    || previous.metadata().version().equals(rules.metadata().version()))
                throw new IOException("Published design history has conflicting authors or versions");
            previous = rules;
        }
        int start = (page - 1) * PAGE_SIZE;
        List<Entry> entries = new ArrayList<>(PAGE_SIZE);
        int total = 0;
        current = null;
        for (ArenaRuleset rules : sorted) {
            if (current == null || !current.metadata().id().equals(rules.metadata().id())) current = rules;
            boolean mayEdit = current.metadata().permissions().mayEdit(actor, current.metadata().author());
            if (!rules.metadata().permissions().publicRead() && !mayEdit) continue;
            if (total >= start && total < start + PAGE_SIZE) {
                boolean isLatest = current == rules;
                entries.add(new Entry(rules, isLatest, isLatest && mayEdit));
            }
            total++;
        }
        int pages = Math.max(1, Math.ceilDiv(total, PAGE_SIZE));
        if (page > pages) throw new IllegalArgumentException("规则目录页码须在 1.." + pages + " 之间。");
        return new Page(page, pages, total, entries);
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
