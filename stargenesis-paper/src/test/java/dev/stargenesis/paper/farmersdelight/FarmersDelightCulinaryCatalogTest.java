package dev.stargenesis.paper.farmersdelight;

import dev.stargenesis.integrations.CulinaryCatalog;
import org.bukkit.Server;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.IntStream;

import static dev.stargenesis.integrations.CulinaryCatalog.*;
import static org.junit.jupiter.api.Assertions.*;

class FarmersDelightCulinaryCatalogTest {
    private static final Source SOURCE = FarmersDelightCulinaryCatalog.SOURCE;
    private static final Group POT = new Group(SOURCE.id(), "COOKING_POT", "COOKING_POT");
    private static final Group BOARD = new Group(SOURCE.id(), "CUTTING_BOARD", "CUTTING_BOARD");
    private static final Key KEY = new Key(POT, "LegacyRecipe");

    @Test void declaresPinnedObservedSourceAndOnlyNativeGroups() {
        var fixture = new Fixture();
        assertEquals(List.of(SOURCE), fixture.catalog.sources());
        assertEquals("farmersdelight", SOURCE.id());
        assertEquals("624f5f239fdd9a0d9d5a21d5ec6fc9a7af00c492", SOURCE.revision());
        assertEquals(Consistency.OBSERVED_READ, SOURCE.consistency());
        var summary = fixture.catalog.summary(SOURCE.id());
        assertEquals(SOURCE, summary.source());
        assertEquals(Map.of(POT, 2, BOARD, 1), summary.byGroup());
        assertEquals(3, summary.total());
        assertEquals(4, fixture.validations);
    }

    @Test void rejectsForeignSourcesAndMismatchedNativeGroupsBeforeLookup() {
        var fixture = new Fixture();
        assertThrows(IllegalArgumentException.class, () -> fixture.catalog.summary("cookery.official"));
        for (Group group : List.of(new Group("cookery.official", "COOKING_POT", "COOKING_POT"),
                new Group(SOURCE.id(), "cooking_pot", "COOKING_POT"),
                new Group(SOURCE.id(), "CUTTING_BOARD", "COOKING_POT"),
                new Group(SOURCE.id(), "POT", "ACCURATE"))) {
            assertThrows(IllegalArgumentException.class, () -> fixture.catalog.list(group));
            assertThrows(IllegalArgumentException.class, () -> fixture.catalog.inspect(new Key(group, KEY.id())));
        }
        assertEquals(0, fixture.lookups);
        assertEquals(0, fixture.reads);
    }

    @Test void projectsTypedOrderedDeeplyDetachedMetadata() {
        var fixture = new Fixture();
        var ingredients = new ArrayList<>(List.of("tag:minecraft:grain", "minecraft:rice", "minecraft:rice"));
        var tools = new ArrayList<>(List.of("tool:knife", "tool:axe"));
        var results = new ArrayList<>(List.of(new FarmersDelightCatalog.Item("fd:meal", "minecraft:bread", 3)));
        fixture.definition = Optional.of(new FarmersDelightCatalog.Definition(KEY.id(), FarmersDelightCatalog.Family.COOKING_POT,
                ingredients, tools, new FarmersDelightCatalog.Item("minecraft:bowl", "minecraft:bowl", 1),
                results, 200, 0.25, "meals"));
        Definition definition = fixture.catalog.inspect(KEY).orElseThrow();
        ingredients.clear(); tools.clear(); results.clear(); fixture.definition = Optional.empty();
        Map<String, Object> fields = definition.fields();
        assertEquals(KEY, definition.key());
        assertEquals(List.of("ingredients", "tools", "container", "results", "cookTimeTicks", "experience", "category"),
                new ArrayList<>(fields.keySet()));
        assertEquals(List.of("tag:minecraft:grain", "minecraft:rice", "minecraft:rice"), fields.get("ingredients"));
        assertEquals(List.of("tool:knife", "tool:axe"), fields.get("tools"));
        assertEquals(Map.of("id", "minecraft:bowl", "material", "minecraft:bowl", "amount", 1), fields.get("container"));
        assertEquals(List.of(Map.of("id", "fd:meal", "material", "minecraft:bread", "amount", 3)), fields.get("results"));
        assertEquals(Integer.class, fields.get("cookTimeTicks").getClass());
        assertEquals(200, fields.get("cookTimeTicks"));
        assertEquals(Double.class, fields.get("experience").getClass());
        assertEquals(0.25, fields.get("experience"));
        assertEquals("meals", fields.get("category"));
        assertThrows(UnsupportedOperationException.class, fields::clear);
        assertThrows(UnsupportedOperationException.class, ((List<?>) fields.get("ingredients"))::clear);
        assertThrows(UnsupportedOperationException.class, ((Map<?, ?>) fields.get("container"))::clear);
        var copiedResults = (List<?>) fields.get("results");
        assertThrows(UnsupportedOperationException.class, copiedResults::clear);
        assertThrows(UnsupportedOperationException.class, ((Map<?, ?>) copiedResults.getFirst())::clear);
    }

