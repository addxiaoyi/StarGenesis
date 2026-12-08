package dev.stargenesis.integrations;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.stargenesis.integrations.CulinaryCatalog.*;
import static org.junit.jupiter.api.Assertions.*;

class CulinaryCatalogTest {
    private static final Source OFFICIAL = new Source("cookery.official", "a".repeat(40), Consistency.LEASED_GENERATION);
    private static final Source FARMERS = new Source("farmersdelight", "b".repeat(40), Consistency.OBSERVED_READ);
    private static final Group POT = new Group(OFFICIAL.id(), "POT", "ACCURATE");
    private static final Group FARMERS_POT = new Group(FARMERS.id(), "cooking_pot", "COOKING_POT");
    private static final Key KEY = new Key(POT, "test:meal");

    @Test void preservesProviderQualifiedIdentitiesAndConsistency() {
        assertNotEquals(new Key(POT, "test:meal"), new Key(FARMERS_POT, "test:meal"));
        assertEquals(Consistency.LEASED_GENERATION, OFFICIAL.consistency());
        assertEquals(Consistency.OBSERVED_READ, FARMERS.consistency());
        assertEquals("custom.provider", new Source("custom.provider", "c".repeat(40), Consistency.OBSERVED_READ).id());
        assertFalse(IntegrationAdapter.class.isAssignableFrom(CulinaryCatalog.class));
        assertFalse(AutoCloseable.class.isAssignableFrom(CulinaryCatalog.class));
    }

    @Test void rejectsUnpinnedSourcesAndInvalidSourceIds() {
        for (String id : List.of("", "Cookery", "cookery:official", "a".repeat(65)))
            assertThrows(IllegalArgumentException.class, () -> new Source(id, "a".repeat(40), Consistency.OBSERVED_READ));
        for (String revision : List.of("main", "a".repeat(39), "A".repeat(40), "a".repeat(41)))
            assertThrows(IllegalArgumentException.class, () -> new Source("cookery", revision, Consistency.OBSERVED_READ));
        assertThrows(IllegalArgumentException.class, () -> new Source(null, "a".repeat(40), Consistency.OBSERVED_READ));
        assertThrows(IllegalArgumentException.class, () -> new Source("cookery", null, Consistency.OBSERVED_READ));
        assertThrows(NullPointerException.class, () -> new Source("cookery", "a".repeat(40), null));
    }

    @Test void preservesNativeTokensWithoutImposingTheLegacyFamilyEnumeration() {
        assertEquals("CHOPPING", new Group(OFFICIAL.id(), "CHOPPING_BOARD", "CHOPPING").family());
        assertEquals("CUTTING_BOARD", new Group(FARMERS.id(), "cutting_board", "CUTTING_BOARD").family());
        assertNotEquals(POT, new Group(OFFICIAL.id(), "pot", "ACCURATE"));
        assertEquals("CUSTOM_FAMILY", new Group("custom.provider", "custom_station", "CUSTOM_FAMILY").family());
    }

    @Test void rejectsUnsafeOrOversizedGroupTokens() {
        for (String token : List.of("", "a b", "a/b", "a:b", "a\nb", "a".repeat(65))) {
            assertThrows(IllegalArgumentException.class, () -> new Group(OFFICIAL.id(), token, "ACCURATE"));
            assertThrows(IllegalArgumentException.class, () -> new Group(OFFICIAL.id(), "POT", token));
        }
        assertThrows(IllegalArgumentException.class, () -> new Group("bad source", "POT", "ACCURATE"));
        assertThrows(IllegalArgumentException.class, () -> new Group(OFFICIAL.id(), null, "ACCURATE"));
    }

    @Test void acceptsNamespacedAndFarmersLegacyRecipeIdsWithoutChangingCase() {
        for (String id : List.of("test:meal", "MixedCase_Legacy-1", "folder/Recipe", "a".repeat(256)))
            assertEquals(id, new Key(FARMERS_POT, id).id());
    }

