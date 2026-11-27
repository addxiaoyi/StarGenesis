package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.api.design.DesignPermissions;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.DesignCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class ArenaReleaseCatalogTest {
    private static final UUID AUTHOR = new UUID(0, 1), EDITOR = new UUID(0, 2), OTHER = new UUID(0, 3);
    @TempDir Path directory;
    private final DesignCodec codec = new DesignCodec();
    private PublishedDesignStore store() { return new PublishedDesignStore(directory, codec); }

    @Test void completePagesAreStableReadOnlyAndContainEveryVisibleVersionOnce() throws Exception {
        for (int i = 0; i < 43; i++) publish("catalog:arena", "1.0." + i, true, Set.of(EDITOR));
        List<Path> files;
        try (var paths = Files.walk(directory)) { files = paths.filter(Files::isRegularFile).sorted().toList(); }
        List<byte[]> before = new ArrayList<>();
        for (Path file : files) before.add(Files.readAllBytes(file));
        var versions = new ArrayList<String>();
        for (int pageNumber = 1; pageNumber <= 3; pageNumber++) {
            var page = store().arenaPage(EDITOR, pageNumber);
            assertEquals(pageNumber, page.number()); assertEquals(3, page.pages()); assertEquals(43, page.total());
            assertEquals(pageNumber == 3 ? 3 : 20, page.entries().size());
            assertThrows(UnsupportedOperationException.class, () -> page.entries().clear());
            for (var entry : page.entries()) {
                versions.add(entry.ruleset().metadata().version());
                assertEquals(versions.size() == 1, entry.latest());
                assertEquals(entry.latest(), entry.editable()); assertTrue(entry.playable());
            }
        }
        assertEquals(IntStream.iterate(42, i -> i >= 0, i -> i - 1).mapToObj(i -> "1.0." + i).toList(), versions);
        assertThrows(IllegalArgumentException.class, () -> store().arenaPage(EDITOR, 4));
        for (int i = 0; i < files.size(); i++) assertArrayEquals(before.get(i), Files.readAllBytes(files.get(i)));
    }

    @Test void emptyAndFullyHiddenCatalogsExposeOnlyAnEmptyFirstPage() throws Exception {
        assertEquals(new ArenaReleaseCatalog.Page(1, 1, 0, List.of()), store().arenaPage(OTHER, 1));
        for (int i = 0; i < 21; i++) publish("catalog:private", "1.0." + i, false, Set.of());
        assertEquals(new ArenaReleaseCatalog.Page(1, 1, 0, List.of()), store().arenaPage(OTHER, 1));
        assertEquals("规则目录页码须在 1..1 之间。", assertThrows(IllegalArgumentException.class,
                () -> store().arenaPage(OTHER, 2)).getMessage());
        assertEquals(2, store().arenaPage(AUTHOR, 2).pages());
        for (int page : List.of(Integer.MIN_VALUE, -1, 0, 501, Integer.MAX_VALUE))
            assertThrows(IllegalArgumentException.class, () -> store().arenaPage(OTHER, page));
    }

    @Test void pageParsingIsBoundedCanonicalAndRejectsOverflowBeforeReadingStorage() {
        for (int page : List.of(1, 20, 100, 500)) assertEquals(page, ArenaReleaseCatalog.parsePage("" + page));
        for (String invalid : List.of("", "0", "01", "-1", "+1", "1.0", " 1", "1 ", "１", "501", "1000", "9".repeat(1000)))
            assertThrows(IllegalArgumentException.class, () -> ArenaReleaseCatalog.parsePage(invalid));
        assertThrows(IllegalArgumentException.class, () -> ArenaReleaseCatalog.parsePage(null));
    }

    @Test void orderingUsesStableIdsThenNumericMajorMinorAndPatchNewestFirst() throws Exception {
        var rules = new ArrayList<ArenaRuleset>();
        for (String id : List.of("catalog:z", "catalog:a"))
            for (String version : List.of("2.0.0", "1.2.0", "1.10.0", "1.0.9", "1.0.10", "10.0.0", "999999.999999.999999"))
                rules.add(rules(id, version, true, Set.of()));
        Collections.shuffle(rules, new java.util.Random(123));
        var page = ArenaReleaseCatalog.page(rules, OTHER, 1);
        List<String> expected = new ArrayList<>();
        for (String id : List.of("catalog:a", "catalog:z"))
            for (String version : List.of("999999.999999.999999", "10.0.0", "2.0.0", "1.10.0", "1.2.0", "1.0.10", "1.0.9"))
                expected.add(id + "@" + version);
        assertEquals(expected, page.entries().stream().map(e -> e.ruleset().metadata().id().value() + "@"
                + e.ruleset().metadata().version()).toList());
    }

    @Test void fullCatalogReachesPage500AndRejectsOversizedSnapshots() throws Exception {
        ArenaRuleset template = rules("catalog:template", "1.0.0", true, Set.of());
        var rules = new ArrayList<ArenaRuleset>();
        for (int i = 0; i < PublishedDesignStore.MAX_RELEASES; i++) {
            var m = template.metadata();
            rules.add(withMetadata(template, new DesignMetadata(new DesignId("catalog:arena/" + String.format("%05d", i)),
                    m.schemaVersion(), m.version(), m.author(), m.source(), m.dependencies(), m.hash(), m.permissions())));
        }
        Collections.reverse(rules);
        var last = ArenaReleaseCatalog.page(rules, OTHER, 500);
        assertEquals(10_000, last.total()); assertEquals(500, last.pages()); assertEquals(20, last.entries().size());
        assertEquals("catalog:arena/09980", last.entries().getFirst().ruleset().metadata().id().value());
        assertEquals("catalog:arena/09999", last.entries().getLast().ruleset().metadata().id().value());
        assertEquals("catalog:arena/00000", ArenaReleaseCatalog.page(rules, OTHER, 1).entries().getFirst().ruleset().metadata().id().value());
        rules.add(template);
        assertThrows(IOException.class, () -> ArenaReleaseCatalog.page(rules, OTHER, 1));
    }

    @Test void latestAclControlsPrivateHistoryAndRevocationCannotLeakPrivateCountsOrRows() throws Exception {
        publish("catalog:private", "1.0.0", false, Set.of(EDITOR));
        publish("catalog:private", "1.0.2", false, Set.of(EDITOR));
        assertEquals(2, store().arenaPage(EDITOR, 1).total());
        assertEquals(0, store().arenaPage(OTHER, 1).total());
        publish("catalog:private", "1.0.10", false, Set.of(OTHER));
        assertEquals(0, store().arenaPage(EDITOR, 1).total());
        for (UUID actor : List.of(AUTHOR, OTHER)) {
            var entries = store().arenaPage(actor, 1).entries();
            assertEquals(3, entries.size());
            assertEquals(List.of("1.0.10", "1.0.2", "1.0.0"), entries.stream().map(e -> e.ruleset().metadata().version()).toList());
            assertTrue(entries.getFirst().editable());
            assertFalse(entries.get(1).editable()); assertFalse(entries.getLast().editable());
            assertTrue(entries.stream().noneMatch(ArenaReleaseCatalog.Entry::playable));
        }
    }

    @Test void publicHistoricalVersionsStayDiscoverableAndPlayableAfterPrivateRevocation() throws Exception {
        ArenaRuleset publicRules = publish("catalog:mixed", "1.0.0", true, Set.of(EDITOR));
        publish("catalog:mixed", "1.0.1", false, Set.of());
        for (UUID actor : List.of(EDITOR, OTHER)) {
            var page = store().arenaPage(actor, 1);
            assertEquals(1, page.total());
            var row = page.entries().getFirst(); assertEquals(publicRules, row.ruleset());
            assertTrue(row.playable()); assertFalse(row.editable()); assertFalse(row.latest());
            assertEquals("/genesis arena play catalog:mixed 1.0.0", row.playCommand());
            assertTrue(row.label().endsWith(" | 公开 | 历史"));
        }
        var author = store().arenaPage(AUTHOR, 1).entries();
        assertEquals(2, author.size());
        assertTrue(author.getFirst().label().endsWith(" | 私有 | 最新"));
        assertEquals("/genesis arena edit catalog:mixed 1.0.1", author.getFirst().editCommand());
    }

    @Test void legacyVersionsAreVisibleAndEditableButDoNotOfferPlaying() throws Exception {
        var m = rules("catalog:legacy", "1.0.0", true, Set.of(EDITOR)).metadata();
        var legacy = new ArenaRuleset(new DesignMetadata(m.id(), 1, m.version(), m.author(), m.source(), m.dependencies(), "", m.permissions()),
                16, 16, 1200, 4);
        store().publish(legacy, AUTHOR);
        var entry = store().arenaPage(EDITOR, 1).entries().getFirst();
        assertTrue(entry.latest()); assertTrue(entry.editable()); assertFalse(entry.playable());
        assertTrue(entry.label().endsWith(" | 需升级地图"));
    }

    @Test void cloneSuggestionsUseTheExactPublicVersionLicenseIndependentlyOfEditingOrSchema() throws Exception {
        publish("catalog:cloning", "1.0.0", true, Set.of());
        publish("catalog:cloning", "1.0.1", false, Set.of(EDITOR));
        var owner = store().arenaPage(AUTHOR, 1).entries();
        assertFalse(owner.getFirst().cloneable()); assertTrue(owner.getLast().cloneable());
        assertEquals("/genesis arena clone catalog:cloning 1.0.0", owner.getLast().cloneCommand());
        assertTrue(store().arenaPage(OTHER, 1).entries().getFirst().cloneable());
        var base = owner.getLast().ruleset(); var m = base.metadata();
        var denied = new ArenaRuleset(new DesignMetadata(new DesignId("catalog:read-only"), 1, "1.0.0", AUTHOR,
                m.source(), List.of(), "", new DesignPermissions(true, false, Set.of())), 16, 16, 1200, 4);
        store().publish(denied, AUTHOR);
        assertFalse(store().arenaPage(OTHER, 1).entries().getLast().cloneable());
    }

    @Test void corruptPrivateReleasesAndDirectoryOrRecordLinksFailTheWholeReadAndCanRetry() throws Exception {
        publish("catalog:public", "1.0.0", true, Set.of());
        ArenaRuleset hidden = publish("catalog:hidden", "1.0.0", false, Set.of());
        Path file;
        try (var paths = Files.walk(directory)) { file = paths.filter(p -> p.toString().endsWith(hidden.metadata().hash() + ".json")).findFirst().orElseThrow(); }
        byte[] original = Files.readAllBytes(file);
        Files.writeString(file, "{}");
        assertThrows(IOException.class, () -> store().arenaPage(OTHER, 1));
        Files.write(file, original);
        assertEquals(1, store().arenaPage(OTHER, 1).total());
        Path backup = directory.resolveSibling(directory.getFileName() + "-release.backup");
        Files.move(file, backup); Files.createSymbolicLink(file, backup);
        try { assertThrows(IOException.class, () -> store().arenaPage(OTHER, 1)); }
        finally { Files.delete(file); Files.move(backup, file); }
        Path identity = file.getParent(), moved = directory.resolveSibling(directory.getFileName() + "-identity");
        Files.move(identity, moved); Files.createSymbolicLink(identity, moved);
        try { assertThrows(IOException.class, () -> store().arenaPage(OTHER, 1)); }
        finally { Files.delete(identity); Files.move(moved, identity); }
        assertEquals(1, store().arenaPage(OTHER, 1).total());
        assertArrayEquals(original, Files.readAllBytes(file));
    }

    @Test void conflictingAuthorsOrVersionsDoNotSupplyAnAmbiguousVisibilityPolicy() throws Exception {
        ArenaRuleset first = rules("catalog:conflict", "1.0.0", false, Set.of());
        ArenaRuleset second = rules("catalog:conflict", "1.0.1", false, Set.of(EDITOR));
        var m = second.metadata();
        ArenaRuleset wrongAuthor = withMetadata(second, new DesignMetadata(m.id(), m.schemaVersion(), m.version(), OTHER,
                m.source(), m.dependencies(), m.hash(), m.permissions()));
        assertThrows(IOException.class, () -> ArenaReleaseCatalog.page(List.of(first, wrongAuthor), EDITOR, 1));
        assertThrows(IOException.class, () -> ArenaReleaseCatalog.page(List.of(first, first), AUTHOR, 1));
    }

    private static ArenaRuleset withMetadata(ArenaRuleset source, DesignMetadata metadata) {
        return new ArenaRuleset(metadata, source.width(), source.height(), source.durationSteps(), source.unitBudget(),
                source.layout(), source.victory());
    }

    private ArenaRuleset publish(String id, String version, boolean publicRead, Set<UUID> editors) throws Exception {
        return (ArenaRuleset) store().publish(rules(id, version, publicRead, editors), AUTHOR);
    }

    private ArenaRuleset rules(String id, String version, boolean publicRead, Set<UUID> editors) throws Exception {
        try (var input = getClass().getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            assertNotNull(input);
            ArenaRuleset template = (ArenaRuleset) codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            var m = template.metadata();
            return (ArenaRuleset) codec.load(codec.writeEdited(withMetadata(template, new DesignMetadata(new DesignId(id),
                    m.schemaVersion(), version, AUTHOR, "catalog-test", List.of(), "", new DesignPermissions(publicRead, publicRead, editors))), AUTHOR));
        }
    }
}
