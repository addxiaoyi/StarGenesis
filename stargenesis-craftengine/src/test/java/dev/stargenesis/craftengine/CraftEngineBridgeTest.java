package dev.stargenesis.craftengine;

import dev.stargenesis.integrations.InstalledPlugin;
import dev.stargenesis.integrations.ItemCatalog;
import net.momirealms.craftengine.core.plugin.ResourceOperationCoordinator;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/** Uses the actual published resource coordinator; physical stack behavior is tested on Paper. */
class CraftEngineBridgeTest {
    private boolean main = true, paper = true;
    private InstalledPlugin installed = new InstalledPlugin("CraftEngine", "26.9.1", true);
    private Access access = new Access();
    private Runnable duringAcquisition = () -> {};
    private final CraftEngineBridge bridge = new CraftEngineBridge(() -> main, () -> paper, () -> installed,
            () -> { duringAcquisition.run(); return access; }, () -> 4671);
    private static class Access implements CraftEngineAccess {
        ResourceOperationCoordinator coordinator = new ResourceOperationCoordinator();
        final Map<String, ItemCatalog.Definition> items = new HashMap<>();
        boolean ready = true;
        int reads, creates;
        Runnable duringRead = () -> {};
        Runnable duringReady = () -> {};
        Runnable duringResources = () -> {};
        public Object identity() { return this; }
        public boolean ready() { duringReady.run(); return ready; }
        public ResourceOperationCoordinator resources() { duringResources.run(); return coordinator; }
        public int count() { reads++; duringRead.run(); return items.size(); }
        public Optional<ItemCatalog.Definition> inspect(String id) { reads++; duringRead.run(); return Optional.ofNullable(items.get(id)); }
        public ItemStack create(String id) { creates++; throw new AssertionError("No physical item creation in this unit fixture"); }
        public String customId(ItemStack stack) { throw new AssertionError("No physical item inspection in this unit fixture"); }
    }