    @Test void rejectsUnsafeOrOversizedRecipeIds() {
        for (String id : List.of("", "a b", "a\nb", "<recipe>", "a".repeat(257)))
            assertThrows(IllegalArgumentException.class, () -> new Key(POT, id));
        assertThrows(IllegalArgumentException.class, () -> new Key(POT, null));
        assertThrows(NullPointerException.class, () -> new Key(null, "meal"));
    }

    @Test void summaryAllowsOnlyExplicitNativeGroupsAndTheFullSourceBudget() {
        Summary summary = new Summary(OFFICIAL, Map.of(POT, MAX_RECIPES));
        assertEquals(MAX_RECIPES, summary.total());
        assertEquals(Set.of(POT), summary.byGroup().keySet());
        assertEquals(0, new Summary(FARMERS, Map.of()).total());
    }

    @Test void summaryCopiesCountsAndRejectsMutation() {
        var counts = new LinkedHashMap<Group, Integer>();
        counts.put(POT, 2);
        Summary summary = new Summary(OFFICIAL, counts);
        counts.put(POT, 99);
        counts.clear();
        assertEquals(2, summary.total());
        assertEquals(2, summary.byGroup().get(POT));
        assertThrows(UnsupportedOperationException.class, summary.byGroup()::clear);
    }

    @Test void summaryRejectsCrossProviderGroupsAndInvalidCounts() {
        assertThrows(IllegalArgumentException.class, () -> new Summary(OFFICIAL, Map.of(FARMERS_POT, 1)));
        for (int count : List.of(-1, MAX_RECIPES + 1))
            assertThrows(IllegalArgumentException.class, () -> new Summary(OFFICIAL, Map.of(POT, count)));
        var counts = new LinkedHashMap<Group, Integer>();
        counts.put(POT, null);
        assertThrows(IllegalArgumentException.class, () -> new Summary(OFFICIAL, counts));
        counts.clear();
        counts.put(null, 0);
        assertThrows(IllegalArgumentException.class, () -> new Summary(OFFICIAL, counts));
        assertThrows(IllegalArgumentException.class, () -> new Summary(OFFICIAL, null));
    }

    @Test void summaryBoundsAggregateRecipesAndDeclaredGroups() {
        Group flexible = new Group(OFFICIAL.id(), "POT", "FLEX");
        assertThrows(IllegalArgumentException.class,
                () -> new Summary(OFFICIAL, Map.of(POT, MAX_RECIPES, flexible, 1)));
        var counts = new LinkedHashMap<Group, Integer>();
        for (int index = 0; index < MAX_GROUPS; index++)
            counts.put(new Group(OFFICIAL.id(), "station" + index, "family"), 0);
        assertEquals(MAX_GROUPS, new Summary(OFFICIAL, counts).byGroup().size());
        counts.put(new Group(OFFICIAL.id(), "overflow", "family"), 0);
        assertThrows(IllegalArgumentException.class, () -> new Summary(OFFICIAL, counts));
    }

    @Test void definitionDeeplyCopiesOrderedFieldsListsAndNullableCarriers() {
        var weighted = new LinkedHashMap<String, Object>();
        weighted.put("key", "test:meal");
        weighted.put("weight", 3);
        var values = new ArrayList<Object>();
        values.add(weighted);
        values.add(null);
        values.add(weighted);
        var fields = new LinkedHashMap<String, Object>();
        fields.put("results", values);
        fields.put("carrier", null);
        Definition definition = new Definition(KEY, fields);
        weighted.put("weight", 99);
        values.clear();
        fields.clear();
        List<?> copied = (List<?>) definition.fields().get("results");
        assertEquals(List.of("results", "carrier"), new ArrayList<>(definition.fields().keySet()));
        assertEquals(3, ((Map<?, ?>) copied.getFirst()).get("weight"));
        assertEquals(copied.getFirst(), copied.get(2));
        assertNull(copied.get(1));
        assertTrue(definition.fields().containsKey("carrier"));
        assertNull(definition.fields().get("carrier"));
        assertThrows(UnsupportedOperationException.class, definition.fields()::clear);
        assertThrows(UnsupportedOperationException.class, copied::clear);
        assertThrows(UnsupportedOperationException.class, ((Map<?, ?>) copied.getFirst())::clear);
    }

