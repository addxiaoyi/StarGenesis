package dev.stargenesis.paper.cookery;

import dev.stargenesis.integrations.CulinaryCatalog;
import io.papermc.paper.plugin.configuration.PluginMeta;
import io.papermc.paper.plugin.lifecycle.event.LifecycleEventManager;
import io.papermc.paper.plugin.provider.classloader.ConfiguredPluginClassLoader;
import io.papermc.paper.plugin.provider.classloader.PluginClassLoaderGroup;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.UnsafeValues;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

@ResourceLock("Bukkit.server")
class CookeryUpstreamControllerTest {
    private static final String API = "net.kaleidoscope.cookery.api.KaleidoscopeCookeryAPI";
    private static final String ENGINE = "net.momirealms.craftengine.bukkit.plugin.BukkitCraftEngine";
    private static final String ENGINE_PLUGIN = "net.momirealms.craftengine.bukkit.plugin.CraftEnginePlugin";
    private static final UUID PLAYER = new UUID(0, 401);
    @TempDir Path directory;

    @Test void officialStatusUsesOnePinnedSnapshotAndReleasesTheRealLease() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.command("status");
            assertEquals(8, fixture.messages.size());
            assertTrue(fixture.messages.getFirst().startsWith("官方 Cookery 1.4.0 · "));
            assertTrue(fixture.messages.getFirst().contains("recipes=4"));
            assertTrue(fixture.messages.contains("POT=2"));
            assertEquals(1, fixture.integer(fixture.registry, "snapshotReads"));
            fixture.assertReleased(1);
        }
    }

    @Test void allFourOfficialFamiliesListAndInspectDetachedDefinitions() throws Exception {
        try (var fixture = new Fixture(directory)) {
            for (String[] recipe : List.of(new String[]{"POT", "ACCURATE", "test:rice"}, new String[]{"POT", "FLEX", "test:stew"},
                    new String[]{"CHOPPING_BOARD", "CHOPPING", "test:sliced"}, new String[]{"TEAPOT", "TEAPOT", "test:tea"})) {
                fixture.messages.clear();
                fixture.command("list", recipe[0], recipe[1]);
                assertEquals(2, fixture.messages.size());
                assertEquals(recipe[2], fixture.messages.getLast());
                fixture.messages.clear();
                fixture.command("inspect", recipe[0], recipe[1], recipe[2]);
                assertTrue(fixture.messages.getFirst().contains(recipe[2]));
                assertTrue(fixture.messages.size() >= 3);
                assertFalse(fixture.messages.stream().anyMatch(line -> line.contains("暂不可用")));
            }
            fixture.assertReleased(8);
        }
    }

    @Test void commandRetainsItsRequestWhenHostPermissionOrDiscoveryRewritesTheOriginalArguments() throws Exception {
        for (String callback : List.of("host", "permission", "discovery")) {
            try (var fixture = new Fixture(directory)) {
                String[] args = {"inspect", "POT", "ACCURATE", "test:rice"};
                Runnable rewrite = () -> { args[1] = "CHOPPING_BOARD"; args[2] = "CHOPPING"; args[3] = "test:sliced"; };
                switch (callback) {
                    case "host" -> fixture.duringHostServer = rewrite;
                    case "permission" -> fixture.duringPermission = rewrite;
                    case "discovery" -> fixture.duringLookup = rewrite;
                    default -> throw new AssertionError(callback);
                }
                fixture.command(args);
                assertArrayEquals(new String[]{"inspect", "CHOPPING_BOARD", "CHOPPING", "test:sliced"}, args, callback);
                assertTrue(fixture.messages.getFirst().startsWith("Cookery POT/ACCURATE/test:rice · "), callback);
                assertFalse(fixture.messages.stream().anyMatch(line -> line.contains("test:sliced")), callback);
                fixture.assertReleased(1);
            }
        }
    }

    @Test void completionRetainsItsTargetAndPrefixWhenHostPermissionDiscoveryOrRegistryRewritesTheArguments() throws Exception {
        for (String callback : List.of("host", "permission", "discovery", "registry")) {
            try (var fixture = new Fixture(directory)) {
                String[] args = {"inspect", "POT", "ACCURATE", "test:r"};
                Runnable rewrite = () -> { args[1] = "CHOPPING_BOARD"; args[2] = "CHOPPING"; args[3] = "test:s"; };
                switch (callback) {
                    case "host" -> fixture.duringHostServer = rewrite;
                    case "permission" -> fixture.duringPermission = rewrite;
                    case "discovery" -> fixture.duringLookup = rewrite;
                    case "registry" -> fixture.callback(fixture.registry, "duringRead", rewrite);
                    default -> throw new AssertionError(callback);
                }
                assertEquals(List.of("test:rice"), fixture.controller.complete(fixture.player, args), callback);
                assertArrayEquals(new String[]{"inspect", "CHOPPING_BOARD", "CHOPPING", "test:s"}, args, callback);
                assertTrue(fixture.messages.isEmpty());
                fixture.assertReleased(1);
            }
        }
    }

    @Test void accurateAndChoppingWeightsAreExposedWithoutRollingOutputs() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.command("inspect", "POT", "ACCURATE", "test:rice");
            assertTrue(fixture.messages.stream().anyMatch(line -> line.contains("test:meal@weight=3")));
            assertTrue(fixture.messages.stream().anyMatch(line -> line.contains("resultCount=2") && line.contains("cookingTime=80")));
            fixture.messages.clear();
            fixture.command("inspect", "CHOPPING_BOARD", "CHOPPING", "test:sliced");
            assertTrue(fixture.messages.stream().anyMatch(line -> line.contains("test:slices*3@weight=100")));
            assertTrue(fixture.messages.stream().anyMatch(line -> line.contains("SINGLE_EXTRA")));
        }
    }

    @Test void groupsPreserveTheUpstreamDeclaredTagOrder() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.command("groups");
            assertEquals(List.of("Cookery groups · equivalent=2 · seasoning=1", "equivalent test:grain",
                    "equivalent test:vegetable", "seasoning test:salt"), fixture.messages);
            fixture.assertReleased(1);
        }
    }

    @Test void allowedCallsOnlyTheExplicitMetadataPredicate() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.command("allowed", "POT", "test:rice");
            assertTrue(fixture.messages.getFirst().endsWith("allowed=true"));
            fixture.command("allowed", "STEAMER", "test:rice");
            assertTrue(fixture.messages.getLast().endsWith("allowed=false"));
            assertEquals(0, fixture.integer(fixture.registry, "listReads"));
            fixture.assertReleased(2);
        }
    }

    @Test void heatDistinguishesPropertyAlwaysHotAndBuiltinDetection() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.command("heat", "minecraft:campfire");
            assertTrue(fixture.messages.getFirst().contains("property=lit · expected=true"));
            Class<?> rule = fixture.heat.getClass().getDeclaredClasses()[0];
            fixture.field(fixture.heat, "current", rule.getConstructor(String.class, boolean.class).newInstance(null, false));
            fixture.messages.clear(); fixture.command("heat", "test:heater");
            assertTrue(fixture.messages.getFirst().contains("rule=always-hot"));
            fixture.field(fixture.heat, "current", null);
            fixture.messages.clear(); fixture.command("heat", "test:unknown");
            assertTrue(fixture.messages.getFirst().contains("rule=built-in-detection"));
            assertTrue(fixture.messages.getLast().contains("未查询方块"));
        }
    }

    @Test void absentProviderIsOptionalAndNextCommandRediscoversIt() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.installed = null; fixture.command("status");
            assertTrue(fixture.messages.getFirst().contains("未安装"));
            fixture.installed = fixture.provider; fixture.command("status");
            assertEquals(1, fixture.integer(fixture.registry, "snapshotReads"));
        }
    }

    @Test void exactSupportedVersionsAndProviderServerAreRequired() throws Exception {
        for (String reason : List.of("cookery-version", "provider-disabled", "provider-server")) {
            try (var fixture = new Fixture(directory)) {
                switch (reason) {
                    case "cookery-version" -> fixture.version = "1.4.1";
                    case "provider-disabled" -> fixture.providerEnabled = false;
                    case "provider-server" -> fixture.providerServer = null;
                    default -> throw new AssertionError(reason);
                }
                fixture.command("status");
                assertEquals(0, fixture.integer(fixture.registry, "snapshotReads"), reason);
                assertEquals(1, fixture.messages.size(), reason);
            }
        }
        try (var fixture = new Fixture(directory, false, "26.10")) {
            fixture.command("status");
            assertEquals(0, fixture.integer(fixture.registry, "snapshotReads"));
            assertEquals(1, fixture.messages.size());
        }
    }

    @Test void previousOfficialVersionIsRejectedBeforeRegistryOrLeaseAccess() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.version = "1.3.0";
            fixture.command("status");
            assertEquals(1, fixture.messages.size());
            assertTrue(fixture.catalog.sources().isEmpty());
            assertThrows(IllegalStateException.class,
                    () -> fixture.catalog.summary(CookeryCulinaryCatalog.SOURCE.id()));
            assertThrows(IllegalStateException.class,
                    () -> fixture.catalog.list(sharedGroup("POT", "FLEX")));
            assertThrows(IllegalStateException.class,
                    () -> fixture.catalog.inspect(sharedKey("POT", "FLEX", "test:stew")));
            assertEquals(0, fixture.integer(fixture.registry, "snapshotReads"));
            assertEquals(0, fixture.integer(fixture.registry, "listReads"));
            fixture.assertReleased(0);
        }
    }

    @Test void restoredOfficialVersionReadsEveryFamilyWithoutInventingAnExtraIngredientPolicy() throws Exception {
        try (var fixture = new Fixture(directory, false, "26.9.1", true)) {
            fixture.command("status");
            assertTrue(fixture.messages.getFirst().startsWith("官方 Cookery 1.3.0 · "));
            assertEquals(List.of(CookeryCulinaryCatalog.SOURCE), fixture.catalog.sources());
            var summary = fixture.catalog.summary(CookeryCulinaryCatalog.SOURCE.id());
            assertEquals(CookeryCulinaryCatalog.SOURCE, summary.source());
            assertEquals("648f69025a1defce3d4754917691a565af6c1a67", summary.source().revision());
            assertEquals(4, summary.total());
            assertEquals(11, summary.byGroup().size());
            for (var key : List.of(sharedKey("POT", "ACCURATE", "test:rice"), sharedKey("POT", "FLEX", "test:stew"),
                    sharedKey("CHOPPING_BOARD", "CHOPPING", "test:sliced"), sharedKey("TEAPOT", "TEAPOT", "test:tea"))) {
                assertEquals(List.of(key.id()), fixture.catalog.list(key.group()));
                assertEquals(key, fixture.catalog.inspect(key).orElseThrow().key());
            }
            fixture.messages.clear();
            fixture.command("inspect", "POT", "FLEX", "test:stew");
            assertTrue(fixture.messages.contains("useEquivalentFoods=true · useSeasonings=false"));
            assertFalse(fixture.messages.stream().anyMatch(line -> line.contains("allowExtraIngredients")));
            var fields = fixture.catalog.inspect(sharedKey("POT", "FLEX", "test:stew")).orElseThrow().fields();
            assertEquals(12, fields.size());
            assertFalse(fields.containsKey("allowExtraIngredients"));
            assertTrue(fields.containsKey("carrier")); assertNull(fields.get("carrier"));
            fixture.assertReleased(13);
        }
    }

    @Test void restoredRecipeShapeCannotBeLabeledAsTheAuditedUpgrade() throws Exception {
        try (var fixture = new Fixture(directory, false, "26.9.1", true)) {
            fixture.version = "1.4.0";
            fixture.command("status");
            assertEquals(1, fixture.messages.size());
            assertTrue(fixture.catalog.sources().isEmpty());
            assertThrows(IllegalStateException.class, () -> fixture.catalog.inspect(sharedKey("POT", "FLEX", "test:stew")));
            assertEquals(0, fixture.integer(fixture.registry, "snapshotReads"));
            fixture.assertReleased(0);
        }
    }

    @Test void changingBetweenSupportedVersionLabelsDuringASnapshotCannotDeliverThePriorResult() throws Exception {
        for (boolean legacy : List.of(false, true)) {
            try (var fixture = new Fixture(directory, false, "26.9.1", legacy)) {
                fixture.callback(fixture.registry, "duringSnapshot", () -> fixture.version = legacy ? "1.4.0" : "1.3.0");
                fixture.command("status");
                assertFalse(fixture.messages.stream().anyMatch(line -> line.startsWith("官方 Cookery 1.")));
                assertTrue(fixture.catalog.sources().isEmpty());
                fixture.assertReleased(1);
            }
        }
    }

    @Test void configurationLoadingAndWriterStateBlockAcquisition() throws Exception {
        for (String field : List.of("loading", "writer")) {
            try (var fixture = new Fixture(directory)) {
                fixture.field(fixture.registry, field, true); fixture.command("status");
                assertEquals(0, fixture.integer(fixture.coordinator, "acquired"));
                assertTrue(fixture.messages.getFirst().contains("暂不可用"));
            }
        }
    }

    @Test void everyCraftEngineLifecycleTransitionBlocksAcquisition() throws Exception {
        for (String field : List.of("fullyLoaded", "enabling", "reloading", "stopping", "disabled")) {
            try (var fixture = new Fixture(directory)) {
                fixture.field(fixture.root, field, !field.equals("fullyLoaded")); fixture.command("status");
                assertEquals(0, fixture.integer(fixture.coordinator, "acquired"));
            }
        }
    }

    @Test void busyResourceCoordinatorNeverReadsTheRegistry() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.field(fixture.coordinator, "busy", true); fixture.command("status");
            assertEquals(0, fixture.integer(fixture.registry, "snapshotReads"));
            assertEquals(0, fixture.integer(fixture.coordinator, "released"));
        }
    }

    @Test void identityReplacementDuringAcquisitionAlwaysReleasesCapturedLease() throws Exception {
        for (String replacement : List.of("registry", "root", "coordinator", "plugin")) {
            try (var fixture = new Fixture(directory)) {
                fixture.callback(fixture.coordinator, "duringAcquire", () -> fixture.replace(replacement));
                fixture.command("status");
                assertEquals(0, fixture.integer(fixture.registry, "snapshotReads"));
                fixture.assertReleased(1);
                assertTrue(fixture.messages.getFirst().contains("暂不可用"));
            }
        }
    }

    @Test void generationChangeRejectsThePinnedResultsAndReleasesTheLease() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.callback(fixture.registry, "duringRead", () -> fixture.increment(fixture.registry, "generation"));
            fixture.command("status");
            assertEquals(1, fixture.messages.size());
            assertTrue(fixture.messages.getFirst().contains("暂不可用"));
            fixture.assertReleased(1);
        }
    }

    @Test void generationOrProviderChangeDuringDeliveryStopsFurtherMetadata() throws Exception {
        for (String change : List.of("generation", "plugin")) {
            try (var fixture = new Fixture(directory)) {
                fixture.afterSend = () -> {
                    if (change.equals("generation")) fixture.increment(fixture.registry, "generation");
                    else fixture.installed = null;
                };
                fixture.command("status");
                assertEquals(2, fixture.messages.size());
                assertTrue(fixture.messages.getLast().contains("暂不可用"));
                assertFalse(fixture.messages.contains("POT=2"));
                fixture.assertReleased(1);
            }
        }
    }

    @Test void finalDeliveryPermissionCallbackCannotReplaceTheProviderOrGeneration() throws Exception {
        int finalPermission;
        try (var baseline = new Fixture(directory)) {
            baseline.command("allowed", "POT", "test:rice");
            assertTrue(baseline.messages.getFirst().contains("allowed=true"));
            finalPermission = baseline.permissions;
        }
        for (String change : List.of("generation", "registry", "plugin")) {
            try (var fixture = new Fixture(directory)) {
                boolean[] changed = {false};
                fixture.duringPermission = () -> {
                    if (fixture.permissions != finalPermission) return;
                    changed[0] = true;
                    if (change.equals("generation")) fixture.increment(fixture.registry, "generation");
                    else fixture.replace(change);
                };
                fixture.command("allowed", "POT", "test:rice");
                assertTrue(changed[0], change);
                assertFalse(fixture.messages.stream().anyMatch(line -> line.contains("allowed=")), change);
                fixture.assertReleased(1);
            }
        }
    }

    @Test void finalCompletionPermissionCallbackCannotPublishStaleIds() throws Exception {
        String[] args = {"inspect", "POT", "ACCURATE", "test:"};
        int finalPermission;
        try (var baseline = new Fixture(directory)) {
            assertEquals(List.of("test:rice"), baseline.controller.complete(baseline.player, args));
            finalPermission = baseline.permissions;
        }
        for (String change : List.of("generation", "registry", "plugin")) {
            try (var fixture = new Fixture(directory)) {
                boolean[] changed = {false};
                fixture.duringPermission = () -> {
                    if (fixture.permissions != finalPermission) return;
                    changed[0] = true;
                    if (change.equals("generation")) fixture.increment(fixture.registry, "generation");
                    else fixture.replace(change);
                };
                assertTrue(fixture.controller.complete(fixture.player, args).isEmpty(), change);
                assertTrue(changed[0], change);
                assertTrue(fixture.messages.isEmpty());
                fixture.assertReleased(1);
            }
        }
    }

    @Test void generationChangeWhileLeaseClosesPreventsInitialDelivery() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.callback(fixture.coordinator, "duringClose", () -> fixture.increment(fixture.registry, "generation"));
            fixture.command("status");
            assertEquals(1, fixture.messages.size());
            assertTrue(fixture.messages.getFirst().contains("暂不可用"));
            fixture.assertReleased(1);
        }
    }

    @Test void countBudgetIsCheckedBeforeProviderListAllocations() throws Exception {
        for (int count : new int[]{-1, 4097}) {
            try (var fixture = new Fixture(directory)) {
                fixture.field(fixture.registry, "total", count); fixture.command("list", "POT", "ACCURATE");
                assertEquals(0, fixture.integer(fixture.registry, "listReads"));
                fixture.assertReleased(1);
            }
        }
    }

    @Test void malformedOrDuplicateRecipeIdsFailClosed() throws Exception {
        try (var fixture = new Fixture(directory)) {
            var accurate = (List<?>) fixture.value(fixture.registry, "accurate");
            fixture.field(fixture.registry, "accurate", List.of(accurate.getFirst(), accurate.getFirst()));
            fixture.command("list", "POT", "ACCURATE");
            assertEquals(1, fixture.messages.size());
            assertTrue(fixture.messages.getFirst().contains("暂不可用"));
            fixture.assertReleased(1);
        }
    }

    @Test void nestedCommandsInvalidateTheOuterReadAcrossSenders() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.callback(fixture.registry, "duringSnapshot", () -> fixture.controller.handle(fixture.otherPlayer(), new String[]{"groups"}));
            fixture.command("status");
            assertTrue(fixture.messages.isEmpty());
            fixture.assertReleased(1);
        }
    }

    @Test void permissionConnectionRegionShutdownAndCloseRevocationSuppressEveryResult() throws Exception {
        for (String reason : List.of("permission", "disconnect", "reconnect", "region", "host", "close")) {
            try (var fixture = new Fixture(directory)) {
                fixture.callback(fixture.registry, "duringSnapshot", () -> {
                    switch (reason) {
                        case "permission" -> fixture.allowed = false;
                        case "disconnect" -> fixture.online = false;
                        case "reconnect" -> fixture.connected = fixture.otherPlayer();
                        case "region" -> fixture.owned = false;
                        case "host" -> fixture.hostEnabled = false;
                        case "close" -> fixture.controller.close();
                        default -> throw new AssertionError(reason);
                    }
                });
                fixture.command("status");
                assertTrue(fixture.messages.isEmpty(), reason);
                fixture.assertReleased(1);
            }
        }
    }

    @Test void wrongThreadPlatformVersionAndPlayerRegionNeverDiscoverTheProvider() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.primary = false; fixture.command("status"); fixture.primary = true;
            fixture.platform = "Folia"; fixture.command("status"); fixture.platform = "Paper";
            fixture.minecraft = "1.21.10"; fixture.command("status"); fixture.minecraft = "1.21.11";
            fixture.owned = false; fixture.command("status");
            assertEquals(0, fixture.lookups); assertTrue(fixture.messages.isEmpty());
        }
    }

    @Test void deniedCommandsDoNotDiscoverAProvider() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.allowed = false; fixture.command("status");
            assertEquals(0, fixture.lookups); assertTrue(fixture.messages.isEmpty());
        }
    }

    @Test void delayedSnapshotCallbacksCannotReadAfterTheLeaseHasClosed() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.command("status");
            Supplier<?> retained = (Supplier<?>) fixture.value(fixture.registry, "retained");
            assertThrows(IllegalStateException.class, retained::get);
            fixture.assertReleased(1);
        }
    }

    @Test void caughtRepeatedSnapshotCallbackCannotPublishCommandMetadata() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.field(fixture.registry, "repeatSnapshot", true);
            fixture.command("status");
            assertEquals(true, fixture.value(fixture.registry, "caughtRepeatedSnapshot"));
            assertEquals(1, fixture.messages.size());
            assertTrue(fixture.messages.getFirst().contains("目录暂不可用"));
            fixture.assertReleased(1);
        }
    }

    @Test void providerExceptionsReleaseTheLeaseWithoutPublishingPartialData() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.callback(fixture.registry, "duringRead", () -> { throw new IllegalStateException("provider failure"); });
            fixture.command("status");
            assertEquals(1, fixture.messages.size());
            fixture.assertReleased(1);
        }
    }

    @Test void changedHeatRuleIsRejectedEvenWithoutRecipeGenerationChange() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.callback(fixture.heat, "duringRead", new Runnable() {
                private int reads;
                @Override public void run() { if (++reads == 2) fixture.uncheckedField(fixture.heat, "current", null); }
            });
            fixture.command("heat", "minecraft:campfire");
            assertEquals(1, fixture.messages.size());
            assertTrue(fixture.messages.getFirst().contains("暂不可用"));
            fixture.assertReleased(1);
        }
    }

    @Test void outputStopsImmediatelyWhenDeliveryRevokesPermissionOrThrows() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.afterSend = () -> fixture.allowed = false;
            fixture.command("status"); assertEquals(1, fixture.messages.size()); fixture.assertReleased(1);
        }
        try (var fixture = new Fixture(directory)) {
            fixture.afterSend = () -> { throw new IllegalStateException("closed"); };
            fixture.command("status"); assertEquals(1, fixture.messages.size()); fixture.assertReleased(1);
        }
    }

    @Test void completionsUseOfficialFamiliesAndBoundedAuthorizedIds() throws Exception {
        try (var fixture = new Fixture(directory)) {
            assertEquals(List.of("status"), fixture.controller.complete(fixture.player, new String[]{"st"}));
            assertEquals(List.of("CHOPPING_BOARD"), fixture.controller.complete(fixture.player, new String[]{"list", "ch"}));
            assertEquals(List.of("ACCURATE", "FLEX", "CHOPPING", "TEAPOT"), fixture.controller.complete(fixture.player, new String[]{"inspect", "POT", ""}));
            assertEquals(List.of("test:rice"), fixture.controller.complete(fixture.player, new String[]{"inspect", "POT", "ACCURATE", "test:r"}));
            fixture.allowed = false;
            assertTrue(fixture.controller.complete(fixture.player, new String[]{""}).isEmpty());
            assertTrue(fixture.messages.isEmpty()); fixture.assertReleased(1);
        }
    }

    @Test void closePermanentlyRetiresCommandsAndCompletion() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.controller.close(); fixture.command("status");
            assertTrue(fixture.controller.complete(fixture.player, new String[]{""}).isEmpty());
            assertEquals(0, fixture.lookups); assertTrue(fixture.messages.isEmpty());
        }
    }

    @Test void forkFamiliesAndInvalidNamespacedKeysAreNeverAccepted() throws Exception {
        try (var fixture = new Fixture(directory)) {
            for (String[] command : List.of(new String[]{"list", "BAMBOO_TRAY", "ACCURATE"},
                    new String[]{"list", "POT", "POT"}, new String[]{"heat", "unsafe\nid"},
                    new String[]{"allowed", "POT", "bare"}, new String[]{"list", "POT", "ACCURATE", "0"})) {
                fixture.command(command);
                assertTrue(fixture.messages.getLast().contains("参数无效"));
            }
            assertEquals(0, fixture.integer(fixture.registry, "snapshotReads"));
        }
    }

    @Test void providerParentClassSubstitutionIsRejected() throws Exception {
        try (var fixture = new Fixture(directory, true)) {
            fixture.command("status");
            assertEquals(0, fixture.integer(fixture.registry, "snapshotReads"));
            assertTrue(fixture.messages.getFirst().contains("暂不可用"));
        }
    }

    @Test void pagesAreBoundedAndMissingRecipesHaveAnExplicitResult() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.command("inspect", "POT", "ACCURATE", "test:missing");
            assertEquals(1, fixture.messages.size()); assertTrue(fixture.messages.getFirst().contains("尚未加载"));
            fixture.messages.clear(); fixture.command("list", "POT", "ACCURATE", "2");
            assertTrue(fixture.messages.getFirst().contains("参数无效"));
        }
    }

    @Test void collectionBudgetRejectsOversizedGroupsWithoutEnumeratingThem() throws Exception {
        try (var fixture = new Fixture(directory)) {
            Object key = fixture.key("test:tag");
            fixture.field(fixture.groups, "equivalents", Collections.nCopies(129, key));
            fixture.command("groups");
            assertEquals(1, fixture.messages.size()); fixture.assertReleased(1);
        }
    }

    @Test void sharedSourcesValidateOneSnapshotWithoutCheckingPlayerPermissions() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.allowed = false; fixture.online = false; fixture.owned = false;
            assertEquals(List.of(CookeryCulinaryCatalog.SOURCE_140), fixture.catalog.sources());
            assertEquals("a93297f271af3a1acfb28384d2db9a27d8214c06",
                    fixture.catalog.sources().getFirst().revision());
            assertEquals(0, fixture.permissions);
            assertTrue(fixture.messages.isEmpty());
            assertEquals(2, fixture.integer(fixture.registry, "snapshotReads"));
            fixture.assertReleased(2);
        }
    }

    @Test void sharedSummaryCountsOnlyTheExplicitOfficialGroups() throws Exception {
        try (var fixture = new Fixture(directory)) {
            var summary = fixture.catalog.summary(CookeryCulinaryCatalog.SOURCE.id());
            assertEquals(CookeryCulinaryCatalog.SOURCE_140, summary.source());
            assertEquals(4, summary.total());
            assertEquals(11, summary.byGroup().size());
            assertEquals(1, summary.byGroup().get(sharedGroup("POT", "ACCURATE")));
            assertEquals(1, summary.byGroup().get(sharedGroup("POT", "FLEX")));
            assertEquals(1, summary.byGroup().get(sharedGroup("CHOPPING_BOARD", "CHOPPING")));
            assertEquals(1, summary.byGroup().get(sharedGroup("TEAPOT", "TEAPOT")));
            assertFalse(summary.byGroup().containsKey(sharedGroup("POT", "POT")));
            assertThrows(UnsupportedOperationException.class, summary.byGroup()::clear);
            fixture.assertReleased(1);
        }
    }

    @Test void sharedListsAndDefinitionsRetainNativeFamiliesAndEveryAuditedField() throws Exception {
        try (var fixture = new Fixture(directory)) {
            var accurate = sharedKey("POT", "ACCURATE", "test:rice");
            var flexible = sharedKey("POT", "FLEX", "test:stew");
            var chopping = sharedKey("CHOPPING_BOARD", "CHOPPING", "test:sliced");
            var teapot = sharedKey("TEAPOT", "TEAPOT", "test:tea");
            for (var key : List.of(accurate, flexible, chopping, teapot))
                assertEquals(List.of(key.id()), fixture.catalog.list(key.group()));
            var first = fixture.catalog.inspect(accurate).orElseThrow().fields();
            assertEquals(Map.of("id", "test:rice", "input", "test:grain", "cook", "POT",
                    "results", List.of(Map.of("key", "test:meal", "weight", 3)), "rotations", 0,
                    "resultCount", 2, "lore", List.of("lore"), "cookingTime", 80), first);
            var second = fixture.catalog.inspect(flexible).orElseThrow().fields();
            assertEquals(13, second.size());
            assertEquals("test:stew", second.get("id"));
            assertEquals("test:stew_bowl", second.get("result"));
            assertEquals("POT", second.get("cook"));
            assertEquals(Map.of("test:vegetable", 2), second.get("perfect"));
            assertEquals(List.of("minecraft:water"), second.get("liquids"));
            assertTrue(second.containsKey("carrier")); assertNull(second.get("carrier"));
            assertEquals(true, second.get("useEquivalentFoods")); assertEquals(false, second.get("useSeasonings"));
            assertEquals(true, second.get("allowExtraIngredients"));
            assertEquals(2.0, second.get("norm")); assertEquals(2, second.get("totalWeight"));
            assertEquals(60, second.get("cookingTime")); assertEquals(3, second.get("stirFryCount"));
            assertEquals(Map.of("id", "test:sliced", "input", "test:vegetable", "stage", 2,
                    "values", List.of("test:board"), "mode", "SINGLE_EXTRA", "results",
                    List.of(Map.of("key", "test:slices", "count", 3, "weight", 100)), "extras", List.of()),
                    fixture.catalog.inspect(chopping).orElseThrow().fields());
            assertEquals(Map.of("id", "test:tea", "input", "test:leaves", "fluid", "minecraft:water",
                    "ingredientCount", 2, "result", "test:tea_cup", "resultCount", 1, "time", 100),
                    fixture.catalog.inspect(teapot).orElseThrow().fields());
            fixture.assertReleased(8);
        }
    }

    @Test void flexibleExtraIngredientPolicyIsCopiedForBothValuesWithoutChangingOtherToggles() throws Exception {
        try (var fixture = new Fixture(directory)) {
            var original = ((List<?>) fixture.value(fixture.registry, "flex")).getFirst();
            assertEquals(true, original.getClass().getMethod("allowExtraIngredients").invoke(original));
            for (boolean allowExtra : List.of(true, false)) {
                fixture.field(fixture.registry, "flex", List.of(fixture.copyRecord(original,
                        Map.of("allowExtraIngredients", allowExtra))));
                fixture.messages.clear();
                fixture.command("inspect", "POT", "FLEX", "test:stew");
                assertTrue(fixture.messages.contains("useEquivalentFoods=true · useSeasonings=false · allowExtraIngredients="
                        + allowExtra));
                var definition = fixture.catalog.inspect(sharedKey("POT", "FLEX", "test:stew")).orElseThrow();
                assertEquals(allowExtra, definition.fields().get("allowExtraIngredients"));
                assertEquals(true, definition.fields().get("useEquivalentFoods"));
                assertEquals(false, definition.fields().get("useSeasonings"));
            }
            fixture.assertReleased(4);
        }
    }

    @Test void syrupRecipeRetainsItsNativeStockpotMetadataWithoutSynthesizingSkewers() throws Exception {
        try (var fixture = new Fixture(directory)) {
            var original = ((List<?>) fixture.value(fixture.registry, "flex")).getFirst();
            var cook = original.getClass().getMethod("cook").invoke(original);
            var syrup = fixture.copyRecord(original, Map.ofEntries(
                    Map.entry("id", fixture.key("kaleidoscopecookery:sugar_syrup")),
                    Map.entry("result", fixture.key("kaleidoscopecookery:sugar_syrup")),
                    Map.entry("cook", cook.getClass().getField("STOCKPOT").get(null)),
                    Map.entry("perfect", Map.of(fixture.key("minecraft:sugar"), 1)),
                    Map.entry("liquids", List.of(fixture.key("minecraft:water_bucket"))),
                    Map.entry("useEquivalentFoods", false), Map.entry("useSeasonings", false),
                    Map.entry("allowExtraIngredients", false), Map.entry("norm", 1.0),
                    Map.entry("totalWeight", 1), Map.entry("cookingTime", 300), Map.entry("stirFryCount", 0)));
            fixture.field(fixture.registry, "flex", List.of(original, syrup));
            fixture.field(fixture.registry, "total", 5);
            fixture.command("list", "STOCKPOT", "FLEX");
            assertEquals(2, fixture.messages.size());
            assertEquals("kaleidoscopecookery:sugar_syrup", fixture.messages.getLast());
            fixture.messages.clear();
            fixture.command("inspect", "STOCKPOT", "FLEX", "kaleidoscopecookery:sugar_syrup");
            assertTrue(fixture.messages.contains("result=kaleidoscopecookery:sugar_syrup"));
            assertTrue(fixture.messages.contains("perfect=[minecraft:sugar*1]"));
            assertTrue(fixture.messages.contains("liquids=[minecraft:water_bucket]"));
            assertTrue(fixture.messages.contains("carrier=null"));
            assertTrue(fixture.messages.contains("useEquivalentFoods=false · useSeasonings=false · allowExtraIngredients=false"));
            var summary = fixture.catalog.summary(CookeryCulinaryCatalog.SOURCE.id());
            assertEquals(5, summary.total());
            assertEquals(1, summary.byGroup().get(sharedGroup("STOCKPOT", "FLEX")));
            var key = sharedKey("STOCKPOT", "FLEX", "kaleidoscopecookery:sugar_syrup");
            assertEquals(List.of(key.id()), fixture.catalog.list(key.group()));
            var definition = fixture.catalog.inspect(key).orElseThrow();
            assertEquals(13, definition.fields().size());
            assertEquals("kaleidoscopecookery:sugar_syrup", definition.fields().get("id"));
            assertEquals("kaleidoscopecookery:sugar_syrup", definition.fields().get("result"));
            assertEquals("STOCKPOT", definition.fields().get("cook"));
            assertEquals(Map.of("minecraft:sugar", 1), definition.fields().get("perfect"));
            assertEquals(List.of("minecraft:water_bucket"), definition.fields().get("liquids"));
            assertTrue(definition.fields().containsKey("carrier"));
            assertNull(definition.fields().get("carrier"));
            assertEquals(false, definition.fields().get("useEquivalentFoods"));
            assertEquals(false, definition.fields().get("useSeasonings"));
            assertEquals(false, definition.fields().get("allowExtraIngredients"));
            assertEquals(1.0, definition.fields().get("norm"));
            assertEquals(1, definition.fields().get("totalWeight"));
            assertEquals(300, definition.fields().get("cookingTime"));
            assertEquals(0, definition.fields().get("stirFryCount"));
            fixture.assertReleased(5);
        }
    }

    @Test void sharedDefinitionCopiesActualLoreAndPreservesRepeatedWeightedResults() throws Exception {
        try (var fixture = new Fixture(directory)) {
            var original = ((List<?>) fixture.value(fixture.registry, "accurate")).getFirst();
            var lore = new ArrayList<>(List.of("first lore", "second lore"));
            var results = new ArrayList<Object>((List<?>) original.getClass().getMethod("results").invoke(original));
            results.add(results.getFirst());
            var replacement = fixture.copyRecord(original, Map.of("lore", lore, "results", results));
            fixture.field(fixture.registry, "accurate", List.of(replacement));
            var definition = fixture.catalog.inspect(sharedKey("POT", "ACCURATE", "test:rice")).orElseThrow();
            lore.clear(); results.clear();
            assertEquals(List.of("first lore", "second lore"), definition.fields().get("lore"));
            List<?> copiedResults = (List<?>) definition.fields().get("results");
            assertEquals(2, copiedResults.size()); assertEquals(copiedResults.getFirst(), copiedResults.getLast());
            assertThrows(UnsupportedOperationException.class, definition.fields()::clear);
            assertThrows(UnsupportedOperationException.class, copiedResults::clear);
            assertThrows(UnsupportedOperationException.class, ((Map<?, ?>) copiedResults.getFirst())::clear);
            fixture.assertReleased(1);
        }
    }

    @Test void sharedMissingDefinitionIsExplicitAndStillUsesAPinnedSnapshot() throws Exception {
        try (var fixture = new Fixture(directory)) {
            assertTrue(fixture.catalog.inspect(sharedKey("POT", "ACCURATE", "test:missing")).isEmpty());
            fixture.assertReleased(1);
        }
    }

    @Test void sharedArgumentsRejectOtherSourcesForkFamiliesAndUnsafeNativeIdsBeforeDiscovery() throws Exception {
        try (var fixture = new Fixture(directory)) {
            assertThrows(IllegalArgumentException.class, () -> fixture.catalog.summary("senluo.cookery"));
            for (var group : List.of(sharedGroup("BAMBOO_TRAY", "ACCURATE"), sharedGroup("POT", "POT"),
                    sharedGroup("POT", "TEAPOT"), sharedGroup("STEAMER", "FLEX"), sharedGroup("pot", "ACCURATE"),
                    new CulinaryCatalog.Group("farmersdelight", "POT", "ACCURATE")))
                assertThrows(IllegalArgumentException.class, () -> fixture.catalog.list(group));
            assertThrows(IllegalArgumentException.class,
                    () -> fixture.catalog.inspect(sharedKey("POT", "ACCURATE", "bare")));
            assertEquals(0, fixture.lookups);
        }
    }

    @Test void sharedSourcesRediscoverAbsentAndIncompatibleProvidersOnEveryCall() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.installed = null;
            assertTrue(fixture.catalog.sources().isEmpty());
            assertThrows(IllegalStateException.class, () -> fixture.catalog.summary(CookeryCulinaryCatalog.SOURCE.id()));
            fixture.installed = fixture.provider; fixture.version = "1.4.1";
            assertTrue(fixture.catalog.sources().isEmpty());
            fixture.version = "1.4.0";
            assertEquals(List.of(CookeryCulinaryCatalog.SOURCE_140), fixture.catalog.sources());
            fixture.assertReleased(1);
        }
    }

    @Test void sharedSourcesNeverHideAnInvalidHostThreadOrPlatformAsProviderAbsence() throws Exception {
        for (String reason : List.of("thread", "platform", "minecraft", "host")) {
            try (var fixture = new Fixture(directory)) {
                switch (reason) {
                    case "thread" -> fixture.primary = false;
                    case "platform" -> fixture.platform = "Folia";
                    case "minecraft" -> fixture.minecraft = "1.21.10";
                    case "host" -> fixture.hostEnabled = false;
                    default -> throw new AssertionError(reason);
                }
                assertThrows(IllegalStateException.class, fixture.catalog::sources, reason);
                assertEquals(0, fixture.lookups, reason);
            }
        }
    }

    @Test void sharedSourcesRejectParentApiSubstitutionAndUnauditedEngineVersions() throws Exception {
        try (var fixture = new Fixture(directory, true)) {
            assertTrue(fixture.catalog.sources().isEmpty());
            assertEquals(0, fixture.integer(fixture.registry, "snapshotReads"));
        }
        try (var fixture = new Fixture(directory, false, "26.10")) {
            assertTrue(fixture.catalog.sources().isEmpty());
            assertEquals(0, fixture.integer(fixture.coordinator, "acquired"));
        }
    }

    @Test void sharedSummaryRejectsCountBudgetsBeforeEnumeratingProviderLists() throws Exception {
        for (int count : new int[]{-1, 4097}) {
            try (var fixture = new Fixture(directory)) {
                fixture.field(fixture.registry, "total", count);
                assertThrows(IllegalStateException.class, () -> fixture.catalog.summary(CookeryCulinaryCatalog.SOURCE.id()));
                assertEquals(0, fixture.integer(fixture.registry, "listReads"));
                fixture.assertReleased(1);
            }
        }
    }

    @Test void sharedUnavailableResourcesDoNotAcquireOrPublishASource() throws Exception {
        for (String state : List.of("loading", "writer", "fullyLoaded", "enabling", "reloading", "stopping", "disabled")) {
            try (var fixture = new Fixture(directory)) {
                Object owner = List.of("loading", "writer").contains(state) ? fixture.registry : fixture.root;
                fixture.field(owner, state, !state.equals("fullyLoaded"));
                assertTrue(fixture.catalog.sources().isEmpty(), state);
                assertThrows(IllegalStateException.class,
                        () -> fixture.catalog.list(sharedGroup("POT", "ACCURATE")), state);
                assertEquals(0, fixture.integer(fixture.coordinator, "acquired"), state);
            }
        }
    }

    @Test void sharedResourceBusyRefusesToReadWithoutReleasingAnotherOwnersLease() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.field(fixture.coordinator, "busy", true);
            assertTrue(fixture.catalog.sources().isEmpty());
            assertThrows(IllegalStateException.class,
                    () -> fixture.catalog.inspect(sharedKey("POT", "ACCURATE", "test:rice")));
            assertEquals(0, fixture.integer(fixture.coordinator, "acquired"));
            assertEquals(0, fixture.integer(fixture.coordinator, "released"));
            assertEquals(0, fixture.integer(fixture.registry, "snapshotReads"));
            assertEquals(true, fixture.value(fixture.coordinator, "busy"));
        }
    }

    @Test void sharedAcquisitionRechecksEveryCapturedProviderIdentityAndReleasesTheLease() throws Exception {
        for (String replacement : List.of("registry", "root", "coordinator", "plugin")) {
            try (var fixture = new Fixture(directory)) {
                fixture.callback(fixture.coordinator, "duringAcquire", () -> fixture.replace(replacement));
                assertThrows(IllegalStateException.class,
                        () -> fixture.catalog.list(sharedGroup("POT", "ACCURATE")), replacement);
                assertEquals(0, fixture.integer(fixture.registry, "snapshotReads"), replacement);
                fixture.assertReleased(1);
            }
        }
    }

    @Test void sharedDuplicateNativeIdentitiesCannotPublishAListOrSummary() throws Exception {
        try (var fixture = new Fixture(directory)) {
            var accurate = (List<?>) fixture.value(fixture.registry, "accurate");
            fixture.field(fixture.registry, "accurate", List.of(accurate.getFirst(), accurate.getFirst()));
            assertThrows(IllegalStateException.class,
                    () -> fixture.catalog.list(sharedGroup("POT", "ACCURATE")));
            assertTrue(fixture.catalog.sources().isEmpty());
            fixture.assertReleased(2);
        }
    }

    @Test void sharedSummaryRejectsProviderCountsThatDisagreeWithNativeGroups() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.field(fixture.registry, "total", 5);
            assertThrows(IllegalStateException.class, () -> fixture.catalog.summary(CookeryCulinaryCatalog.SOURCE.id()));
            assertTrue(fixture.catalog.sources().isEmpty());
            fixture.assertReleased(2);
        }
    }

    @Test void sharedMetadataRejectsGenerationAndProviderChangesDuringSnapshotOrLeaseClose() throws Exception {
        for (String change : List.of("generation", "registry", "root", "coordinator", "plugin", "lease-close")) {
            try (var fixture = new Fixture(directory)) {
                if (change.equals("lease-close"))
                    fixture.callback(fixture.coordinator, "duringClose", () -> fixture.increment(fixture.registry, "generation"));
                else fixture.callback(fixture.registry, "duringRead", () -> {
                    if (change.equals("generation")) fixture.increment(fixture.registry, "generation");
                    else fixture.replace(change);
                });
                assertThrows(IllegalStateException.class,
                        () -> fixture.catalog.inspect(sharedKey("POT", "ACCURATE", "test:rice")), change);
                fixture.assertReleased(1);
            }
        }
    }

    @Test void sharedCloseInvalidatesBorrowedReferencesAndCancelsTheActiveRead() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.callback(fixture.registry, "duringSnapshot", fixture.catalog::close);
            assertThrows(IllegalStateException.class,
                    () -> fixture.catalog.inspect(sharedKey("POT", "ACCURATE", "test:rice")));
            CulinaryCatalog borrowed = fixture.catalog;
            int lookups = fixture.lookups;
            assertThrows(IllegalStateException.class, borrowed::sources);
            assertThrows(IllegalStateException.class, () -> borrowed.summary(CookeryCulinaryCatalog.SOURCE.id()));
            assertThrows(IllegalStateException.class, () -> borrowed.list(sharedGroup("POT", "ACCURATE")));
            assertThrows(IllegalStateException.class, () -> borrowed.inspect(sharedKey("POT", "ACCURATE", "test:rice")));
            assertEquals(lookups, fixture.lookups);
            fixture.assertReleased(1);
        }
    }

    @Test void sharedReentryPermanentlyCancelsTheOuterReadEvenIfTheProviderCatchesIt() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.callback(fixture.registry, "duringSnapshot",
                    () -> assertThrows(IllegalStateException.class, fixture.catalog::sources));
            assertThrows(IllegalStateException.class, () -> fixture.catalog.summary(CookeryCulinaryCatalog.SOURCE.id()));
            fixture.callback(fixture.registry, "duringSnapshot", () -> { });
            assertEquals(4, fixture.catalog.summary(CookeryCulinaryCatalog.SOURCE.id()).total());
            fixture.assertReleased(2);
        }
    }

    @Test void sharedProviderExceptionsAndRetainedCallbacksCannotEscapeTheLease() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.callback(fixture.registry, "duringRead", () -> { throw new IllegalStateException("provider failure"); });
            assertThrows(IllegalStateException.class, () -> fixture.catalog.summary(CookeryCulinaryCatalog.SOURCE.id()));
            fixture.callback(fixture.registry, "duringRead", () -> { });
            fixture.catalog.inspect(sharedKey("POT", "ACCURATE", "test:rice"));
            Supplier<?> retained = (Supplier<?>) fixture.value(fixture.registry, "retained");
            assertThrows(IllegalStateException.class, retained::get);
            fixture.assertReleased(2);
        }
    }

    @Test void caughtRepeatedSnapshotCallbackRejectsEverySharedReadAndAllowsLaterRecovery() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.field(fixture.registry, "repeatSnapshot", true);
            assertEquals(List.of(), fixture.catalog.sources());
            assertThrows(IllegalStateException.class,
                    () -> fixture.catalog.summary(CookeryCulinaryCatalog.SOURCE.id()));
            assertThrows(IllegalStateException.class,
                    () -> fixture.catalog.list(sharedGroup("POT", "ACCURATE")));
            assertThrows(IllegalStateException.class,
                    () -> fixture.catalog.inspect(sharedKey("POT", "ACCURATE", "test:rice")));
            assertEquals(true, fixture.value(fixture.registry, "caughtRepeatedSnapshot"));
            fixture.assertReleased(4);
            fixture.field(fixture.registry, "repeatSnapshot", false);
            assertEquals(4, fixture.catalog.summary(CookeryCulinaryCatalog.SOURCE.id()).total());
            fixture.assertReleased(5);
        }
    }

    @Test void sharedMetadataBoundsLoreAndRejectsNonfiniteFlexibleValues() throws Exception {
        try (var fixture = new Fixture(directory)) {
            var accurate = ((List<?>) fixture.value(fixture.registry, "accurate")).getFirst();
            fixture.field(fixture.registry, "accurate", List.of(fixture.copyRecord(accurate,
                    Map.of("lore", List.of("a".repeat(1025))))));
            assertThrows(IllegalStateException.class,
                    () -> fixture.catalog.inspect(sharedKey("POT", "ACCURATE", "test:rice")));
            var flexible = ((List<?>) fixture.value(fixture.registry, "flex")).getFirst();
            fixture.field(fixture.registry, "flex", List.of(fixture.copyRecord(flexible, Map.of("norm", Double.NaN))));
            assertThrows(IllegalStateException.class,
                    () -> fixture.catalog.inspect(sharedKey("POT", "FLEX", "test:stew")));
            fixture.assertReleased(2);
        }
    }

    @Test void sharedFinalHostGettersCannotReplaceTheValidatedProviderOrGeneration() throws Exception {
        for (var reader : sharedReaders()) {
            for (String getter : List.of("getServer", "isEnabled")) {
                int finalGetter;
                try (var baseline = new Fixture(directory)) {
                    assertNotNull(reader.apply(baseline.catalog));
                    finalGetter = getter.equals("getServer") ? baseline.hostServerReads : baseline.hostEnabledReads;
                }
                for (String change : List.of("generation", "registry", "root", "coordinator", "plugin")) {
                    try (var fixture = new Fixture(directory)) {
                        boolean[] changed = {false};
                        Runnable replace = () -> {
                            int calls = getter.equals("getServer") ? fixture.hostServerReads : fixture.hostEnabledReads;
                            if (calls != finalGetter) return;
                            changed[0] = true;
                            if (change.equals("generation")) fixture.increment(fixture.registry, "generation");
                            else fixture.replace(change);
                        };
                        if (getter.equals("getServer")) fixture.duringHostServer = replace;
                        else fixture.duringHostEnabled = replace;
                        assertSharedReadRejected(fixture, reader, change);
                        assertTrue(changed[0], getter + ":" + change);
                        fixture.assertReleased(1);
                    }
                }
            }
        }
    }

    @Test void sharedFinalPluginLookupCannotReplaceResourcesAfterTheirLastObservation() throws Exception {
        for (var reader : sharedReaders()) {
            int finalLookup;
            try (var baseline = new Fixture(directory)) {
                assertNotNull(reader.apply(baseline.catalog));
                finalLookup = baseline.lookups;
            }
            for (String change : List.of("generation", "registry", "root", "coordinator")) {
                try (var fixture = new Fixture(directory)) {
                    boolean[] changed = {false};
                    fixture.duringLookup = () -> {
                        if (fixture.lookups != finalLookup) return;
                        changed[0] = true;
                        if (change.equals("generation")) fixture.increment(fixture.registry, "generation");
                        else fixture.replace(change);
                    };
                    assertSharedReadRejected(fixture, reader, change);
                    assertTrue(changed[0], change);
                    fixture.assertReleased(1);
                }
            }
        }
    }

    @Test void sharedFinalProviderValidationStillRejectsClosureAndSwallowedReentry() throws Exception {
        for (var reader : sharedReaders()) {
            int finalLookup;
            try (var baseline = new Fixture(directory)) {
                assertNotNull(reader.apply(baseline.catalog));
                finalLookup = baseline.lookups;
            }
            for (String action : List.of("close", "reentry")) {
                try (var fixture = new Fixture(directory)) {
                    boolean[] changed = {false};
                    fixture.duringLookup = () -> {
                        if (fixture.lookups != finalLookup) return;
                        changed[0] = true;
                        if (action.equals("close")) fixture.catalog.close();
                        else assertThrows(IllegalStateException.class, fixture.catalog::sources);
                    };
                    assertThrows(IllegalStateException.class, () -> reader.apply(fixture.catalog), action);
                    assertTrue(changed[0], action);
                    fixture.assertReleased(1);
                }
            }
        }
    }

    @Test void finalAccessValidationReadsOnlyLocalContextAndHonorsLocalRevocation() throws Exception {
        for (String action : List.of("none", "revoke")) {
            try (var fixture = new Fixture(directory)) {
                boolean[] active = {true};
                int[] validations = {0};
                var access = CookeryCommandAccess.trusted(fixture.host, () -> active[0]);
                boolean valid = access.validate(() -> {
                    validations[0]++;
                    if (validations[0] == 2) {
                        fixture.duringHostServer = () -> { throw new AssertionError("Host callback after final validation"); };
                        fixture.duringHostEnabled = fixture.duringHostServer;
                        assertEquals("detached", access.read(() -> "detached"));
                        if (action.equals("revoke")) active[0] = false;
                    }
                });
                assertEquals(action.equals("none"), valid);
                assertEquals(2, validations[0]);
            }
        }
    }

    @Test void sharedEntryRejectsUnpublishedAtomicUpdatesEvenWhenTheWriterRollsBack() throws Exception {
        try (var fixture = new Fixture(directory)) {
            var original = ((List<?>) fixture.value(fixture.registry, "accurate")).getFirst();
            var temporary = fixture.copyRecord(original, Map.of("id", fixture.key("test:unpublished")));
            var rollback = new IllegalStateException("rollback");
            assertSame(rollback, assertThrows(IllegalStateException.class, () -> fixture.atomicUpdate(() -> {
                fixture.registerAccurate(temporary);
                assertEquals(5, fixture.registryCount());
                assertFalse(fixture.configurationWriter());
                assertSharedEntryRejected(fixture, "test:unpublished");
                throw rollback;
            })));
            assertEquals(0, fixture.integer(fixture.registry, "snapshotReads"));
            assertEquals(0, fixture.integer(fixture.registry, "listReads"));
            assertEquals(4, fixture.registryCount());
            assertEquals(0L, fixture.value(fixture.registry, "generation"));
            fixture.assertReleased(0);
            assertTrue(fixture.catalog.inspect(sharedKey("POT", "ACCURATE", "test:unpublished")).isEmpty());
            assertEquals(4, fixture.catalog.summary(CookeryCulinaryCatalog.SOURCE.id()).total());
            fixture.assertReleased(2);
        }
    }

    @Test void sharedEntryRejectsAnOuterReadSnapshotWithoutChangingThePublishedGeneration() throws Exception {
        try (var fixture = new Fixture(directory)) {
            assertEquals("outer", fixture.readSnapshot(() -> {
                assertSharedEntryRejected(fixture, "test:rice");
                return "outer";
            }));
            assertEquals(1, fixture.integer(fixture.registry, "snapshotReads"));
            assertEquals(0, fixture.integer(fixture.registry, "listReads"));
            assertEquals(0L, fixture.value(fixture.registry, "generation"));
            fixture.assertReleased(0);
            assertEquals(4, fixture.catalog.summary(CookeryCulinaryCatalog.SOURCE.id()).total());
            fixture.assertReleased(1);
        }
    }

    @Test void commandMetadataAndCompletionRejectOuterRegistryOperationsBeforeAcquisition() throws Exception {
        for (String operation : List.of("atomicUpdate", "readSnapshot")) {
            try (var fixture = new Fixture(directory)) {
                Runnable nested = () -> {
                    for (String[] arguments : List.of(new String[]{"status"}, new String[]{"list", "POT", "ACCURATE"},
                            new String[]{"inspect", "POT", "ACCURATE", "test:rice"}, new String[]{"groups"},
                            new String[]{"allowed", "POT", "test:rice"}, new String[]{"heat", "test:stove"})) {
                        fixture.messages.clear();
                        fixture.command(arguments);
                        assertEquals(1, fixture.messages.size(), operation);
                        assertTrue(fixture.messages.getFirst().contains("暂不可用"), operation);
                    }
                    assertTrue(fixture.controller.complete(fixture.player,
                            new String[]{"inspect", "POT", "ACCURATE", "test:"}).isEmpty(), operation);
                };
                if (operation.equals("atomicUpdate")) fixture.atomicUpdate(nested);
                else fixture.readSnapshot(() -> { nested.run(); return null; });
                assertEquals(operation.equals("readSnapshot") ? 1 : 0,
                        fixture.integer(fixture.registry, "snapshotReads"), operation);
                assertEquals(0, fixture.integer(fixture.registry, "listReads"), operation);
                fixture.assertReleased(0);
            }
        }
    }

    @Test void everyCapturedBridgeMetadataEntryRejectsAnOuterRegistryOperation() throws Exception {
        for (String operation : List.of("atomicUpdate", "readSnapshot")) {
            try (var fixture = new Fixture(directory)) {
                var bridge = ReflectiveCookeryUpstream.discover(CookeryCommandAccess.trusted(fixture.host, () -> true));
                assertNotNull(bridge);
                Runnable nested = () -> {
                    List<Supplier<?>> readers = List.of(bridge::status, bridge::groups,
                            () -> bridge.allowed("POT", "test:rice"), () -> bridge.heat("test:stove"),
                            () -> bridge.ids("POT", "ACCURATE"), () -> bridge.inspect("POT", "ACCURATE", "test:rice"),
                            () -> bridge.metadataSummary(CookeryCulinaryCatalog.SOURCE),
                            () -> bridge.metadataDefinition(sharedKey("POT", "ACCURATE", "test:rice")));
                    for (Supplier<?> reader : readers) assertThrows(IllegalStateException.class, reader::get, operation);
                };
                if (operation.equals("atomicUpdate")) fixture.atomicUpdate(nested);
                else fixture.readSnapshot(() -> { nested.run(); return null; });
                assertEquals(operation.equals("readSnapshot") ? 1 : 0,
                        fixture.integer(fixture.registry, "snapshotReads"), operation);
                assertEquals(0, fixture.integer(fixture.registry, "listReads"), operation);
                fixture.assertReleased(0);
            }
        }
    }

    @Test void registryEntryGuardUsesTheExactProviderClassIdentity() throws Exception {
        try (var fixture = new Fixture(directory)) {
            Class<?> otherRegistry = Class.forName("net.kaleidoscope.cookery.recipe.FoodRecipeRegistry");
            assertNotSame(otherRegistry, fixture.registry.getClass());
            Object unrelated = otherRegistry.getConstructor().newInstance();
            otherRegistry.getMethod("atomicUpdate", Runnable.class).invoke(unrelated, (Runnable) () ->
                    assertEquals(4, fixture.catalog.summary(CookeryCulinaryCatalog.SOURCE.id()).total()));
            fixture.assertReleased(1);
        }
    }

    @Test void excessiveEntryDepthFailsClosedWithoutEnumeratingRecipesOrAcquiringALease() throws Exception {
        try (var fixture = new Fixture(directory)) {
            withEntryDepth(300, () -> {
                assertTrue(fixture.catalog.sources().isEmpty());
                assertThrows(IllegalStateException.class,
                        () -> fixture.catalog.list(sharedGroup("POT", "ACCURATE")));
            });
            assertEquals(0, fixture.integer(fixture.registry, "snapshotReads"));
            assertEquals(0, fixture.integer(fixture.registry, "listReads"));
            fixture.assertReleased(0);
            assertEquals(4, fixture.catalog.summary(CookeryCulinaryCatalog.SOURCE.id()).total());
            fixture.assertReleased(1);
        }
    }

    @Test void providerAtomicUpdateReentryCancelsTheOuterSharedReadEvenWhenCaught() throws Exception {
        try (var fixture = new Fixture(directory)) {
            fixture.callback(fixture.registry, "duringSnapshot", () -> fixture.atomicUpdate(() -> {
                assertThrows(IllegalStateException.class, fixture.catalog::sources);
                fixture.command("list", "POT", "ACCURATE");
                assertEquals(1, fixture.messages.size());
                assertTrue(fixture.messages.getFirst().contains("暂不可用"));
            }));
            assertThrows(IllegalStateException.class,
                    () -> fixture.catalog.summary(CookeryCulinaryCatalog.SOURCE.id()));
            assertEquals(1, fixture.integer(fixture.registry, "snapshotReads"));
            assertEquals(0, fixture.integer(fixture.registry, "listReads"));
            fixture.assertReleased(1);
            fixture.callback(fixture.registry, "duringSnapshot", () -> { });
            assertEquals(4, fixture.catalog.summary(CookeryCulinaryCatalog.SOURCE.id()).total());
            fixture.assertReleased(2);
        }
    }

    private static void assertSharedEntryRejected(Fixture fixture, String id) {
        assertTrue(fixture.catalog.sources().isEmpty());
        assertThrows(IllegalStateException.class, () -> fixture.catalog.summary(CookeryCulinaryCatalog.SOURCE.id()));
        assertThrows(IllegalStateException.class, () -> fixture.catalog.list(sharedGroup("POT", "ACCURATE")));
        assertThrows(IllegalStateException.class, () -> fixture.catalog.inspect(sharedKey("POT", "ACCURATE", id)));
    }

    private static void withEntryDepth(int remaining, Runnable action) {
        if (remaining == 0) action.run();
        else withEntryDepth(remaining - 1, action);
    }

    private static CulinaryCatalog.Group sharedGroup(String appliance, String family) {
        return new CulinaryCatalog.Group(CookeryCulinaryCatalog.SOURCE.id(), appliance, family);
    }

    private static CulinaryCatalog.Key sharedKey(String appliance, String family, String id) {
        return new CulinaryCatalog.Key(sharedGroup(appliance, family), id);
    }

    private static List<java.util.function.Function<CookeryCulinaryCatalog, Object>> sharedReaders() {
        return List.of(CookeryCulinaryCatalog::sources,
                catalog -> catalog.summary(CookeryCulinaryCatalog.SOURCE.id()),
                catalog -> catalog.list(sharedGroup("POT", "ACCURATE")),
                catalog -> catalog.inspect(sharedKey("POT", "ACCURATE", "test:rice")));
    }

    private static void assertSharedReadRejected(Fixture fixture,
                                                java.util.function.Function<CookeryCulinaryCatalog, Object> reader,
                                                String reason) {
        Object result;
        try {
            result = reader.apply(fixture.catalog);
        } catch (IllegalStateException unavailable) {
            return;
        }
        assertEquals(List.of(), result, reason);
    }

    private static final class Fixture implements AutoCloseable {
        final Field serverField;
        final Object previousServer;
        final Server server;
        final JavaPlugin engine;
        final Class<?> api;
        final Object root, coordinator, registry, groups, heat;
        final Plugin provider, host;
        final Player player;
        final CookeryUpstreamController controller;
        final CookeryCulinaryCatalog catalog;
        final List<String> messages = new ArrayList<>();
        Plugin installed;
        Server providerServer;
        Player connected;
        String version = "1.4.0", engineVersion = "26.9.1", platform = "Paper", minecraft = "1.21.11";
        boolean allowed = true, online = true, owned = true, primary = true, hostEnabled = true, providerEnabled = true;
        int lookups, permissions, hostServerReads, hostEnabledReads;
        Runnable afterSend = () -> { }, duringPermission = () -> { };
        Runnable duringHostServer = () -> { }, duringHostEnabled = () -> { }, duringLookup = () -> { };

        Fixture(Path directory) throws Exception { this(directory, false); }

        Fixture(Path directory, boolean sharedApi) throws Exception { this(directory, sharedApi, "26.9.1"); }

        Fixture(Path directory, boolean sharedApi, String engineVersion) throws Exception {
            this(directory, sharedApi, engineVersion, false);
        }

        Fixture(Path directory, boolean sharedApi, String engineVersion, boolean legacy) throws Exception {
            this.engineVersion = engineVersion;
            version = legacy ? "1.3.0" : "1.4.0";
            var manager = proxy(PluginManager.class, (name, args) -> switch (name) {
                case "getPlugin" -> {
                    lookups++; duringLookup.run();
                    yield switch ((String) args[0]) {
                        case "KaleidoscopeCookeryPlugin" -> installed;
                        case "CraftEngine" -> enginePlugin();
                        default -> throw new AssertionError(args[0]);
                    };
                }
                case "callEvent" -> null;
                default -> throw new AssertionError(name);
            });
            var lifecycle = proxy(LifecycleEventManager.class, (name, args) -> { throw new AssertionError(name); });
            var unsafe = proxy(UnsafeValues.class, (name, args) -> {
                assertEquals("createPluginLifecycleEventManager", name); return lifecycle;
            });
            server = proxy(Server.class, (name, args) -> switch (name) {
                case "getPluginManager" -> manager;
                case "getUnsafe" -> unsafe;
                case "getLogger" -> Logger.getAnonymousLogger();
                case "getName" -> platform;
                case "getMinecraftVersion" -> minecraft;
                case "isPrimaryThread", "isGlobalTickThread" -> primary;
                case "isOwnedByCurrentRegion" -> owned;
                case "getPlayer" -> { assertEquals(PLAYER, args[0]); yield connected; }
                default -> throw new AssertionError(name);
            });
            serverField = Bukkit.class.getDeclaredField("server"); serverField.setAccessible(true);
            previousServer = serverField.get(null); serverField.set(null, server);
            try {
                var engineLoader = new EngineLoader(server, directory.resolve("engine"), this);
                engine = (JavaPlugin) Class.forName(ENGINE_PLUGIN, true, engineLoader).getConstructor().newInstance();
                engine.setEnabled(true);
                Class<?> engineType = Class.forName(ENGINE, true, engineLoader);
                root = engineType.getConstructor(JavaPlugin.class).newInstance(engine);
                engineType.getField("current").set(null, root);
                coordinator = engineType.getField("coordinator").get(root);
                var loader = new CookeryLoader(engineLoader, sharedApi, legacy);
                var meta = proxy(PluginMeta.class, (name, args) -> { assertEquals("getVersion", name); return version; });
                provider = proxy(loader, Plugin.class, (name, args) -> switch (name) {
                    case "getServer" -> providerServer;
                    case "getName" -> "KaleidoscopeCookeryPlugin";
                    case "getPluginMeta" -> meta;
                    case "isEnabled" -> providerEnabled;
                    default -> throw new AssertionError(name);
                });
                providerServer = server; installed = provider;
                api = Class.forName(API, true, loader);
                api.getField("plugin").set(null, provider);
                registry = api.getField("registry").get(null);
                groups = api.getField("groups").get(null);
                heat = api.getField("heat").get(null);
                host = proxy(Plugin.class, (name, args) -> switch (name) {
                    case "getServer" -> { hostServerReads++; duringHostServer.run(); yield server; }
                    case "isEnabled" -> { hostEnabledReads++; duringHostEnabled.run(); yield hostEnabled; }
                    default -> throw new AssertionError(name);
                });
                player = otherPlayer(); connected = player;
                controller = new CookeryUpstreamController(host);
                catalog = new CookeryCulinaryCatalog(host);
                lookups = 0;
            } catch (Throwable failure) { serverField.set(null, previousServer); throw failure; }
        }

        JavaPlugin enginePlugin() { return engine; }
        void command(String... args) { assertTrue(controller.handle(player, args)); }
        void atomicUpdate(Runnable action) {
            invokeRegistry("atomicUpdate", Runnable.class, action);
        }
        void registerAccurate(Object recipe) {
            invokeRegistry("registerAccurate", recipe.getClass(), recipe);
        }
        Object readSnapshot(Supplier<?> reader) {
            return invokeRegistry("readSnapshot", Supplier.class, reader);
        }
        int registryCount() { return (Integer) invokeRegistry("totalRecipeCount", null, null); }
        boolean configurationWriter() { return (Boolean) invokeRegistry("isConfigurationWriter", null, null); }
        Object invokeRegistry(String name, Class<?> parameter, Object argument) {
            try {
                return parameter == null ? registry.getClass().getMethod(name).invoke(registry)
                        : registry.getClass().getMethod(name, parameter).invoke(registry, argument);
            } catch (InvocationTargetException failure) {
                if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
                if (failure.getCause() instanceof Error error) throw error;
                throw new AssertionError(failure.getCause());
            } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
        }
        Player otherPlayer() {
            return proxy(Player.class, (name, args) -> switch (name) {
                case "getServer" -> server;
                case "getUniqueId" -> PLAYER;
                case "isOnline" -> online;
                case "hasPermission" -> {
                    assertEquals("stargenesis.cookery", args[0]); permissions++; duringPermission.run(); yield allowed;
                }
                case "sendMessage" -> { messages.add((String) args[0]); afterSend.run(); yield null; }
                default -> throw new AssertionError(name);
            });
        }
        Object value(Object target, String field) throws Exception { return target.getClass().getField(field).get(target); }
        int integer(Object target, String field) throws Exception { return target.getClass().getField(field).getInt(target); }
        void field(Object target, String field, Object value) throws Exception { target.getClass().getField(field).set(target, value); }
        void callback(Object target, String field, Runnable callback) throws Exception { field(target, field, callback); }
        Object copyRecord(Object source, Map<String, Object> changes) throws Exception {
            var components = source.getClass().getRecordComponents();
            var types = new Class<?>[components.length];
            var values = new Object[components.length];
            for (int index = 0; index < components.length; index++) {
                var component = components[index];
                types[index] = component.getType();
                values[index] = changes.containsKey(component.getName()) ? changes.get(component.getName())
                        : component.getAccessor().invoke(source);
            }
            return source.getClass().getConstructor(types).newInstance(values);
        }
        void uncheckedField(Object target, String field, Object value) {
            try { field(target, field, value); } catch (Exception failure) { throw new AssertionError(failure); }
        }
        void increment(Object target, String field) {
            try { Field value = target.getClass().getField(field); value.setLong(target, value.getLong(target) + 1); }
            catch (Exception failure) { throw new AssertionError(failure); }
        }
        Object key(String id) throws Exception {
            return Class.forName("net.momirealms.craftengine.core.util.Key", true, engine.getClass().getClassLoader())
                    .getMethod("of", String.class).invoke(null, id);
        }
        void assertReleased(int count) throws Exception {
            assertEquals(count, integer(coordinator, "acquired"));
            assertEquals(count, integer(coordinator, "released"));
            assertEquals(false, value(coordinator, "busy"));
        }
        void replace(String field) {
            try {
                switch (field) {
                    case "registry" -> api.getField("registry").set(null, registry.getClass().getConstructor().newInstance());
                    case "root" -> root.getClass().getField("current").set(null, root.getClass().getConstructor(JavaPlugin.class).newInstance(engine));
                    case "coordinator" -> root.getClass().getField("coordinator").set(root, coordinator.getClass().getConstructor().newInstance());
                    case "plugin" -> installed = null;
                    default -> throw new AssertionError(field);
                }
            } catch (Exception failure) { throw new AssertionError(failure); }
        }
        @Override public void close() throws Exception {
            try { catalog.close(); controller.close(); engine.setEnabled(false); }
            finally { serverField.set(null, previousServer); }
        }
    }

    private static final class CookeryLoader extends ClassLoader {
        private final ClassLoader engine;
        private final boolean sharedApi;
        private final boolean legacy;
        CookeryLoader(ClassLoader engine, boolean sharedApi, boolean legacy) {
            super(CookeryUpstreamControllerTest.class.getClassLoader()); this.engine = engine; this.sharedApi = sharedApi; this.legacy = legacy;
        }
        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("net.momirealms.craftengine.")) return engine.loadClass(name);
            if (!name.startsWith("net.kaleidoscope.cookery.") || sharedApi && name.equals(API)) return super.loadClass(name, resolve);
            synchronized (getClassLoadingLock(name)) {
                Class<?> type = findLoadedClass(name);
                if (type == null) type = fixtureClass(this, getParent(), name);
                if (resolve) resolveClass(type);
                return type;
            }
        }
        Class<?> define(String name, byte[] bytes) { return defineClass(name, bytes, 0, bytes.length); }
    }

    private static final class EngineLoader extends ClassLoader implements ConfiguredPluginClassLoader {
        private final Server server;
        private final Path directory;
        private final Fixture fixture;
        private JavaPlugin plugin;
        EngineLoader(Server server, Path directory, Fixture fixture) {
            super(CookeryUpstreamControllerTest.class.getClassLoader()); this.server = server; this.directory = directory; this.fixture = fixture;
        }
        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.startsWith("net.momirealms.craftengine.")) return super.loadClass(name, resolve);
            synchronized (getClassLoadingLock(name)) {
                Class<?> type = findLoadedClass(name);
                if (type == null) type = fixtureClass(this, getParent(), name);
                if (resolve) resolveClass(type);
                return type;
            }
        }
        Class<?> define(String name, byte[] bytes) { return defineClass(name, bytes, 0, bytes.length); }
        @Override public PluginMeta getConfiguration() { return new PluginDescriptionFile("CraftEngine", fixture.engineVersion, ENGINE_PLUGIN); }
        @Override public Class<?> loadClass(String name, boolean resolve, boolean checkGlobal, boolean checkLibraries) throws ClassNotFoundException { return loadClass(name, resolve); }
        @Override public void init(JavaPlugin plugin) {
            this.plugin = plugin;
            var description = new PluginDescriptionFile("CraftEngine", fixture.engineVersion, ENGINE_PLUGIN);
            plugin.init(server, description, directory.toFile(), directory.resolve("plugin.jar").toFile(), this, description, Logger.getAnonymousLogger());
        }
        @Override public JavaPlugin getPlugin() { return plugin; }
        @Override public PluginClassLoaderGroup getGroup() { return null; }
        @Override public void close() { }
    }

    private static Class<?> fixtureClass(ClassLoader target, ClassLoader sourceLoader, String name) throws ClassNotFoundException {
        String fixtureName = target instanceof CookeryLoader loader && loader.legacy
                && name.equals("net.kaleidoscope.cookery.recipe.FlexFoodRecipe") ? name.replace(".recipe.", ".legacy.") : name;
        try (var source = sourceLoader.getResourceAsStream(fixtureName.replace('.', '/') + ".class")) {
            if (source == null) throw new ClassNotFoundException(name);
            byte[] bytes = source.readAllBytes();
            if (!fixtureName.equals(name)) {
                byte[] original = fixtureName.replace('.', '/').getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                byte[] replacement = name.replace('.', '/').getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                assertEquals(original.length, replacement.length);
                int replacements = 0;
                for (int offset = 0; offset <= bytes.length - original.length; offset++) {
                    if (!java.util.Arrays.equals(bytes, offset, offset + original.length, original, 0, original.length)) continue;
                    System.arraycopy(replacement, 0, bytes, offset, replacement.length);
                    replacements++;
                }
                assertTrue(replacements > 0);
            }
            return target instanceof EngineLoader engine ? engine.define(name, bytes) : ((CookeryLoader) target).define(name, bytes);
        } catch (IOException failure) { throw new ClassNotFoundException(name, failure); }
    }

    private static <T> T proxy(Class<T> type, BiFunction<String, Object[], Object> call) { return proxy(type.getClassLoader(), type, call); }
    private static <T> T proxy(ClassLoader loader, Class<T> type, BiFunction<String, Object[], Object> call) {
        return type.cast(Proxy.newProxyInstance(loader, new Class<?>[]{type}, (instance, method, args) -> {
            if (method.getDeclaringClass() == Object.class) return switch (method.getName()) {
                case "equals" -> instance == args[0];
                case "hashCode" -> System.identityHashCode(instance);
                case "toString" -> type.getSimpleName();
                default -> throw new AssertionError(method.getName());
            };
            return call.apply(method.getName(), args == null ? new Object[0] : args);
        }));
    }
}