    @Test void incompleteStartupWrongPlatformThreadAndProviderFailBeforeReading() {
        access.ready = false; assertThrows(IllegalStateException.class, bridge::loadedItems); access.ready = true;
        main = false; assertThrows(IllegalStateException.class, bridge::loadedItems); main = true;
        paper = false; assertThrows(IllegalStateException.class, bridge::loadedItems); paper = true;
        for (InstalledPlugin value : new InstalledPlugin[]{null, new InstalledPlugin("Other", "26.9.1", true),
                new InstalledPlugin("CraftEngine", "next", true), new InstalledPlugin("CraftEngine", "26.9.1", false)}) {
            installed = value; assertThrows(IllegalStateException.class, bridge::loadedItems);
        }
        assertEquals(0, access.reads);
    }
    @Test void actualResourceLeaseExcludesLookupAndCreationDuringAsyncWork() throws Exception {
        var acquired = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var thread = Thread.ofPlatform().start(() -> {
            try (var lease = access.coordinator.acquire()) {
                acquired.countDown();
                try { if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("Release timeout"); }
                catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
            }
        });
        try {
            assertTrue(acquired.await(5, TimeUnit.SECONDS));
            assertThrows(ResourceOperationCoordinator.BusyException.class, () -> bridge.inspect("test:item"));
            assertThrows(ResourceOperationCoordinator.BusyException.class, () -> bridge.create("test:item", 1));
            assertEquals(0, access.reads); assertEquals(0, access.creates);
        } finally { release.countDown(); thread.join(5000); }
        assertFalse(thread.isAlive());
        assertEquals(0, bridge.loadedItems());
    }
    @Test void readFailuresReleaseTheProvidersActualLease() {
        access.duringRead = () -> { throw new NoClassDefFoundError("provider changed"); };
        assertThrows(NoClassDefFoundError.class, bridge::loadedItems);
        assertFalse(access.coordinator.isBusy());
        access.duringRead = () -> {};
        assertEquals(0, bridge.loadedItems());
    }
    @Test void providerReplacementCannotPublishTheOldResult() {
        Access old = access;
        old.duringRead = () -> access = new Access();
        assertThrows(IllegalStateException.class, bridge::loadedItems);
        assertFalse(old.coordinator.isBusy());
        assertEquals(0, bridge.loadedItems());
    }
    @Test void closeFromACallbackRefusesTheResultAndFutureAdmission() {
        access.duringRead = bridge::close;
        assertThrows(IllegalStateException.class, bridge::loadedItems);
        assertFalse(access.coordinator.isBusy());
        access.duringRead = () -> {};
        assertThrows(IllegalStateException.class, bridge::loadedItems);
        bridge.close();
    }
    @Test void reloadResultsAreReadFreshAndPreviouslyCopiedMetadataSurvives() {
        var old = new ItemCatalog.Definition("test:item", "minecraft:stone", false, List.of("test:tag"));
        access.items.put(old.id(), old);
        assertEquals(old, bridge.inspect(old.id()).orElseThrow());
        access.ready = false; assertThrows(IllegalStateException.class, () -> bridge.inspect(old.id()));
        access.items.clear(); access.ready = true;
        assertTrue(bridge.inspect(old.id()).isEmpty());
        assertEquals(List.of("test:tag"), old.tags());
    }
    @Test void identityMismatchAndInvalidCreationRequestsNeverReachTheFactory() {
        access.items.put("test:item", new ItemCatalog.Definition("test:other", "minecraft:stone", false, List.of()));
        assertThrows(IllegalStateException.class, () -> bridge.inspect("test:item"));
        assertThrows(IllegalStateException.class, () -> bridge.create("test:item", 1));
        assertThrows(IllegalArgumentException.class, () -> bridge.create("test:missing", 1));
        assertThrows(IllegalArgumentException.class, () -> bridge.create("item", 1));
        assertThrows(IllegalArgumentException.class, () -> bridge.create("test:item", 65));
        assertEquals(0, access.creates);
        assertFalse(access.coordinator.isBusy());
    }
    @Test void reentrantCallsAndLateReadinessLossReleaseTheLease() {
        access.duringRead = bridge::loadedItems;
        assertThrows(IllegalStateException.class, bridge::loadedItems);
        assertFalse(access.coordinator.isBusy());
        access.duringRead = () -> access.ready = false;
        assertThrows(IllegalStateException.class, bridge::loadedItems);
        assertFalse(access.coordinator.isBusy());
    }
    @Test void capabilityVerificationUsesCurrentLifecycleAndDeclaredCapabilities() {
        assertEquals(java.util.Set.of("items.resolve", "items.create"), bridge.verify(installed).activeCapabilities());
        installed = new InstalledPlugin("CraftEngine", "26.9.1", false);
        assertThrows(IllegalStateException.class, () -> bridge.verify(new InstalledPlugin("CraftEngine", "26.9.1", true)));
    }