    @Test void definitionPermitsOnlyTheFiniteDetachedScalarTypes() {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("text", "test:meal");
        fields.put("integer", 4);
        fields.put("decimal", 3.25);
        fields.put("enabled", true);
        fields.put("nullable", null);
        assertEquals(fields, new Definition(KEY, fields).fields());
        for (Object value : List.of(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
                1L, 1.0f, new Object(), new int[]{1}, Set.of("test:meal")))
            assertThrows(IllegalArgumentException.class, () -> new Definition(KEY, Map.of("value", value)));
        assertThrows(IllegalArgumentException.class,
                () -> new Definition(KEY, Map.of("nested", Map.of(1, "bad-key"))));
    }

    @Test void definitionRejectsCyclesAndOverdeepGraphs() {
        var cycle = new LinkedHashMap<String, Object>();
        cycle.put("cycle", cycle);
        assertThrows(IllegalArgumentException.class, () -> new Definition(KEY, cycle));
        Object nested = "leaf";
        for (int depth = 0; depth < 7; depth++) nested = List.of(nested);
        Object permitted = nested;
        assertDoesNotThrow(() -> new Definition(KEY, Map.of("nested", permitted)));
        Object tooDeep = List.of(nested);
        assertThrows(IllegalArgumentException.class, () -> new Definition(KEY, Map.of("nested", tooDeep)));
    }

    @Test void definitionBoundsEachMapAndListIndependently() {
        assertDoesNotThrow(() -> new Definition(KEY, Map.of("list", Collections.nCopies(MAX_MEMBERS, 0))));
        assertThrows(IllegalArgumentException.class,
                () -> new Definition(KEY, Map.of("list", Collections.nCopies(MAX_MEMBERS + 1, 0))));
        var fields = new LinkedHashMap<String, Object>();
        for (int index = 0; index < MAX_MEMBERS; index++) fields.put("key" + index, index);
        assertDoesNotThrow(() -> new Definition(KEY, fields));
        fields.put("overflow", 0);
        assertThrows(IllegalArgumentException.class, () -> new Definition(KEY, fields));
    }

    @Test void definitionBoundsIndividualStringsIncludingFieldNames() {
        assertDoesNotThrow(() -> new Definition(KEY, Map.of("text", "a".repeat(1024))));
        assertThrows(IllegalArgumentException.class, () -> new Definition(KEY, Map.of("text", "a".repeat(1025))));
        assertDoesNotThrow(() -> new Definition(KEY, Map.of("a".repeat(1024), true)));
        assertThrows(IllegalArgumentException.class, () -> new Definition(KEY, Map.of("a".repeat(1025), true)));
    }

    @Test void definitionBoundsAggregateTextIncludingFieldNames() {
        var values = new ArrayList<String>(Collections.nCopies(31, "a".repeat(1024)));
        values.add("a".repeat(1023));
        assertDoesNotThrow(() -> new Definition(KEY, Map.of("v", values)));
        values.set(31, "a".repeat(1024));
        assertThrows(IllegalArgumentException.class, () -> new Definition(KEY, Map.of("v", values)));
    }

    @Test void definitionRejectsNodeAmplificationWithinPerContainerBounds() {
        var values = new ArrayList<List<Integer>>();
        for (int index = 0; index < MAX_MEMBERS; index++)
            values.add(Collections.nCopies(MAX_MEMBERS, 1));
        assertThrows(IllegalArgumentException.class, () -> new Definition(KEY, Map.of("values", values)));
    }

    @Test void definitionRequiresAnExplicitKeyAndFieldMap() {
        assertThrows(NullPointerException.class, () -> new Definition(null, Map.of()));
        assertThrows(NullPointerException.class, () -> new Definition(KEY, null));
    }
}
