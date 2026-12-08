package dev.stargenesis.paper.integration;

import dev.stargenesis.integrations.CulinaryCatalog;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.IntStream;

import static dev.stargenesis.integrations.CulinaryCatalog.*;
import static org.junit.jupiter.api.Assertions.*;

class CulinaryCatalogServiceTest {
    private static final Source OFFICIAL = new Source("cookery.official", "a".repeat(40), Consistency.LEASED_GENERATION);
    private static final Source FARMERS = new Source("farmersdelight", "b".repeat(40), Consistency.OBSERVED_READ);
    private static final Group POT = new Group(OFFICIAL.id(), "POT", "ACCURATE");
    private static final Group FARMERS_POT = new Group(FARMERS.id(), "COOKING_POT", "COOKING_POT");
    private static final Key KEY = new Key(POT, "SameRecipe");

    @Test void routesSameRecipeIdsByExactSourceWithoutMixingProviderMetadata() {
        var official = new Provider(OFFICIAL);
        var farmers = new Provider(FARMERS);
        var service = service(official, farmers);
        assertEquals(List.of(OFFICIAL, FARMERS), service.sources());
        assertEquals(OFFICIAL, service.summary(OFFICIAL.id()).source());
        assertEquals(FARMERS, service.summary(FARMERS.id()).source());
        assertEquals(List.of(KEY.id()), service.list(POT));
        assertEquals(List.of(KEY.id()), service.list(FARMERS_POT));
        assertEquals(OFFICIAL.id(), service.inspect(KEY).orElseThrow().fields().get("provider"));
        var farmersKey = new Key(FARMERS_POT, KEY.id());
        assertEquals(FARMERS.id(), service.inspect(farmersKey).orElseThrow().fields().get("provider"));
        assertEquals(List.of("sources", "summary", "list", "inspect"), official.calls);
        assertEquals(official.calls, farmers.calls);
    }

    @Test void unknownSourceNeverFallsBackToAnyKnownProvider() {
        var official = new Provider(OFFICIAL);
        var farmers = new Provider(FARMERS);
        var service = service(official, farmers);
        var unknown = new Group("unknown", "POT", "ACCURATE");
        assertThrows(IllegalArgumentException.class, () -> service.summary(unknown.sourceId()));
        assertThrows(IllegalArgumentException.class, () -> service.list(unknown));
        assertThrows(IllegalArgumentException.class, () -> service.inspect(new Key(unknown, KEY.id())));
        assertTrue(official.calls.isEmpty()); assertTrue(farmers.calls.isEmpty());
        assertEquals(OFFICIAL, service.summary(OFFICIAL.id()).source());
    }

