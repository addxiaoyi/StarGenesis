package dev.stargenesis.paper.integration;

import dev.stargenesis.integrations.CulinaryCatalog;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class CulinaryCatalogControllerTest {
    private static final CulinaryCatalog.Source COOKERY = new CulinaryCatalog.Source("cookery.official", "1".repeat(40),
            CulinaryCatalog.Consistency.LEASED_GENERATION);
    private static final CulinaryCatalog.Source FARMERS = new CulinaryCatalog.Source("farmersdelight", "2".repeat(40),
            CulinaryCatalog.Consistency.OBSERVED_READ);
    private static final CulinaryCatalog.Group POT = new CulinaryCatalog.Group(COOKERY.id(), "POT", "POT");
    private static final CulinaryCatalog.Key KEY = new CulinaryCatalog.Key(POT, "test:dish");

    @Test void sourcesExposeBothExactRevisionsAndDifferentConsistencyBoundaries() {
        var fixture = new Fixture();
        fixture.sources = List.of(FARMERS, COOKERY);
        assertTrue(fixture.handle("sources"));
        assertEquals(List.of("sources"), fixture.calls);
        assertEquals(3, fixture.messages.size());
        assertTrue(fixture.messages.getFirst().contains("sources=2"));
        assertTrue(fixture.messages.get(1).contains(COOKERY.id() + " · revision=" + COOKERY.revision() + " · consistency=LEASED_GENERATION"));
        assertTrue(fixture.messages.getLast().contains(FARMERS.id() + " · revision=" + FARMERS.revision() + " · consistency=OBSERVED_READ"));
    }

    @Test void groupsReadOnlyTheRequestedSourceAndPageSortedNativeGroups() {
        var fixture = new Fixture();
        var groups = new LinkedHashMap<CulinaryCatalog.Group, Integer>();
        for (int index = 31; index >= 0; index--)
            groups.put(new CulinaryCatalog.Group(COOKERY.id(), "STATION", String.format("F%02d", index)), index);
        fixture.summary = new CulinaryCatalog.Summary(COOKERY, groups);
        fixture.handle("groups", COOKERY.id(), "2");
        assertEquals(List.of("summary:" + COOKERY.id()), fixture.calls);
        assertEquals(17, fixture.messages.size());
        assertEquals("STATION/F16=16", fixture.messages.get(1));
        assertEquals("STATION/F31=31", fixture.messages.getLast());
        assertTrue(fixture.messages.getFirst().contains("consistency=LEASED_GENERATION"));
        assertTrue(fixture.messages.getFirst().contains("detached metadata"));
    }

    @Test void listPreservesTheSharedServiceOrderAndReturnsOnlySixteenIds() {
        var fixture = new Fixture();
        fixture.ids = IntStream.range(0, CulinaryCatalog.MAX_RECIPES).mapToObj(index -> "test:r" + index).toList();
        fixture.handle("list", COOKERY.id(), "POT", "POT", "2");
        assertEquals(List.of("list:" + POT), fixture.calls);
        assertEquals(17, fixture.messages.size());
        assertEquals("test:r16", fixture.messages.get(1));
        assertEquals("test:r31", fixture.messages.getLast());
        assertTrue(fixture.messages.getFirst().contains("detached metadata"));
    }

    @Test void inspectUsesOnlyTheQualifiedKeyAndPagesFieldsByKey() {
        var fixture = new Fixture();
        var fields = new LinkedHashMap<String, Object>();
        for (int index = 31; index >= 0; index--) fields.put(String.format("field%02d", index), index);
        fixture.definition = Optional.of(new CulinaryCatalog.Definition(KEY, fields));
        fixture.handle("inspect", COOKERY.id(), "POT", "POT", KEY.id(), "2");
        assertEquals(List.of("inspect:" + KEY), fixture.calls);
        assertEquals(17, fixture.messages.size());
        assertEquals("field16=16", fixture.messages.get(1));
        assertEquals("field31=31", fixture.messages.getLast());
        assertTrue(fixture.messages.getFirst().contains("fields=32 · page=2 · detached metadata"));
    }

    @Test void missingDefinitionsAndEmptySourcesRemainExplicitlyEmpty() {
        var fixture = new Fixture();
        fixture.handle("sources");
        assertEquals(List.of("共享料理目录 · sources=0 · detached metadata"), fixture.messages);
        fixture.messages.clear();
        fixture.handle("inspect", COOKERY.id(), "POT", "POT", KEY.id());
        assertEquals(1, fixture.messages.size());
        assertTrue(fixture.messages.getFirst().contains("配方元数据未提供"));
        assertEquals(2, fixture.calls.size());
    }

    @Test void malformedArgumentsNeverReadTheSharedCatalogOrEchoTheirContent() {
        var fixture = new Fixture();
        List<String[]> invalid = Arrays.asList(null, new String[0], new String[]{null}, new String[]{""},
                new String[]{"secret-unknown"}, new String[]{"sources", "1"}, new String[]{"groups"},
                new String[]{"groups", "bad/source"}, new String[]{"groups", COOKERY.id(), "0"},
                new String[]{"groups", COOKERY.id(), "9"}, new String[]{"groups", COOKERY.id(), "1", "extra"},
                new String[]{"list", COOKERY.id(), "POT"}, new String[]{"list", COOKERY.id(), "POT", "POT", "257"},
                new String[]{"list", COOKERY.id(), "POT", "POT", "-1"},
                new String[]{"list", COOKERY.id(), "POT", "POT", "1.0"},
                new String[]{"inspect", COOKERY.id(), "POT", "POT", "secret\nid"},
                new String[]{"inspect", COOKERY.id(), "POT", "POT", "secret\u202eid"},
                new String[]{"inspect", COOKERY.id(), "POT", "POT", "secret\ud800id"},
                new String[]{"inspect", COOKERY.id(), "POT", "POT", "x".repeat(257)},
                new String[]{"inspect", COOKERY.id(), "POT", "POT", KEY.id(), "9"},
                new String[]{"inspect", COOKERY.id(), "POT", "POT", KEY.id(), "1", "extra"});
        for (String[] args : invalid) assertDoesNotThrow(() -> fixture.controller.handle(fixture.sender, args));
        assertTrue(fixture.calls.isEmpty());
        assertEquals(invalid.size(), fixture.messages.size());
        assertTrue(fixture.messages.stream().noneMatch(line -> line.contains("secret")));
    }

    @Test void unknownSourcesAndWrongNativeGroupsAreNotSilentlyMappedToAnotherProvider() {
        var fixture = new Fixture();
        fixture.onRead = () -> { throw new IllegalArgumentException("secret absent source"); };
        fixture.handle("groups", "unknown.source");
        fixture.handle("list", "unknown.source", "OTHER", "UNKNOWN");
        fixture.handle("inspect", "unknown.source", "OTHER", "UNKNOWN", "bare_id");
        assertEquals(3, fixture.calls.size());
        assertTrue(fixture.calls.stream().allMatch(call -> call.contains("unknown.source")));
        assertTrue(fixture.messages.stream().noneMatch(line -> line.contains("secret")));
    }

    @Test void everyPagedActionAcceptsItsBudgetBoundaryAndNeverReadsAnExtraPage() {
        var fixture = new Fixture();
        var groups = new LinkedHashMap<CulinaryCatalog.Group, Integer>();
        var fields = new LinkedHashMap<String, Object>();
        for (int index = 0; index < 128; index++) {
            groups.put(new CulinaryCatalog.Group(COOKERY.id(), "POT", String.format("F%03d", index)), 0);
            fields.put(String.format("field%03d", index), index);
        }
        fixture.summary = new CulinaryCatalog.Summary(COOKERY, groups);
        fixture.ids = IntStream.range(0, CulinaryCatalog.MAX_RECIPES).mapToObj(index -> "r" + index).toList();
        fixture.definition = Optional.of(new CulinaryCatalog.Definition(KEY, fields));
        fixture.handle("groups", COOKERY.id(), "8");
        assertEquals(17, fixture.messages.size());
        assertEquals("POT/F127=0", fixture.messages.getLast());
        fixture.messages.clear();
        fixture.handle("list", COOKERY.id(), "POT", "POT", "256");
        assertEquals(17, fixture.messages.size());
        assertEquals("r4095", fixture.messages.getLast());
        fixture.messages.clear();
        fixture.handle("inspect", COOKERY.id(), "POT", "POT", KEY.id(), "8");
        assertEquals(17, fixture.messages.size());
        assertEquals("field127=127", fixture.messages.getLast());
        assertEquals(3, fixture.calls.size());
    }

    @Test void validPagesPastTheAvailableDataEmitOnlyTheirHeader() {
        var fixture = new Fixture();
        fixture.definition = Optional.of(new CulinaryCatalog.Definition(KEY, Map.of("one", 1)));
        fixture.handle("groups", COOKERY.id(), "8");
        fixture.handle("list", COOKERY.id(), "POT", "POT", "256");
        fixture.handle("inspect", COOKERY.id(), "POT", "POT", KEY.id(), "8");
        assertEquals(3, fixture.messages.size());
        assertTrue(fixture.messages.stream().allMatch(line -> line.contains("detached metadata")));
    }

    @Test void metadataLinesArePlainAndBoundedWithoutSplittingUnicodeCharacters() {
        var fixture = new Fixture();
        fixture.definition = Optional.of(new CulinaryCatalog.Definition(KEY,
                Map.of("danger\n§\u202e\ud800", "<click:run_command:'/secret'>\n§\u202e\ud800" + "🚀".repeat(450))));
        fixture.handle("inspect", COOKERY.id(), "POT", "POT", KEY.id());
        assertEquals(2, fixture.messages.size());
        assertTrue(fixture.messages.getLast().contains("<click:run_command:"));
        for (String line : fixture.messages) {
            assertTrue(line.codePointCount(0, line.length()) <= 512);
            assertFalse(line.codePoints().anyMatch(point -> Character.isISOControl(point) || point == '§'
                    || Character.getType(point) == Character.FORMAT || Character.getType(point) == Character.SURROGATE));
        }
        assertTrue(fixture.messages.getLast().endsWith("…"));
    }

    @Test void sourceListsRejectNullDuplicateAndOverBudgetContentsBeforeSending() {
        for (List<CulinaryCatalog.Source> sources : Arrays.asList(null, Arrays.asList(COOKERY, null), List.of(COOKERY, COOKERY),
                IntStream.range(0, 17).mapToObj(index -> new CulinaryCatalog.Source("source" + index, "3".repeat(40),
                        CulinaryCatalog.Consistency.OBSERVED_READ)).toList())) {
            var fixture = new Fixture();
            fixture.sources = sources;
            fixture.handle("sources");
            assertEquals(1, fixture.calls.size());
            assertEquals(1, fixture.messages.size());
            assertFalse(fixture.messages.getFirst().contains("sources="));
        }
    }

    @Test void sourceListBudgetIsCheckedBeforeAnyMembersAreRead() {
        var fixture = new Fixture();
        fixture.sources = new java.util.AbstractList<>() {
            @Override public CulinaryCatalog.Source get(int index) { throw new AssertionError("No source iteration"); }
            @Override public int size() { return 17; }
        };
        fixture.handle("sources");
        assertEquals(1, fixture.messages.size());
        assertTrue(fixture.messages.getFirst().contains("暂不可用"));
    }

    @Test void recipeListsRejectNullDuplicateIllegalAndOverBudgetIdsBeforeTheirHeader() {
        for (List<String> ids : Arrays.asList(null, Arrays.asList("test:one", null), List.of("same", "same"),
                List.of("secret\ncommand"), IntStream.range(0, 4097).mapToObj(index -> "r" + index).toList())) {
            var fixture = new Fixture();
            fixture.ids = ids;
            fixture.handle("list", COOKERY.id(), "POT", "POT");
            assertEquals(1, fixture.calls.size());
            assertEquals(1, fixture.messages.size());
            assertFalse(fixture.messages.getFirst().contains("total="));
            assertFalse(fixture.messages.getFirst().contains("secret"));
        }
    }

    @Test void mismatchedSummaryAndDefinitionIdentitiesCannotBePresentedUnderTheRequestedSource() {
        var fixture = new Fixture();
        fixture.summary = new CulinaryCatalog.Summary(FARMERS, Map.of());
        fixture.handle("groups", COOKERY.id());
        fixture.definition = Optional.of(new CulinaryCatalog.Definition(new CulinaryCatalog.Key(
                new CulinaryCatalog.Group(FARMERS.id(), "COOKING_POT", "COOKING_POT"), KEY.id()), Map.of()));
        fixture.handle("inspect", COOKERY.id(), "POT", "POT", KEY.id());
        assertEquals(2, fixture.messages.size());
        assertTrue(fixture.messages.stream().allMatch(line -> line.contains("暂不可用")));
    }

    @Test void deniedCommandsAndCompletionNeverReadTheCatalog() {
        var fixture = new Fixture();
        fixture.allowed = false;
        fixture.handle("sources");
        assertEquals(List.of("StarGenesis: permission denied (stargenesis.culinary)"), fixture.messages);
        assertEquals(List.of(), fixture.controller.complete(fixture.sender, new String[]{""}));
        assertTrue(fixture.calls.isEmpty());
    }

    @Test void permissionAndContextFailuresAreIsolatedWithoutInformationDisclosure() {
        var fixture = new Fixture();
        fixture.onPermission = () -> { throw new NoSuchMethodError("secret permission details"); };
        assertDoesNotThrow(() -> fixture.handle("sources"));
        assertEquals(List.of(), fixture.controller.complete(fixture.sender, new String[]{""}));
        assertTrue(fixture.calls.isEmpty());
        assertTrue(fixture.messages.isEmpty());
    }

    @Test void unsupportedHostPlayerAndThreadContextsFailBeforePermissionAndCatalogReads() {
        for (String defect : List.of("disabled", "host-server", "sender-server", "platform", "version", "thread",
                "offline", "region", "reconnect")) {
            var fixture = new Fixture();
            fixture.change(defect);
            fixture.controller.handle(fixture.player, new String[]{"sources"});
            assertEquals(0, fixture.permissions, defect);
            assertTrue(fixture.calls.isEmpty(), defect);
            assertTrue(fixture.messages.isEmpty(), defect);
        }
    }

    @Test void accessCallbacksCannotChangeTheCapturedInspectionRequest() {
        for (String stage : List.of("permission", "context")) {
            var fixture = new Fixture();
            var fields = new LinkedHashMap<String, Object>();
            for (int index = 31; index >= 0; index--) fields.put(String.format("field%02d", index), index);
            fixture.definition = Optional.of(new CulinaryCatalog.Definition(KEY, fields));
            String[] arguments = {"inspect", COOKERY.id(), "POT", "POT", KEY.id(), "2"};
            Runnable callback = () -> {
                arguments[0] = "sources"; arguments[1] = FARMERS.id(); arguments[4] = "test:other"; arguments[5] = "1";
            };
            if (stage.equals("permission")) fixture.onPermission = callback;
            else fixture.onContext = callback;
            assertTrue(fixture.controller.handle(fixture.player, arguments));
            assertArrayEquals(new String[]{"sources", FARMERS.id(), "POT", "POT", "test:other", "1"}, arguments);
            assertEquals(List.of("inspect:" + KEY), fixture.calls);
            assertEquals(17, fixture.messages.size());
            assertEquals("field16=16", fixture.messages.get(1));
            assertEquals("field31=31", fixture.messages.getLast());
            assertTrue(fixture.messages.getFirst().contains("fields=32 · page=2 · detached metadata"));
        }
    }

    @Test void accessCallbacksCannotChangeTheCapturedCompletionPrefix() {
        for (String stage : List.of("permission", "context")) {
            var fixture = new Fixture();
            String[] arguments = {"INSPECT", "FARM"};
            Runnable callback = () -> { arguments[0] = "sources"; arguments[1] = "cook"; };
            if (stage.equals("permission")) fixture.onPermission = callback;
            else fixture.onContext = callback;
            assertEquals(List.of(FARMERS.id()), fixture.controller.complete(fixture.player, arguments));
            assertArrayEquals(new String[]{"sources", "cook"}, arguments);
            assertTrue(fixture.calls.isEmpty());
            assertTrue(fixture.messages.isEmpty());
        }
    }

    @Test void permissionCallbackContextChangesCannotReachTheCatalog() {
        for (String defect : List.of("disabled", "host-server", "sender-server", "platform", "version", "thread",
                "offline", "region", "reconnect", "close")) {
            var fixture = new Fixture();
            fixture.onPermission = () -> fixture.change(defect);
            fixture.controller.handle(fixture.player, new String[]{"sources"});
            assertTrue(fixture.calls.isEmpty(), defect);
            assertTrue(fixture.messages.isEmpty(), defect);
        }
    }

    @Test void changesDuringSharedReadsDiscardResultsForEveryEntrypoint() {
        for (String[] command : commands()) {
            for (String defect : List.of("permission", "disabled", "host-server", "sender-server", "platform", "version",
                    "thread", "offline", "region", "reconnect", "close")) {
                var fixture = new Fixture();
                fixture.onRead = () -> fixture.change(defect);
                fixture.controller.handle(fixture.player, command);
                assertEquals(1, fixture.calls.size(), command[0] + ":" + defect);
                assertTrue(fixture.messages.isEmpty(), command[0] + ":" + defect);
            }
        }
    }

    @Test void aChangedPlayerUuidCannotReceiveTheOriginalConnectionsMetadata() {
        var fixture = new Fixture();
        fixture.onRead = () -> fixture.playerId = new UUID(0, 31);
        fixture.controller.handle(fixture.player, new String[]{"sources"});
        assertEquals(1, fixture.calls.size());
        assertTrue(fixture.messages.isEmpty());
    }

    @Test void revocationAndShutdownAfterTheHeaderStopEveryRemainingLine() {
        for (String defect : List.of("permission", "disabled", "host-server", "sender-server", "platform", "version",
                "thread", "offline", "region", "reconnect", "close")) {
            var fixture = new Fixture();
            fixture.sources = List.of(COOKERY, FARMERS);
            fixture.onReply = () -> fixture.change(defect);
            fixture.controller.handle(fixture.player, new String[]{"sources"});
            assertEquals(1, fixture.messages.size(), defect);
            assertEquals(1, fixture.replies, defect);
        }
    }

    @Test void permissionRevocationPermanentlyInvalidatesTheInvocationEvenIfImmediatelyRestored() {
        var fixture = new Fixture();
        fixture.sources = List.of(COOKERY, FARMERS);
        var revoked = new AtomicBoolean();
        fixture.onReply = () -> {
            fixture.allowed = false;
            fixture.onPermission = () -> {
                if (revoked.compareAndSet(false, true)) fixture.allowed = false;
                else fixture.allowed = true;
            };
        };
        fixture.handle("sources");
        assertEquals(1, fixture.messages.size());
        fixture.allowed = true;
        fixture.onReply = () -> { };
        fixture.onPermission = () -> { };
        fixture.handle("sources");
        assertEquals(4, fixture.messages.size());
    }

    @Test void readExceptionsAndLinkageErrorsAreContainedWithoutLeakingTheirMessages() {
        for (boolean linkage : List.of(false, true)) {
            var fixture = new Fixture();
            fixture.onRead = () -> {
                if (linkage) throw new NoSuchMethodError("secret provider details");
                throw new IllegalStateException("secret provider details");
            };
            assertDoesNotThrow(() -> fixture.handle("sources"));
            assertEquals(1, fixture.messages.size());
            assertTrue(fixture.messages.getFirst().contains("暂不可用"));
            assertFalse(fixture.messages.getFirst().contains("secret"));
            assertEquals(1, fixture.calls.size());
            fixture.onRead = () -> { };
            fixture.handle("sources");
            assertEquals(2, fixture.calls.size());
        }
    }

    @Test void nullSummaryAndOptionalResultsAreHandledWithoutPublishingSuccess() {
        var fixture = new Fixture();
        fixture.summary = null;
        fixture.definition = null;
        fixture.handle("groups", COOKERY.id());
        fixture.handle("inspect", COOKERY.id(), "POT", "POT", KEY.id());
        assertEquals(2, fixture.messages.size());
        assertTrue(fixture.messages.stream().allMatch(line -> line.contains("暂不可用")));
    }

    @Test void reentrantCommandAndCompletionDuringReadsCancelTheOuterInvocation() {
        for (boolean completion : List.of(false, true)) {
            var fixture = new Fixture();
            fixture.onRead = () -> {
                if (completion) assertEquals(List.of(), fixture.controller.complete(fixture.sender, new String[]{""}));
                else fixture.handle("sources");
            };
            fixture.handle("sources");
            assertEquals(1, fixture.calls.size());
            assertTrue(fixture.messages.isEmpty());
            fixture.onRead = () -> { };
            fixture.handle("sources");
            assertEquals(2, fixture.calls.size());
            assertEquals(1, fixture.messages.size());
        }
    }

    @Test void permissionAndDeliveryReentryCancelOuterCallsAcrossDifferentSenders() {
        var fixture = new Fixture();
        fixture.sources = List.of(COOKERY, FARMERS);
        fixture.onPermission = () -> fixture.controller.handle(fixture.player, new String[]{"sources"});
        fixture.handle("sources");
        assertTrue(fixture.calls.isEmpty());
        assertTrue(fixture.messages.isEmpty());
        fixture.onPermission = () -> { };
        fixture.onReply = () -> assertEquals(List.of(), fixture.controller.complete(fixture.player, new String[]{""}));
        fixture.handle("sources");
        assertEquals(1, fixture.calls.size());
        assertEquals(1, fixture.messages.size());
    }

    @Test void sourceCollectionCallbacksCannotReenterAndPublishAnOuterSnapshot() {
        var fixture = new Fixture();
        fixture.sources = new java.util.AbstractList<>() {
            @Override public CulinaryCatalog.Source get(int index) {
                fixture.handle("sources");
                return COOKERY;
            }
            @Override public int size() { return 1; }
        };
        fixture.handle("sources");
        assertEquals(1, fixture.calls.size());
        assertTrue(fixture.messages.isEmpty());
    }

    @Test void failedDeliveriesStopWithoutFallbackRetryOrFurtherReads() {
        for (boolean linkage : List.of(false, true)) {
            var fixture = new Fixture();
            fixture.sources = List.of(COOKERY, FARMERS);
            fixture.onReply = () -> {
                if (linkage) throw new NoSuchMethodError("secret send failure");
                throw new IllegalStateException("secret send failure");
            };
            assertDoesNotThrow(() -> fixture.handle("sources"));
            assertEquals(1, fixture.replies);
            assertEquals(1, fixture.calls.size());
            assertEquals(1, fixture.messages.size());
        }
    }

    @Test void closeIsPermanentForCommandsCompletionAndInflightReads() {
        var fixture = new Fixture();
        fixture.onRead = fixture.controller::close;
        fixture.handle("sources");
        fixture.controller.close();
        fixture.onRead = () -> { };
        fixture.handle("sources");
        assertEquals(List.of(), fixture.controller.complete(fixture.sender, new String[]{""}));
        assertEquals(1, fixture.calls.size());
        assertTrue(fixture.messages.isEmpty());
    }

    @Test void completionUsesOnlyFixedActionAndSourceTokens() {
        var fixture = new Fixture();
        fixture.onRead = () -> { throw new AssertionError("Completion must never read catalog"); };
        assertEquals(List.of("sources", "groups", "list", "inspect"), fixture.controller.complete(fixture.sender, new String[]{""}));
        assertEquals(List.of("sources"), fixture.controller.complete(fixture.sender, new String[]{"SO"}));
        assertEquals(List.of(COOKERY.id(), FARMERS.id()), fixture.controller.complete(fixture.sender, new String[]{"groups", ""}));
        assertEquals(List.of(FARMERS.id()), fixture.controller.complete(fixture.sender, new String[]{"INSPECT", "FARM"}));
        assertEquals(List.of(), fixture.controller.complete(fixture.sender, new String[]{"list", COOKERY.id(), ""}));
        assertEquals(List.of(), fixture.controller.complete(fixture.sender, new String[]{"sources", ""}));
        assertEquals(List.of(), fixture.controller.complete(fixture.sender, new String[]{"unknown", ""}));
        assertTrue(fixture.calls.isEmpty());
        assertTrue(fixture.messages.isEmpty());
    }

    @Test void completionRejectsMalformedArgumentsAndLosesResultsAfterContextChange() {
        var fixture = new Fixture();
        for (String[] args : Arrays.asList(null, new String[0], new String[]{null}, new String[]{"secret\n"},
                new String[]{"x".repeat(257)}, new String[]{"groups", null}, new String[]{"", ""}))
            assertEquals(List.of(), fixture.controller.complete(fixture.sender, args));
        fixture.onPermission = () -> fixture.enabled = false;
        assertEquals(List.of(), fixture.controller.complete(fixture.sender, new String[]{""}));
        assertTrue(fixture.calls.isEmpty());
        assertTrue(fixture.messages.isEmpty());
    }

    @Test void constructorRejectsMissingInputsAndChangingHostServerIdentity() {
        var fixture = new Fixture();
        assertThrows(NullPointerException.class, () -> new CulinaryCatalogController(null, fixture.catalog));
        assertThrows(NullPointerException.class, () -> new CulinaryCatalogController(fixture.host, null));
        var reads = new int[]{0};
        Plugin changing = proxy(Plugin.class, (name, args) -> {
            if (name.equals("getServer")) return reads[0]++ == 0 ? fixture.server : fixture.foreignServer;
            throw new AssertionError(name);
        });
        assertThrows(IllegalStateException.class, () -> new CulinaryCatalogController(changing, fixture.catalog));
    }

    private static List<String[]> commands() {
        return List.of(new String[]{"sources"}, new String[]{"groups", COOKERY.id()},
                new String[]{"list", COOKERY.id(), "POT", "POT"},
                new String[]{"inspect", COOKERY.id(), "POT", "POT", KEY.id()});
    }

    private static final class Fixture {
        private boolean allowed = true, enabled = true, primary = true, online = true, owned = true;
        private String platform = "Paper", minecraft = "1.21.11";
        private int permissions, replies;
        private Runnable onRead = () -> { }, onReply = () -> { }, onPermission = () -> { }, onContext = () -> { };
        private final List<String> messages = new ArrayList<>();
        private final List<String> calls = new ArrayList<>();
        private List<CulinaryCatalog.Source> sources = List.of();
        private CulinaryCatalog.Summary summary = new CulinaryCatalog.Summary(COOKERY, Map.of(POT, 2));
        private List<String> ids = List.of("test:one", "test:two");
        private Optional<CulinaryCatalog.Definition> definition = Optional.empty();
        private UUID playerId = new UUID(0, 3);
        private Player connected;
        private final Server foreignServer = proxy(Server.class, (name, args) -> { throw new AssertionError(name); });
        private final Server server = proxy(Server.class, (name, args) -> switch (name) {
            case "isPrimaryThread" -> primary;
            case "getName" -> platform;
            case "getMinecraftVersion" -> minecraft;
            case "isOwnedByCurrentRegion" -> owned;
            case "getPlayer" -> connected;
            default -> throw new AssertionError(name);
        });
        private Server hostServer = server, senderServer = server;
        private final Plugin host = proxy(Plugin.class, (name, args) -> switch (name) {
            case "getServer" -> { onContext.run(); yield hostServer; }
            case "isEnabled" -> enabled;
            default -> throw new AssertionError(name);
        });
        private final CommandSender sender = proxy(CommandSender.class, this::senderCall);
        private final Player player = player();
        private final CulinaryCatalog catalog = new CulinaryCatalog() {
            private void read(String call) { calls.add(call); onRead.run(); }
            @Override public List<Source> sources() { read("sources"); return sources; }
            @Override public Summary summary(String sourceId) { read("summary:" + sourceId); return summary; }
            @Override public List<String> list(Group group) { read("list:" + group); return ids; }
            @Override public Optional<Definition> inspect(Key key) { read("inspect:" + key); return definition; }
        };
        private final CulinaryCatalogController controller = new CulinaryCatalogController(host, catalog);

        private Fixture() { connected = player; }

        private Object senderCall(String name, Object[] args) {
            return switch (name) {
                case "getServer" -> senderServer;
                case "hasPermission" -> {
                    assertEquals(CulinaryCatalogController.PERMISSION, args[0]);
                    permissions++;
                    onPermission.run();
                    yield allowed;
                }
                case "sendMessage" -> {
                    replies++;
                    messages.add((String) args[0]);
                    onReply.run();
                    yield null;
                }
                default -> throw new AssertionError(name);
            };
        }

        private Player player() {
            return proxy(Player.class, (name, args) -> switch (name) {
                case "getUniqueId" -> playerId;
                case "isOnline" -> online;
                default -> senderCall(name, args);
            });
        }

        private boolean handle(String... args) { return controller.handle(sender, args); }

        private void change(String defect) {
            switch (defect) {
                case "permission" -> allowed = false;
                case "disabled" -> enabled = false;
                case "host-server" -> hostServer = foreignServer;
                case "sender-server" -> senderServer = foreignServer;
                case "platform" -> platform = "Folia";
                case "version" -> minecraft = "1.21.10";
                case "thread" -> primary = false;
                case "offline" -> online = false;
                case "region" -> owned = false;
                case "reconnect" -> connected = player();
                case "close" -> controller.close();
                default -> throw new AssertionError(defect);
            }
        }
    }

    private static <T> T proxy(Class<T> type, BiFunction<String, Object[], Object> operation) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (ignored, method, args) -> operation.apply(method.getName(), args)));
    }
}
