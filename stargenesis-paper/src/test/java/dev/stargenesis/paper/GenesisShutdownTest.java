package dev.stargenesis.paper;

import dev.stargenesis.integrations.EntityProjection;
import dev.stargenesis.integrations.ItemCatalog;
import dev.stargenesis.integrations.RecipeCatalog;
import dev.stargenesis.paper.runtime.PersistentWorker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;

class GenesisShutdownTest {
    @TempDir Path directory;
    @Test void recipeLookupFailureDoesNotPreventOwnedWorkersFromReleasingTheirDirectories() throws Exception { verifyLookupFailure("recipes"); }
    @Test void itemLookupFailureDoesNotPreventLabCleanup() throws Exception { verifyLookupFailure("items"); }
    @Test void projectionLookupLinkageFailureDoesNotPreventRemainingCleanup() throws Exception { verifyLookupFailure("projection"); }
    @Test void unregisterFailureDoesNotSkipRemainingControllers() throws Exception { verifyLookupFailure("unregister"); }
    @Test void ownedCloseFailureDoesNotSkipOtherControllers() throws Exception { verifyLookupFailure("Arena"); }
    @Test void recipeCloseFailureStillReleasesOwnedWorker() throws Exception { verifyLookupFailure("recipe-close"); }
    @Test void itemCloseLinkageFailureStillReleasesOwnedWorker() throws Exception { verifyLookupFailure("item-close"); }
    @Test void projectionCloseFailureStillReleasesOwnedWorker() throws Exception { verifyLookupFailure("projection-close"); }
    @Test void projectionAccountingFailureStillReleasesOwnedWorker() throws Exception { verifyLookupFailure("projection-count"); }
    @Test void optionalUpstreamCloseFailuresStillReleaseOwnedWorkers() throws Exception {
        for (String name : List.of("Text effect commands", "Instrument commands", "FarmersDelight commands", "Official Cookery commands", "Culinary commands",
                "Culinary catalog", "FarmersDelight culinary source", "Official Cookery culinary source"))
            verifyLookupFailure(name);
    }

    @Test void successfulShutdownPreservesDependencyOrderAndCanBeRepeated() throws Exception {
        var f = new Fixture(directory);
        try {
            assertTrue(GenesisShutdown.close(f.logger, f));
            assertEquals(List.of("Root commands", "Text effect commands", "Instrument commands", "FarmersDelight commands", "Official Cookery commands", "Culinary commands",
                    "Culinary catalog", "FarmersDelight culinary source", "Official Cookery culinary source", "Player names", "Settlement commands", "recipes", "items", "projection", "unregister",
                    "Publisher commands", "Import commands", "Arena", "Factory", "Ecology", "Radio", "Program", "Blueprint", "Lab"), f.closed);
            assertTrue(GenesisShutdown.close(f.logger, f)); assertTrue(f.worker.isStopped());
        } finally { f.worker.close(); }
    }
    @Test void incompleteControllerIsNotReportedAsCleanAndCanRetry() throws Exception {
        var f = new Fixture(directory); f.incomplete = true;
        try {
            assertFalse(GenesisShutdown.close(f.logger, f)); assertTrue(f.worker.isStopped());
            f.incomplete = false; assertTrue(GenesisShutdown.close(f.logger, f));
        } finally { f.worker.close(); }
    }
    @Test void remainingProjectionEntitiesMakeShutdownIncomplete() throws Exception {
        var f = new Fixture(directory); f.reserved = 1;
        try { assertFalse(GenesisShutdown.close(f.logger, f)); assertTrue(f.worker.isStopped()); }
        finally { f.worker.close(); }
    }
    @Test void startupRollbackReleasesDirectoryBeforeFailingDisableHook() throws Exception {
        var f = new Fixture(directory);
        try {
            assertFalse(GenesisShutdown.rejectStartup(f.logger, new IllegalStateException("startup"),
                    () -> GenesisShutdown.close(f.logger, f), () -> {
                        assertTrue(f.worker.isStopped()); throw new IllegalStateException("disable");
                    }));
            try (var next = PersistentWorker.commands("after-startup-rollback", directory, 1)) { assertFalse(next.isStopped()); }
        } finally { f.worker.close(); }
    }
    @Test void rollbackFailureStillAttemptsPlatformDisable() {
        var events = new ArrayList<String>(); var logger = Logger.getAnonymousLogger(); logger.setUseParentHandlers(false);
        assertFalse(GenesisShutdown.rejectStartup(logger, new NoClassDefFoundError("provider"),
                () -> { events.add("cleanup"); throw new IllegalStateException("cleanup"); }, () -> events.add("disable")));
        assertEquals(List.of("cleanup", "disable"), events);
    }
    @Test void incompleteRollbackIsNotReportedAsClean() {
        var events = new ArrayList<String>(); var logger = Logger.getAnonymousLogger(); logger.setUseParentHandlers(false);
        assertFalse(GenesisShutdown.rejectStartup(logger, new IllegalStateException("startup"),
                () -> { events.add("cleanup"); return false; }, () -> events.add("disable")));
        assertEquals(List.of("cleanup", "disable"), events);
    }
    @Test void failingLoggerDoesNotSkipCleanupOrDisable() {
        var events = new ArrayList<String>();
        var logger = new Logger("failing", null) {
            @Override public void log(java.util.logging.Level level, String message, Throwable thrown) { throw new IllegalStateException("logger"); }
        };
        assertFalse(GenesisShutdown.rejectStartup(logger, new IllegalStateException("startup"),
                () -> { events.add("cleanup"); throw new IllegalStateException("cleanup"); }, () -> events.add("disable")));
        assertEquals(List.of("cleanup", "disable"), events);
    }
    @Test void partialStartupWithAbsentServicesCanCloseCleanly() throws Exception {
        var f = new Fixture(directory); f.absent = true;
        try { assertTrue(GenesisShutdown.close(f.logger, f)); assertTrue(f.worker.isStopped()); }
        finally { f.worker.close(); }
    }