    @Test void constructorCopiesRoutesAndRejectsInvalidOrOversizedRegistries() {
        var official = new Provider(OFFICIAL);
        var routes = new LinkedHashMap<String, CulinaryCatalog>();
        routes.put(OFFICIAL.id(), official);
        var service = new CulinaryCatalogService(routes);
        routes.clear(); routes.put(FARMERS.id(), new Provider(FARMERS));
        assertEquals(List.of(OFFICIAL), service.sources());
        assertThrows(IllegalArgumentException.class, () -> service.summary(FARMERS.id()));
        assertThrows(IllegalArgumentException.class, () -> new CulinaryCatalogService(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new CulinaryCatalogService(Map.of("Bad Source", official)));
        routes.clear(); routes.put(OFFICIAL.id(), null);
        assertThrows(NullPointerException.class, () -> new CulinaryCatalogService(routes));
        routes.clear();
        for (int index = 0; index <= MAX_GROUPS; index++) routes.put("source" + index, official);
        assertThrows(IllegalArgumentException.class, () -> new CulinaryCatalogService(routes));
    }

    @Test void sourceEnumerationIsDetachedAndRejectsForeignDuplicateOrNullEntries() {
        var official = new Provider(OFFICIAL);
        var farmers = new Provider(FARMERS);
        farmers.available = List.of();
        var service = service(official, farmers);
        List<Source> sources = service.sources();
        official.available.clear();
        assertEquals(List.of(OFFICIAL), sources);
        assertThrows(UnsupportedOperationException.class, sources::clear);
        for (List<Source> invalid : List.of(List.of(FARMERS), List.of(OFFICIAL, OFFICIAL),
                Collections.<Source>singletonList(null))) {
            official.available = invalid;
            assertThrows(RuntimeException.class, service::sources);
        }
    }

    @Test void summaryMustBelongToTheExplicitlySelectedSource() {
        var official = new Provider(OFFICIAL);
        var service = service(official);
        official.counts = new Summary(FARMERS, Map.of(FARMERS_POT, 1));
        assertThrows(IllegalStateException.class, () -> service.summary(OFFICIAL.id()));
        official.counts = new Summary(OFFICIAL, Map.of(POT, 2));
        assertEquals(2, service.summary(OFFICIAL.id()).total());
    }

    @Test void listsRemainOrderedDetachedAndBoundedAndRejectDuplicateOrUnsafeIds() {
        var official = new Provider(OFFICIAL);
        var service = service(official);
        official.ids = new ArrayList<>(List.of("MixedCase_Legacy-1", "folder/Recipe", "fd:rice"));
        var copied = service.list(POT);
        official.ids.clear();
        assertEquals(List.of("MixedCase_Legacy-1", "folder/Recipe", "fd:rice"), copied);
        assertThrows(UnsupportedOperationException.class, copied::clear);
        official.ids = IntStream.range(0, MAX_RECIPES).mapToObj(index -> "Recipe" + index).toList();
        assertEquals(MAX_RECIPES, service.list(POT).size());
        for (List<String> invalid : List.of(List.of("same", "same"), List.of("bad id"), List.of("a".repeat(257)),
                Collections.nCopies(MAX_RECIPES + 1, "meal"), Collections.<String>singletonList(null))) {
            official.ids = invalid;
            assertThrows(RuntimeException.class, () -> service.list(POT));
        }
    }

    @Test void inspectionRejectsForeignSourceGroupOrIdButPreservesAbsence() {
        var official = new Provider(OFFICIAL);
        var service = service(official);
        for (Key wrong : List.of(new Key(FARMERS_POT, KEY.id()),
                new Key(new Group(OFFICIAL.id(), "BOARD", "CHOPPING"), KEY.id()), new Key(POT, "different"))) {
            official.definition = Optional.of(new Definition(wrong, Map.of()));
            assertThrows(IllegalStateException.class, () -> service.inspect(KEY));
        }
        official.definition = Optional.empty();
        assertEquals(Optional.empty(), service.inspect(KEY));
    }

    @Test void serviceClosureRejectsRetainedReferenceWithoutClosingBorrowedProviders() {
        var official = new Provider(OFFICIAL);
        var farmers = new Provider(FARMERS);
        var service = service(official, farmers);
        CulinaryCatalog retained = service;
        Definition detached = retained.inspect(KEY).orElseThrow();
        int calls = official.calls.size();
        service.close(); service.close();
        for (var read : readForms()) assertThrows(IllegalStateException.class, () -> read.apply(service));
        assertThrows(IllegalStateException.class, retained::sources);
        assertEquals(calls, official.calls.size());
        assertEquals(0, official.closes); assertEquals(0, farmers.closes);
        assertEquals(OFFICIAL.id(), detached.fields().get("provider"));
        assertEquals(List.of(OFFICIAL), official.sources());
    }

    @Test void providerCallbackClosureInvalidatesEveryOuterReadWithoutTakingOwnership() {
        for (var read : readForms()) {
            var official = new Provider(OFFICIAL);
            var service = service(official);
            official.onRead = service::close;
            assertThrows(IllegalStateException.class, () -> read.apply(service));
            assertThrows(IllegalStateException.class, service::sources);
            assertEquals(0, official.closes);
        }
    }

    @Test void swallowedReentrancyInvalidatesOuterReadsAndNextInvocationRecovers() {
        for (var read : readForms()) {
            var official = new Provider(OFFICIAL);
            var service = service(official);
            official.onRead = () -> assertThrows(IllegalStateException.class, service::sources);
            assertThrows(IllegalStateException.class, () -> read.apply(service));
            official.onRead = () -> {};
            assertEquals(List.of(KEY.id()), service.list(POT));
        }
    }

    @Test void providerExceptionsAndNullResultsDoNotPoisonLaterCalls() {
        for (var read : readForms()) {
            var official = new Provider(OFFICIAL);
            var service = service(official);
            official.onRead = () -> { throw new IllegalStateException("Provider unavailable"); };
            assertThrows(IllegalStateException.class, () -> read.apply(service));
            official.onRead = () -> {};
            assertEquals(List.of(KEY.id()), service.list(POT));
        }
        for (String operation : List.of("sources", "summary", "list", "inspect")) {
            var official = new Provider(OFFICIAL);
            var service = service(official);
            switch (operation) {
                case "sources" -> { official.available = null; assertThrows(NullPointerException.class, service::sources); }
                case "summary" -> { official.counts = null; assertThrows(NullPointerException.class, () -> service.summary(OFFICIAL.id())); }
                case "list" -> { official.ids = null; assertThrows(NullPointerException.class, () -> service.list(POT)); }
                case "inspect" -> { official.definition = null; assertThrows(NullPointerException.class, () -> service.inspect(KEY)); }
                default -> throw new AssertionError(operation);
            }
            official.available = List.of(OFFICIAL);
            assertEquals(List.of(OFFICIAL), service.sources());
        }
    }

    private static CulinaryCatalogService service(Provider... providers) {
        var routes = new LinkedHashMap<String, CulinaryCatalog>();
        for (Provider provider : providers) routes.put(provider.source.id(), provider);
        return new CulinaryCatalogService(routes);
    }

    private static List<Function<CulinaryCatalogService, Object>> readForms() {
        return List.of(CulinaryCatalogService::sources, service -> service.summary(OFFICIAL.id()),
                service -> service.list(POT), service -> service.inspect(KEY));
    }

    private static final class Provider implements CulinaryCatalog, AutoCloseable {
        final Source source;
        final List<String> calls = new ArrayList<>();
        List<Source> available;
        Summary counts;
        List<String> ids = new ArrayList<>(List.of(KEY.id()));
        Optional<Definition> definition;
        Runnable onRead = () -> {};
        int closes;

        Provider(Source source) {
            this.source = source;
            Group group = source.equals(OFFICIAL) ? POT : FARMERS_POT;
            available = new ArrayList<>(List.of(source));
            counts = new Summary(source, Map.of(group, 1));
            definition = Optional.of(new Definition(new Key(group, KEY.id()), Map.of("provider", source.id())));
        }

        private void read(String name) { calls.add(name); onRead.run(); }
        public List<Source> sources() { read("sources"); return available; }
        public Summary summary(String sourceId) { assertEquals(source.id(), sourceId); read("summary"); return counts; }
        public List<String> list(Group group) { assertEquals(source.id(), group.sourceId()); read("list"); return ids; }
        public Optional<Definition> inspect(Key key) { assertEquals(source.id(), key.group().sourceId()); read("inspect"); return definition; }
        @Override public void close() { closes++; }
    }
}