    @Test void closeDuringReadinessRejectsAdmissionBeforeLookup() {
        access.duringReady = bridge::close;
        assertThrows(IllegalStateException.class, bridge::loadedItems);
        assertEquals(0, access.reads);
        assertFalse(access.coordinator.isBusy());
    }
    @Test void disableDuringReadinessRejectsAdmissionBeforeLookup() {
        access.duringReady = () -> installed = new InstalledPlugin("CraftEngine", "26.9.1", false);
        assertThrows(IllegalStateException.class, bridge::loadedItems);
        assertEquals(0, access.reads);
        assertFalse(access.coordinator.isBusy());
    }
    @Test void replacementDuringReadinessNeverReadsTheOldProvider() {
        var old = access;
        old.duringReady = () -> access = new Access();
        assertThrows(IllegalStateException.class, bridge::loadedItems);
        assertEquals(0, old.reads);
        assertFalse(old.coordinator.isBusy());
        assertEquals(0, bridge.loadedItems());
    }
    @Test void closeDuringFinalReadinessCannotReturnTheCount() {
        access.duringRead = () -> access.duringReady = bridge::close;
        assertThrows(IllegalStateException.class, bridge::loadedItems);
        assertEquals(1, access.reads);
        assertFalse(access.coordinator.isBusy());
    }
    @Test void disableDuringFinalReadinessCannotReturnTheCount() {
        access.duringRead = () -> access.duringReady =
                () -> installed = new InstalledPlugin("CraftEngine", "26.9.1", false);
        assertThrows(IllegalStateException.class, bridge::loadedItems);
        assertFalse(access.coordinator.isBusy());
    }
    @Test void replacementDuringFinalReadinessCannotReturnTheOldCount() {
        var old = access;
        old.duringRead = () -> old.duringReady = () -> access = new Access();
        assertThrows(IllegalStateException.class, bridge::loadedItems);
        assertFalse(old.coordinator.isBusy());
        assertEquals(0, bridge.loadedItems());
    }
    @Test void threadContextLostInsideLookupRejectsItsResult() {
        access.duringRead = () -> main = false;
        assertThrows(IllegalStateException.class, () -> bridge.inspect("test:missing"));
        assertFalse(access.coordinator.isBusy());
        main = true; access.duringRead = () -> {};
        assertTrue(bridge.inspect("test:missing").isEmpty());
    }
    @Test void platformLostDuringFinalReadinessRejectsItsResult() {
        access.duringRead = () -> access.duringReady = () -> paper = false;
        assertThrows(IllegalStateException.class, bridge::loadedItems);
        assertFalse(access.coordinator.isBusy());
    }
    @Test void coordinatorReplacementCannotReturnAReadProtectedByTheOldLease() {
        var original = access.coordinator;
        access.duringRead = () -> access.coordinator = new ResourceOperationCoordinator();
        assertThrows(IllegalStateException.class, bridge::loadedItems);
        assertFalse(original.isBusy());
        assertFalse(access.coordinator.isBusy());
        access.duringRead = () -> {};
        assertEquals(0, bridge.loadedItems());
    }
    @Test void closeDuringResourceAcquisitionNeverReachesTheLookup() {
        access.duringResources = bridge::close;
        assertThrows(IllegalStateException.class, bridge::loadedItems);
        assertEquals(0, access.reads);
        assertFalse(access.coordinator.isBusy());
    }
    @Test void providerAcquisitionCannotReenterAndFailureReleasesTheReadGuard() {
        duringAcquisition = bridge::loadedItems;
        assertThrows(IllegalStateException.class, bridge::loadedItems);
        assertEquals(0, access.reads);
        duringAcquisition = () -> {};
        assertEquals(0, bridge.loadedItems());
    }
    @Test void readinessLinkageFailureReleasesTheGuardAndActualLease() {
        access.duringRead = () -> access.duringReady = () -> { throw new NoClassDefFoundError("provider unloaded"); };
        assertThrows(NoClassDefFoundError.class, bridge::loadedItems);
        assertFalse(access.coordinator.isBusy());
        access.duringRead = () -> {}; access.duringReady = () -> {};
        assertEquals(0, bridge.loadedItems());
    }
    @Test void verificationCannotActivateAfterFinalReadinessClosesTheBridge() {
        access.duringRead = () -> access.duringReady = bridge::close;
        assertThrows(IllegalStateException.class, () -> bridge.verify(installed));
        assertFalse(access.coordinator.isBusy());
    }
    @Test void freshAccessWrappersForTheSameProviderAndCoordinatorRemainValid() {
        var original = access;
        var wrapped = new CraftEngineBridge(() -> main, () -> paper, () -> installed, () -> new CraftEngineAccess() {
            public Object identity() { return original; }
            public boolean ready() { return original.ready(); }
            public ResourceOperationCoordinator resources() { return original.resources(); }
            public int count() { return original.count(); }
            public Optional<ItemCatalog.Definition> inspect(String id) { return original.inspect(id); }
            public ItemStack create(String id) { return original.create(id); }
            public String customId(ItemStack stack) { return original.customId(stack); }
        }, () -> 4671);
        original.items.put("test:item", new ItemCatalog.Definition("test:item", "minecraft:stone", false, List.of()));
        assertEquals(1, wrapped.loadedItems());
        assertEquals("test:item", wrapped.inspect("test:item").orElseThrow().id());
        assertFalse(original.coordinator.isBusy());
        wrapped.close();
    }
}