    private void verifyLookupFailure(String fail) throws Exception {
        var f = new Fixture(directory); f.fail = fail;
        try {
            assertFalse(assertDoesNotThrow(() -> GenesisShutdown.close(f.logger, f)));
            assertTrue(f.worker.isStopped()); assertTrue(f.closed.contains("Lab"));
            try (var next = PersistentWorker.commands("shutdown-next", directory, 1)) { assertFalse(next.isStopped()); }
        } finally { f.worker.close(); }
    }
    static final class Fixture implements GenesisShutdown.Host {
        final PersistentWorker worker;
        final Logger logger = Logger.getAnonymousLogger();
        final List<String> closed = new ArrayList<>();
        String fail;
        boolean incomplete, absent;
        int reserved;
        Fixture(Path directory) throws Exception { logger.setUseParentHandlers(false); worker = PersistentWorker.commands("plugin-shutdown", directory, 1); }
        public boolean closeOwned(String name) {
            closed.add(name); if (name.equals(fail)) throw new IllegalStateException("private owned close");
            if (name.equals("Lab")) worker.close(); return !incomplete || !name.equals("Arena");
        }
        public RecipeCatalog recipes() {
            closed.add("recipes"); if ("recipes".equals(fail)) throw new IllegalStateException("private recipe lookup");
            return absent ? null : GenesisCommandsTest.proxy(RecipeCatalog.class, (m, a) -> provider("recipe", m));
        }
        public ItemCatalog items() {
            closed.add("items"); if ("items".equals(fail)) throw new IllegalStateException("private item lookup");
            return absent ? null : GenesisCommandsTest.proxy(ItemCatalog.class, (m, a) -> provider("item", m));
        }
        public EntityProjection projection() {
            closed.add("projection"); if ("projection".equals(fail)) throw new NoClassDefFoundError("private projection");
            return absent ? null : GenesisCommandsTest.proxy(EntityProjection.class, (m, a) -> provider("projection", m));
        }
        Object provider(String kind, String method) {
            if (method.equals("close")) { if ((kind + "-close").equals(fail)) throw new NoClassDefFoundError("close"); return null; }
            if (method.equals("reservedEntities")) { if ("projection-count".equals(fail)) throw new IllegalStateException("count"); return reserved; }
            throw new AssertionError(method);
        }
        public void unregister() { closed.add("unregister"); if ("unregister".equals(fail)) throw new IllegalStateException("private unregister"); }
    }
}