    @Test void preservesNullableContainerAndCategoryAndAbsentDefinitions() {
        var fixture = new Fixture();
        var fields = fixture.catalog.inspect(KEY).orElseThrow().fields();
        assertTrue(fields.containsKey("container")); assertNull(fields.get("container"));
        assertTrue(fields.containsKey("category")); assertNull(fields.get("category"));
        fixture.definition = Optional.empty();
        assertTrue(fixture.catalog.inspect(KEY).isEmpty());
        assertEquals(4, fixture.validations);
    }

    @Test void preservesNonNamespacedIdsCaseAndOrderWhileDetachingLists() {
        var fixture = new Fixture();
        fixture.ids = new ArrayList<>(List.of("MixedCase_Legacy-1", "folder/Recipe", "fd:rice"));
        List<String> result = fixture.catalog.list(BOARD);
        fixture.ids.clear();
        assertEquals(List.of("MixedCase_Legacy-1", "folder/Recipe", "fd:rice"), result);
        assertEquals(FarmersDelightCatalog.Family.CUTTING_BOARD, fixture.lastFamily);
        assertThrows(UnsupportedOperationException.class, result::clear);
    }

    @Test void boundsSummaryAndListsAndRejectsInvalidOrDuplicateIds() {
        var fixture = new Fixture();
        fixture.counts = new FarmersDelightCatalog.Summary(FarmersDelightCatalog.MAX_RECIPES, 0);
        assertEquals(FarmersDelightCatalog.MAX_RECIPES, fixture.catalog.summary(SOURCE.id()).total());
        for (var counts : List.of(new FarmersDelightCatalog.Summary(-1, 0), new FarmersDelightCatalog.Summary(0, -1),
                new FarmersDelightCatalog.Summary(FarmersDelightCatalog.MAX_RECIPES, 1))) {
            fixture.counts = counts;
            assertThrows(IllegalStateException.class, () -> fixture.catalog.summary(SOURCE.id()));
        }
        fixture.ids = IntStream.range(0, FarmersDelightCatalog.MAX_RECIPES).mapToObj(index -> "Recipe" + index).toList();
        assertEquals(FarmersDelightCatalog.MAX_RECIPES, fixture.catalog.list(POT).size());
        for (List<String> ids : List.of(List.of("same", "same"), List.of("bad id"), List.of("a".repeat(257)),
                Collections.nCopies(FarmersDelightCatalog.MAX_RECIPES + 1, "meal"), Collections.<String>singletonList(null))) {
            fixture.ids = ids;
            assertThrows(RuntimeException.class, () -> fixture.catalog.list(POT));
        }
    }

    @Test void rejectsDefinitionIdAndFamilyMismatch() {
        var fixture = new Fixture();
        for (var definition : List.of(nativeDefinition("different", FarmersDelightCatalog.Family.COOKING_POT),
                nativeDefinition(KEY.id(), FarmersDelightCatalog.Family.CUTTING_BOARD))) {
            fixture.definition = Optional.of(definition);
            assertThrows(IllegalStateException.class, () -> fixture.catalog.inspect(KEY));
        }
    }

    @Test void boundsProjectedListsTextAndFiniteNumericMetadata() {
        var fixture = new Fixture();
        for (List<String> ingredients : List.of(Collections.nCopies(CulinaryCatalog.MAX_MEMBERS + 1, "rice"),
                List.of("a".repeat(1025)))) {
            fixture.definition = Optional.of(new FarmersDelightCatalog.Definition(KEY.id(), FarmersDelightCatalog.Family.COOKING_POT,
                    ingredients, List.of(), null, List.of(), 20, 0.25, null));
            assertThrows(IllegalArgumentException.class, () -> fixture.catalog.inspect(KEY));
        }
        for (double experience : List.of(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            fixture.definition = Optional.of(new FarmersDelightCatalog.Definition(KEY.id(), FarmersDelightCatalog.Family.COOKING_POT,
                    List.of(), List.of(), null, List.of(), 20, experience, null));
            assertThrows(IllegalArgumentException.class, () -> fixture.catalog.inspect(KEY));
        }
    }

    @Test void closingRetainedCatalogRejectsReadsWithoutInvalidatingDetachedResults() {
        var fixture = new Fixture();
        CulinaryCatalog retained = fixture.catalog;
        Definition detached = retained.inspect(KEY).orElseThrow();
        int lookups = fixture.lookups;
        fixture.catalog.close(); fixture.catalog.close();
        for (var read : readForms()) assertThrows(IllegalStateException.class, () -> read.apply(fixture.catalog));
        assertThrows(IllegalStateException.class, retained::sources);
        assertEquals(lookups, fixture.lookups);
        assertEquals(KEY, detached.key());
        assertEquals(20, detached.fields().get("cookTimeTicks"));
    }

    @Test void requiresEnabledExactPaperVersionAndPrimaryThreadBeforeLookup() {
        List<Consumer<Fixture>> changes = List.of(fixture -> fixture.enabled = false, fixture -> fixture.primary = false,
                fixture -> fixture.platform = "Folia", fixture -> fixture.minecraft = "1.21.10");
        for (var change : changes) {
            var fixture = new Fixture(); change.accept(fixture);
            for (var read : readForms()) assertThrows(IllegalStateException.class, () -> read.apply(fixture.catalog));
            assertEquals(0, fixture.lookups);
        }
    }

    @Test void contextChangesFromLookupReadOrFinalValidationInvalidateEveryRead() {
        List<Consumer<Fixture>> changes = List.of(fixture -> fixture.enabled = false, fixture -> fixture.primary = false,
                fixture -> fixture.platform = "Folia", fixture -> fixture.minecraft = "1.21.10",
                fixture -> fixture.selectedServer = proxy(Server.class, (name, arguments) -> { throw new AssertionError(name); }));
        for (String phase : List.of("lookup", "read", "current")) {
            for (var change : changes) {
                for (var read : readForms()) {
                    var fixture = new Fixture();
                    fixture.callback(phase, () -> change.accept(fixture));
                    assertThrows(IllegalStateException.class, () -> read.apply(fixture.catalog));
                }
            }
        }
    }

    @Test void callbackClosureInvalidatesOuterReadsAtEveryProviderBoundary() {
        for (String phase : List.of("lookup", "read", "current")) {
            for (var read : readForms()) {
                var fixture = new Fixture();
                fixture.callback(phase, fixture.catalog::close);
                assertThrows(IllegalStateException.class, () -> read.apply(fixture.catalog));
                assertThrows(IllegalStateException.class, fixture.catalog::sources);
            }
        }
    }

    @Test void finalHostGettersCannotReplaceTheValidatedProviderBeforeDelivery() {
        for (String getter : List.of("isEnabled", "getServer")) {
            var forms = readForms();
            for (int index = 0; index < forms.size(); index++) {
                var read = forms.get(index);
                var fixture = new Fixture();
                Runnable replace = () -> {
                    if (fixture.validations == 1) fixture.providerCurrent = false;
                };
                if (getter.equals("isEnabled")) fixture.onHostEnabled = replace;
                else fixture.onHostGetServer = replace;
                if (index == 0) assertEquals(List.of(), read.apply(fixture.catalog));
                else assertThrows(IllegalStateException.class, () -> read.apply(fixture.catalog));
                assertFalse(fixture.providerCurrent);
                assertEquals(2, fixture.validations);
            }
        }
    }

    @Test void finalProviderValidationIsFollowedOnlyByLocalInvocationChecks() {
        for (var read : readForms()) {
            var fixture = new Fixture();
            fixture.onCurrent = () -> {
                if (fixture.validations == 2) {
                    fixture.onHostEnabled = () -> { throw new AssertionError("Host callback after provider validation"); };
                    fixture.onHostGetServer = fixture.onHostEnabled;
                }
            };
            assertNotNull(read.apply(fixture.catalog));
            assertEquals(2, fixture.validations);
        }
    }

    @Test void swallowedCallbackReentrancyCancelsOuterReadAndAllowsNextInvocation() {
        for (String phase : List.of("lookup", "read", "current")) {
            for (var read : readForms()) {
                var fixture = new Fixture();
                fixture.callback(phase, () -> assertThrows(IllegalStateException.class, fixture.catalog::sources));
                assertThrows(IllegalStateException.class, () -> read.apply(fixture.catalog));
                fixture.callback(phase, () -> {});
                assertEquals(3, fixture.catalog.summary(SOURCE.id()).total());
            }
        }
    }

    @Test void unavailableProviderMakesSourcesEmptyButInvalidHostContextStillThrows() {
        for (String phase : List.of("lookup", "read", "current")) {
            var fixture = new Fixture();
            fixture.callback(phase, () -> { throw new IllegalStateException("Provider unavailable"); });
            assertEquals(List.of(), fixture.catalog.sources());
            assertThrows(IllegalStateException.class, () -> fixture.catalog.summary(SOURCE.id()));
            fixture.callback(phase, () -> { fixture.enabled = false; throw new IllegalStateException("Provider unavailable"); });
            assertThrows(IllegalStateException.class, fixture.catalog::sources);
        }
    }

    private static FarmersDelightCatalog.Definition nativeDefinition(String id, FarmersDelightCatalog.Family family) {
        return new FarmersDelightCatalog.Definition(id, family, List.of("minecraft:rice"), List.of(), null,
                List.of(new FarmersDelightCatalog.Item("fd:meal", "minecraft:bread", 1)), 20, 0.25, null);
    }

    private static List<Function<FarmersDelightCulinaryCatalog, Object>> readForms() {
        return List.of(FarmersDelightCulinaryCatalog::sources, catalog -> catalog.summary(SOURCE.id()),
                catalog -> catalog.list(POT), catalog -> catalog.inspect(KEY));
    }

    private static final class Fixture {
        boolean enabled = true, primary = true, providerCurrent = true;
        String platform = "Paper", minecraft = "1.21.11";
        int lookups, reads, validations;
        Runnable onLookup = () -> {}, onRead = () -> {}, onCurrent = () -> {};
        Runnable onHostEnabled = () -> {}, onHostGetServer = () -> {};
        FarmersDelightCatalog.Summary counts = new FarmersDelightCatalog.Summary(2, 1);
        List<String> ids = new ArrayList<>(List.of(KEY.id(), "fd:rice"));
        Optional<FarmersDelightCatalog.Definition> definition = Optional.of(nativeDefinition(KEY.id(), FarmersDelightCatalog.Family.COOKING_POT));
        FarmersDelightCatalog.Family lastFamily;
        final Server server = proxy(Server.class, (name, arguments) -> switch (name) {
            case "isPrimaryThread" -> primary;
            case "getName" -> platform;
            case "getMinecraftVersion" -> minecraft;
            default -> throw new AssertionError(name);
        });
        Server selectedServer = server;
        final Plugin host = proxy(Plugin.class, (name, arguments) -> switch (name) {
            case "isEnabled" -> { onHostEnabled.run(); yield enabled; }
            case "getServer" -> { onHostGetServer.run(); yield selectedServer; }
            default -> throw new AssertionError(name);
        });
        final FarmersDelightCatalog provider = new FarmersDelightCatalog() {
            public Summary summary() { reads++; onRead.run(); return counts; }
            public List<String> ids(Family family) { reads++; lastFamily = family; onRead.run(); return ids; }
            public Optional<Definition> inspect(Family family, String id) {
                reads++; lastFamily = family; assertEquals(KEY.id(), id); onRead.run(); return definition;
            }
            public void requireCurrent() {
                validations++; onCurrent.run();
                if (!providerCurrent) throw new IllegalStateException("Provider changed");
            }
        };
        final FarmersDelightCulinaryCatalog catalog = new FarmersDelightCulinaryCatalog(host, () -> {
            lookups++; onLookup.run(); return provider;
        });

        void callback(String phase, Runnable callback) {
            switch (phase) {
                case "lookup" -> onLookup = callback;
                case "read" -> onRead = callback;
                case "current" -> onCurrent = callback;
                default -> throw new AssertionError(phase);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, BiFunction<String, Object[], Object> calls) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (instance, method, arguments) -> {
            if (method.getDeclaringClass() == Object.class) return switch (method.getName()) {
                case "equals" -> instance == arguments[0];
                case "hashCode" -> System.identityHashCode(instance);
                case "toString" -> type.getSimpleName();
                default -> throw new AssertionError(method.getName());
            };
            return calls.apply(method.getName(), arguments == null ? new Object[0] : arguments);
        });
    }
}
