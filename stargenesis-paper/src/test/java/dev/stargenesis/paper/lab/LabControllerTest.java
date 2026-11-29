package dev.stargenesis.paper.lab;

import dev.stargenesis.api.sim.SimulationBudget;
import dev.stargenesis.paper.runtime.PersistentWorker;
import dev.stargenesis.sim.ReplayVerifier;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class LabControllerTest {
    @TempDir Path directory;

    @Test void disabledPluginCannotReserveOrPersistAnExperiment() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.enabled = false; f.command("start", "42", "1", "commands"); f.tick();
            assertTrue(f.persistence.loadEvidence(f.alice.id).isEmpty());
        }
    }

    @Test void offlinePlayerCannotStartExperiment() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.alice.online = false; f.command("start", "42", "1", "commands"); f.tick();
            assertTrue(f.persistence.loadEvidence(f.alice.id).isEmpty());
        }
    }

    @Test void replacedPlayerCannotUseOldCommandContext() throws Exception {
        try (var f = new Fixture(directory, true)) {
            Player old = f.alice.player; f.alice.player = f.alice.newPlayer();
            f.region(f.alice, () -> f.controller.handle(old, new String[]{"start", "42", "1", "commands"}));
            f.tick(); assertTrue(f.persistence.loadEvidence(f.alice.id).isEmpty());
        }
    }

    @Test void wrongRegionRejectsBeforePermissionRead() throws Exception {
        try (var f = new Fixture(directory, true)) {
            assertDoesNotThrow(() -> f.controller.handle(f.alice.player, new String[]{"start"}));
            f.tick(); assertTrue(f.persistence.loadEvidence(f.alice.id).isEmpty());
        }
    }

    @Test void permissionFailureDoesNotEscape() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.alice.failPermission = true; assertDoesNotThrow(() -> f.command("start"));
            f.tick(); assertTrue(f.persistence.loadEvidence(f.alice.id).isEmpty());
        }
    }

    @Test void revokedPendingStartCannotOverwritePreviousEvidence() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.command("start", "42", "1", "commands"); f.tick(); f.command("stop"); f.tick();
            var saved = f.persistence.loadEvidence(f.alice.id).orElseThrow();
            f.command("start", "43", "1", "commands"); f.alice.allowed = false; f.tick();
            assertEquals(saved, f.persistence.loadEvidence(f.alice.id).orElseThrow());
        }
    }

    @Test void permissionLossStopsHelpAfterOneLine() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.alice.onSend = () -> f.alice.allowed = false; f.command();
            assertEquals(1, f.alice.messages.size());
        }
    }

    @Test void initialReplyFailureCannotEscapeOrReplayStart() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.alice.failSend = true;
            assertDoesNotThrow(() -> f.command("start", "42", "1", "commands"));
        }
    }

    @Test void revokedMenuRenderRetiresProjectionAndRequestsCheckpoint() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.command("start", "42", "1", "menu"); f.tick(); LabMenu menu = f.lastMenu();
            f.alice.allowed = false; f.fire(f.periodic.getLast());
            assertTrue(menu.session.stopRequested.get()); assertTrue(f.periodic.getLast().cancelled);
            assertEquals(0, f.contents(menu).size());
        }
    }

    @Test void menuButtonCallbackCannotStartAfterMenuClosed() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.command("start", "42", "1", "menu"); f.tick(); f.command("stop"); f.tick();
            LabMenu menu = f.lastMenu(); f.click(menu, 51); Callback callback = f.oneShots.remove();
            f.closeMenu(menu); f.fire(callback);
            assertEquals(1, f.created.size()); assertEquals(LabExperiment.Phase.STOPPED, menu.session.phase);
        }
    }

    @Test void staleMenuRetirementCannotStopReplacementViewOfSameSession() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.command("start", "42", "1", "menu"); LabMenu old = f.lastMenu(); Callback callback = f.periodic.getLast();
            f.alice.current = f.empty; f.command("status"); LabMenu replacement = f.lastMenu();
            assertNotSame(old, replacement); assertSame(old.session, replacement.session);
            callback.retire.run(); assertFalse(replacement.session.stopRequested.get());
        }
    }

    @Test void menuSchedulerFailureDoesNotLeaveAnUnseenRunningExperiment() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.periodicFailure = true;
            assertDoesNotThrow(() -> f.command("start", "42", "1", "menu"));
            f.tick(); assertTrue(f.persistence.loadEvidence(f.alice.id).isEmpty());
        }
    }

    @Test void menuRenderFailureIsContainedAndStopsItsSession() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.command("start", "42", "1", "menu"); f.tick(); LabMenu menu = f.lastMenu();
            f.renderFailure = true;
            assertDoesNotThrow(() -> f.fire(f.periodic.getLast()));
            assertTrue(menu.session.stopRequested.get());
        }
    }

    @Test void taskCancellationFailureDoesNotSkipShutdownCheckpointOrLeaseRelease() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.command("start", "42", "1", "menu"); f.tick(); f.tick();
            f.cancelFailure = true;
            assertDoesNotThrow(() -> f.global(f.controller::close)); assertTrue(f.controller.isStopped());
            assertEquals(2, f.persistence.loadEvidence(f.alice.id).orElseThrow().snapshot().tick());
        }
    }

    @Test void quitStillStopsExperimentWhenTaskCancellationFails() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.command("start", "42", "1", "menu"); f.tick(); LabMenu menu = f.lastMenu(); f.cancelFailure = true;
            assertDoesNotThrow(() -> f.quit(f.alice)); assertTrue(menu.session.stopRequested.get());
        }
    }

    @Test void statusErrorsAreBoundedPlainText() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.command("start", "42", "1", "menu"); LabMenu menu = f.lastMenu();
            f.work(() -> { menu.session.message = "§\n\u202e" + "x".repeat(1000); return null; });
            f.command("status"); assertPlain(f.alice.messages);
        }
    }

    @Test void stopWithUnexpectedArgumentsDoesNotChangeRunningExperiment() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.command("start", "42", "1", "menu"); LabMenu menu = f.lastMenu();
            f.command("stop", "unexpected"); assertFalse(menu.session.stopRequested.get());
        }
    }

    @Test void commandsStartStopResumeAndReplayPreserveExactWorldAndEvidence() throws Exception {
        LabPersistence.Evidence stopped;
        try (var f = new Fixture(directory, true)) {
            f.command("start", "42", "2", "commands"); f.tick(); f.tick(); f.tick();
            var frame = f.controller.projectionSnapshot(f.alice.id).orElseThrow(); assertEquals(3, frame.tick());
            f.command("status"); assertTrue(f.alice.messages.getFirst().contains("step=3"));
            f.command("stop"); assertTrue(f.controller.projectionSnapshot(f.alice.id).isEmpty()); f.tick();
            stopped = f.persistence.loadEvidence(f.alice.id).orElseThrow(); assertEquals(3, stopped.snapshot().tick());
            assertTrue(ReplayVerifier.verify(f.persistence.loadReplay(f.alice.id).orElseThrow()).passed());
            assertTrue(f.created.isEmpty());
        }
        try (var f = new Fixture(directory, true)) {
            f.command("resume", "commands"); f.tick();
            assertEquals(4, f.controller.projectionSnapshot(f.alice.id).orElseThrow().tick());
            f.command("stop"); f.tick(); var resumed = f.persistence.loadEvidence(f.alice.id).orElseThrow();
            assertEquals(stopped.snapshot().worldId(), resumed.snapshot().worldId()); assertEquals(42, resumed.snapshot().seed());
            byte[] bytes = Files.readAllBytes(f.file()); f.command("replay", "commands");
            for (int i = 0; i < 4; i++) f.tick();
            f.command("status"); assertTrue(f.alice.messages.getFirst().contains("REPLAY_HASH_AND_EVENTS_VERIFIED"));
            assertArrayEquals(bytes, Files.readAllBytes(f.file())); assertTrue(f.created.isEmpty());
        }
    }

    @Test void paperMenuProjectsGridAndTerminalMessageOnlyOnce() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.command("start", "42", "1", "menu"); f.tick(); f.fire(f.periodic.getLast());
            LabMenu menu = f.lastMenu();
            assertTrue(f.contents(menu).containsKey(0)); assertTrue(f.contents(menu).get(47).startsWith("BARRIER:"));
            assertTrue(f.contents(menu).get(49).startsWith("RECOVERY_COMPASS:"));
            assertTrue(f.contents(menu).values().stream().anyMatch(v -> v.startsWith("CLOCK:")));
            for (int i = 1; i < 20; i++) f.tick();
            assertEquals(LabExperiment.Phase.FINISHED, menu.session.phase);
            f.alice.messages.clear(); f.fire(f.periodic.getLast()); assertEquals(2, f.alice.messages.size());
            f.fire(f.periodic.getLast()); assertEquals(2, f.alice.messages.size());
            assertEquals(20, f.persistence.loadEvidence(f.alice.id).orElseThrow().snapshot().tick());
        }
    }

    @Test void paperCommandsModeNeverOpensInventory() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.command("start", "42", "1", "commands"); f.tick(); f.command("status");
            assertTrue(f.created.isEmpty()); assertSame(f.empty, f.alice.current);
        }
    }

    @Test void newRunIsRejectedUntilCurrentExperimentStops() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.command("start", "42", "1", "commands"); f.tick(); var original = f.controller.projectionSnapshot(f.alice.id).orElseThrow();
            for (String action : List.of("start", "resume", "replay")) {
                f.command(action); assertTrue(f.alice.messages.getFirst().contains("先停止"));
                assertEquals(original, f.controller.projectionSnapshot(f.alice.id).orElseThrow());
            }
            f.command("stop"); f.tick(); f.command("start", "43", "1", "commands"); f.tick();
            assertNotEquals(original, f.controller.projectionSnapshot(f.alice.id).orElseThrow());
        }
    }

    @Test void fourExperimentBudgetRejectsFifthBeforePersistence() throws Exception {
        try (var f = new Fixture(directory, true)) {
            var third = f.addActor(3); var fourth = f.addActor(4); var fifth = f.addActor(5);
            for (var actor : List.of(f.alice, f.bob, third, fourth)) f.command(actor, "start", "42", "1", "commands");
            f.command(fifth, "start", "42", "1", "commands"); assertTrue(fifth.messages.getFirst().contains("4场"));
            f.tick(); assertTrue(f.persistence.loadEvidence(fifth.id).isEmpty());
            f.command(f.alice, "stop"); f.tick(); f.command(fifth, "start", "42", "1", "commands"); f.tick();
            assertTrue(f.persistence.loadEvidence(fifth.id).isPresent());
        }
    }

    @Test void retainedPlayerBudgetEvictsIdleViewsAndPermitsNewRequest() throws Exception {
        try (var f = new Fixture(directory, true)) {
            for (int id = 3; id <= 67; id++) {
                var actor = f.addActor(id); f.command(actor, "start", "42", "1", "commands"); f.command(actor, "stop"); f.tick();
            }
            int retained = 0;
            for (var actor : f.actors) {
                f.command(actor, "status"); if (actor.messages.getFirst().startsWith("试验箱")) retained++;
            }
            assertEquals(64, retained);
            f.command("start", "42", "1", "commands"); f.tick(); assertTrue(f.persistence.loadEvidence(f.alice.id).isPresent());
        }
    }

    @Test void stopBeforeInitializationLeavesPreviousEvidenceUntouched() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.command("start", "42", "1", "commands"); f.tick(); f.command("stop"); f.tick(); byte[] bytes = Files.readAllBytes(f.file());
            f.command("start", "43", "1", "commands"); f.command("stop"); f.tick();
            assertArrayEquals(bytes, Files.readAllBytes(f.file())); assertTrue(f.controller.projectionSnapshot(f.alice.id).isEmpty());
        }
    }

    @Test void permissionAndContextFailuresRejectAllCommandEntrypoints() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.alice.allowed = false;
            for (String action : List.of("start", "resume", "replay", "status", "stop", "help")) {
                f.command(action); assertEquals(List.of("StarGenesis: permission denied (stargenesis.lab)"), f.alice.messages);
            }
            f.alice.allowed = true; f.sameServer = false; f.command("start"); f.tick();
            assertTrue(f.persistence.loadEvidence(f.alice.id).isEmpty()); assertTrue(f.alice.messages.isEmpty());
        }
    }

    @Test void malformedCommandsAndFoliaMenusCannotReserveExperiments() throws Exception {
        try (var f = new Fixture(directory, true)) {
            for (String[] args : List.of(new String[]{"start", "bad"}, new String[]{"start", "42", "0"},
                    new String[]{"start", "42", "5"}, new String[]{"start", "42", "1", "menu"},
                    new String[]{"start", "42", "1", "commands", "extra"}, new String[]{"replay", "commands", "extra"},
                    new String[]{"resume", "menu"})) {
                f.command(args); f.tick(); assertTrue(f.persistence.loadEvidence(f.alice.id).isEmpty());
            }
            assertTrue(f.created.isEmpty());
        }
    }

    @Test void startDeadlineRejectsUninitializedRequestWithoutScheduling() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.command("start", "42", "1", "commands"); f.clock.set(TimeUnit.SECONDS.toNanos(30)); f.tick();
            assertTrue(f.oneShots.isEmpty()); assertTrue(f.persistence.loadEvidence(f.alice.id).isEmpty());
            f.command("status"); assertTrue(f.alice.messages.getFirst().contains("REQUEST_EXPIRED"));
        }
    }

    @Test void permissionTimeoutRejectsLateCallbackAndPreservesEvidence() throws Exception {
        try (var f = new Fixture(directory, true, Duration.ofMillis(40))) {
            f.command("start", "42", "1", "commands"); var result = f.beginTick(); Callback late = f.awaitCallback();
            result.get(2, TimeUnit.SECONDS); f.fire(late); f.tick();
            assertTrue(late.cancelled); assertTrue(f.persistence.loadEvidence(f.alice.id).isEmpty());
        }
    }

    @Test void shutdownCancelsAuthorizationWaitWithoutWaitingForRegionCallback() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.command("start", "42", "1", "commands"); var result = f.beginTick(); Callback late = f.awaitCallback();
            f.global(f.controller::close); result.get(1, TimeUnit.SECONDS); f.fire(late);
            assertTrue(f.controller.isStopped()); assertTrue(f.persistence.loadEvidence(f.alice.id).isEmpty());
            f.command("start"); assertTrue(f.alice.messages.isEmpty());
        }
    }

    @Test void permissionSchedulerNullRetiredWrongThreadAndExceptionsDoNotInitialize() throws Exception {
        for (String mode : List.of("null", "retired", "wrong-thread", "throw")) {
            try (var f = new Fixture(directory.resolve(mode), true)) {
                f.oneShotMode = mode; f.command("start", "42", "1", "commands"); f.tick();
                while (!f.oneShots.isEmpty()) f.fire(f.oneShots.remove());
                assertTrue(f.persistence.loadEvidence(f.alice.id).isEmpty(), mode);
            }
        }
    }

    @Test void duplicatePermissionCallbackCannotInitializeTwice() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.command("start", "42", "1", "commands"); var result = f.beginTick(); Callback callback = f.awaitCallback();
            f.fire(callback); f.fire(callback); result.get(3, TimeUnit.SECONDS);
            assertEquals(1, f.controller.projectionSnapshot(f.alice.id).orElseThrow().tick());
            assertEquals(0, f.persistence.loadEvidence(f.alice.id).orElseThrow().snapshot().tick());
        }
    }

    @Test void permissionLossAfterInitialAuthorizationDoesNotUndoStartedCommandExperiment() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.command("start", "42", "1", "commands"); f.tick(); f.alice.allowed = false; f.tick();
            assertEquals(2, f.controller.projectionSnapshot(f.alice.id).orElseThrow().tick());
            f.quit(f.alice); f.tick(); assertEquals(2, f.persistence.loadEvidence(f.alice.id).orElseThrow().snapshot().tick());
        }
    }

    @Test void initialReplyFailureStillPermitsSingleAuthorizedExecution() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.alice.failSend = true; f.command("start", "42", "1", "commands"); f.tick();
            assertEquals(1, f.controller.projectionSnapshot(f.alice.id).orElseThrow().tick());
            f.alice.failSend = false; f.command("status"); assertTrue(f.alice.messages.getFirst().contains("step=1"));
        }
    }

    @Test void failedInitialWriteCanRetryOrCancelWithoutReplacingPreviousRun() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.command("start", "42", "1", "commands"); f.tick(); f.command("stop"); f.tick(); byte[] original = Files.readAllBytes(f.file());
            Path blocker = Files.createDirectory(f.file().resolveSibling(f.file().getFileName() + ".tmp"));
            f.command("start", "43", "1", "commands"); f.tick(); f.command("status");
            assertTrue(f.alice.messages.getFirst().contains("SAVING")); assertArrayEquals(original, Files.readAllBytes(f.file()));
            f.command("stop"); f.tick(); assertArrayEquals(original, Files.readAllBytes(f.file()));
            Files.move(blocker, directory.resolve("released-blocker"));
            f.command("start", "44", "1", "commands"); f.tick(); assertEquals(44, f.persistence.loadEvidence(f.alice.id).orElseThrow().snapshot().seed());
        }
    }

    @Test void failedStopCheckpointFreezesAndRetriesWithoutAdvancing() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.command("start", "42", "1", "commands"); f.tick(); f.tick();
            Path blocker = Files.createDirectory(f.file().resolveSibling(f.file().getFileName() + ".tmp"));
            f.command("stop"); f.tick(); f.tick(); assertEquals(0, f.persistence.loadEvidence(f.alice.id).orElseThrow().snapshot().tick());
            Files.move(blocker, directory.resolve("released-blocker")); f.tick();
            assertEquals(2, f.persistence.loadEvidence(f.alice.id).orElseThrow().snapshot().tick());
            f.command("status"); assertTrue(f.alice.messages.getFirst().contains("STOPPED"));
        }
    }

    @Test void missingReplayAndResumeReportErrorsWithoutCreatingEvidence() throws Exception {
        try (var f = new Fixture(directory, true)) {
            for (String action : List.of("replay", "resume")) {
                f.command(action, "commands"); f.tick(); f.command("status"); assertTrue(f.alice.messages.getFirst().contains("ERROR"));
                assertTrue(f.persistence.loadEvidence(f.alice.id).isEmpty());
            }
        }
    }

    @Test void paperMenuCloseStopsAndClearsProjectionBeforeCheckpoint() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.command("start", "42", "1", "menu"); f.tick(); LabMenu menu = f.lastMenu();
            f.closeMenu(menu); assertTrue(f.contents(menu).isEmpty()); assertTrue(f.periodic.getLast().cancelled); f.tick();
            assertEquals(LabExperiment.Phase.STOPPED, menu.session.phase); assertEquals(1, f.persistence.loadEvidence(f.alice.id).orElseThrow().snapshot().tick());
        }
    }

    @Test void failedInventoryCleanupRemainsTrackedAndCloseRetriesAfterWorkerStops() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.command("start", "42", "1", "menu"); f.tick(); LabMenu menu = f.lastMenu(); f.clearFailure = true;
            f.global(f.controller::close); assertTrue(f.worker.isStopped()); assertFalse(f.controller.isStopped());
            assertFalse(f.contents(menu).isEmpty()); f.clearFailure = false; f.global(f.controller::close);
            assertTrue(f.controller.isStopped()); assertTrue(f.contents(menu).isEmpty());
        }
    }

    @Test void failedShutdownCheckpointPreservesLastEvidenceAndReportsIncomplete() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.command("start", "42", "1", "commands"); f.tick(); f.tick(); byte[] original = Files.readAllBytes(f.file());
            Files.createDirectory(f.file().resolveSibling(f.file().getFileName() + ".tmp")); f.global(f.controller::close);
            assertTrue(f.worker.isStopped()); assertFalse(f.controller.isStopped()); assertArrayEquals(original, Files.readAllBytes(f.file()));
        }
    }

    @Test void cancellationTriggeredRetirementDoesNotStopReplacementMenu() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.command("start", "42", "1", "menu"); LabMenu first = f.lastMenu();
            f.cancelRetires = true; f.alice.current = f.empty; f.command("status");
            assertNotSame(first, f.lastMenu()); assertFalse(f.lastMenu().session.stopRequested.get());
        }
    }

    @Test void retiredCallbackDoesNotTouchInventoryUntilSafeOwnerCleanup() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.command("start", "42", "1", "menu"); LabMenu menu = f.lastMenu();
            f.work(() -> { f.periodic.getLast().retire.run(); return null; });
            assertTrue(menu.session.stopRequested.get()); assertFalse(f.contents(menu).isEmpty());
            f.closeMenu(menu); assertTrue(f.contents(menu).isEmpty());
        }
    }

    @Test void openAndPeriodicSchedulingFailuresStopBeforeFirstEvidence() throws Exception {
        for (boolean nullTask : List.of(false, true)) {
            try (var f = new Fixture(directory.resolve(Boolean.toString(nullTask)), false)) {
                f.openFailure = !nullTask; f.periodicNull = nullTask;
                f.command("start", "42", "1", "menu"); f.tick();
                assertTrue(f.lastMenu().session.stopRequested.get()); assertTrue(f.contents(f.lastMenu()).isEmpty());
                assertTrue(f.persistence.loadEvidence(f.alice.id).isEmpty());
            }
        }
    }

    @Test void menuButtonsRequireCurrentPlayerPermissionAndExecuteOnce() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.command("start", "42", "1", "menu"); f.tick(); LabMenu menu = f.lastMenu();
            f.alice.allowed = false; f.click(menu, 47); f.click(menu, 51);
            assertFalse(menu.session.stopRequested.get()); assertTrue(f.oneShots.isEmpty());
            f.alice.allowed = true; f.click(menu, 47); f.tick(); f.click(menu, 51); Callback callback = f.oneShots.remove();
            f.fire(callback); f.fire(callback); assertEquals(2, f.created.size());
            f.tick(); assertNotEquals(menu.session.worldId, f.lastMenu().session.worldId);
        }
    }

    @Test void replacementPlayerCannotRunOldMenuCallbackOrReceiveTerminalNotice() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.command("start", "42", "1", "menu"); f.tick(); f.command("stop"); f.tick();
            LabMenu menu = f.lastMenu(); f.click(menu, 51); Callback button = f.oneShots.remove(); Callback renderer = f.periodic.getLast();
            f.alice.player = f.alice.newPlayer(); f.alice.messages.clear(); f.fire(button); f.fire(renderer);
            assertEquals(1, f.created.size()); assertTrue(f.alice.messages.isEmpty()); assertTrue(f.contents(menu).isEmpty());
        }
    }

    @Test void menuLoreUsesBoundedPlainTextEvenForMalformedStatus() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.command("start", "42", "1", "menu"); LabMenu menu = f.lastMenu();
            menu.session.message = "§\n\u202e" + "x".repeat(1000); f.fire(f.periodic.getLast());
            f.icons.values().forEach(LabControllerTest::assertPlain);
        }
    }

    @Test void closedControllerReleasesDirectoryForNextInstanceAndRejectsCommands() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.command("start", "42", "1", "commands"); f.tick(); f.global(f.controller::close);
            f.command("start"); assertTrue(f.alice.messages.isEmpty());
            try (var other = new Fixture(directory, true)) {
                other.command("resume", "commands"); other.tick();
                assertEquals(2, other.controller.projectionSnapshot(other.alice.id).orElseThrow().tick());
            }
        }
    }

    @Test void allInventoryTransferPathsRemainCancelledAfterPermissionLoss() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.command("start", "42", "1", "menu"); LabMenu menu = f.lastMenu(); f.alice.allowed = false;
            f.region(f.alice, () -> {
                var view = f.view(f.alice, menu.getInventory());
                for (ClickType type : List.of(ClickType.SHIFT_LEFT, ClickType.NUMBER_KEY, ClickType.DOUBLE_CLICK, ClickType.DROP, ClickType.WINDOW_BORDER_LEFT)) {
                    for (int slot : List.of(-999, 0, 60)) {
                        var click = new InventoryClickEvent(view, InventoryType.SlotType.CONTAINER, slot, type, InventoryAction.MOVE_TO_OTHER_INVENTORY, 1);
                        f.controller.onClick(click); assertTrue(click.isCancelled());
                    }
                }
                var items = new java.util.HashMap<Integer, org.bukkit.inventory.ItemStack>(); items.put(0, null); items.put(60, null);
                var drag = new InventoryDragEvent(view, null, null, true, items);
                f.controller.onDrag(drag); assertTrue(drag.isCancelled());
            });
            assertTrue(f.oneShots.isEmpty()); assertFalse(menu.session.stopRequested.get());
        }
    }

    @Test void nullMenuTaskRejectsLateButtonCallback() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.command("start", "42", "1", "menu"); f.command("stop"); f.tick(); LabMenu menu = f.lastMenu();
            f.oneShotMode = "null"; f.click(menu, 51); f.fire(f.oneShots.remove());
            assertEquals(1, f.created.size());
        }
    }

    @Test void failedCloseCleanupStopsExperimentAndBlocksReplacementUntilRetry() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.command("start", "42", "1", "menu"); f.tick(); LabMenu menu = f.lastMenu(); f.clearFailure = true;
            f.closeMenu(menu); f.tick(); assertEquals(LabExperiment.Phase.STOPPED, menu.session.phase);
            f.command("status"); assertEquals(1, f.created.size()); assertFalse(f.contents(menu).isEmpty());
            f.clearFailure = false; f.command("status"); assertEquals(2, f.created.size()); assertTrue(f.contents(menu).isEmpty());
        }
    }

    @Test void terminalNoticeChecksPermissionBeforeEveryLine() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.command("start", "42", "1", "menu"); f.tick(); f.command("stop"); f.tick();
            f.alice.messages.clear(); f.alice.onSend = () -> f.alice.allowed = false; f.fire(f.periodic.getLast());
            assertEquals(1, f.alice.messages.size());
            f.fire(f.periodic.getLast()); assertEquals(1, f.alice.messages.size()); assertTrue(f.contents(f.lastMenu()).isEmpty());
        }
    }

    private static void assertPlain(List<String> lines) {
        assertFalse(lines.isEmpty());
        for (String line : lines) {
            assertTrue(line.codePointCount(0, line.length()) <= 512);
            assertFalse(line.codePoints().anyMatch(c -> Character.isISOControl(c) || c == '§'
                    || Character.getType(c) == Character.FORMAT || Character.getType(c) == Character.SURROGATE));
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Thread entityThread = Thread.currentThread();
        final ThreadLocal<UUID> regionOwner = new ThreadLocal<>();
        final List<Actor> actors = new ArrayList<>();
        final Actor alice = new Actor(1), bob = new Actor(2);
        final List<LabMenu> created = new ArrayList<>();
        final Map<LabMenu, Map<Integer, String>> rendered = new LinkedHashMap<>();
        final List<Callback> periodic = new ArrayList<>();
        final Queue<Callback> oneShots = new ConcurrentLinkedQueue<>();
        final List<LogRecord> logs = new ArrayList<>();
        final Inventory empty = proxy(Inventory.class, (m, a) -> switch (m) {
            case "getHolder" -> null; case "getSize" -> 36; default -> throw new AssertionError(m);
        });
        final Server server;
        final Plugin plugin;
        final PersistentWorker worker;
        final LabPersistence persistence;
        final LabController controller;
        final Path directoryOfEvidence;
        boolean enabled = true, sameServer = true, primary = true, global;
        boolean periodicFailure, renderFailure, cancelFailure, clearFailure;
        boolean periodicNull, cancelRetires, openFailure;
        String oneShotMode = "normal";
        final AtomicLong clock = new AtomicLong();
        final Map<String, List<String>> icons = new LinkedHashMap<>();
        String lastIcon;

        Fixture(Path root, boolean folia) throws Exception { this(root, folia, Duration.ofSeconds(2)); }
        Fixture(Path root, boolean folia, Duration wait) throws Exception {
            Logger logger = Logger.getAnonymousLogger(); logger.setUseParentHandlers(false);
            logger.addHandler(new Handler() {
                public void publish(LogRecord r) { synchronized (logs) { logs.add(r); } }
                public void flush() { }
                public void close() { }
            });
            server = proxy(Server.class, (m, a) -> switch (m) {
                case "isPrimaryThread" -> primary && Thread.currentThread() == entityThread;
                case "isOwnedByCurrentRegion" -> Thread.currentThread() == entityThread && actors.stream().anyMatch(p -> p.id.equals(regionOwner.get()) && p.player == a[0]);
                case "getPlayer" -> actors.stream().filter(p -> p.online && p.id.equals(a[0])).map(p -> p.player).findFirst().orElse(null);
                case "getOnlinePlayers" -> actors.stream().filter(p -> p.online).map(p -> p.player).toList();
                default -> throw new AssertionError(m);
            });
            plugin = proxy(Plugin.class, (m, a) -> switch (m) {
                case "getServer" -> sameServer ? server : null; case "isEnabled" -> enabled; case "getLogger" -> logger;
                default -> throw new AssertionError(m);
            });
            Path lab = root.resolve("lab"); directoryOfEvidence = lab;
            worker = PersistentWorker.scheduled("lab-controller-test-worker", lab);
            persistence = new LabPersistence(lab);
            var budget = new SimulationBudget(64, 4, 8, 20, 9, 16);
            controller = new LabController(plugin, budget, worker, persistence, folia, (session, ignored) -> {
                LabMenu menu = new LabMenu(session, holder -> {
                    var slots = new LinkedHashMap<Integer, String>(); rendered.put((LabMenu) holder, slots);
                    return proxy(Inventory.class, (m, a) -> {
                        assertSame(entityThread, Thread.currentThread());
                        assertTrue(global || session.owner.equals(regionOwner.get()), "Inventory must use owner region or Paper cleanup thread");
                        return switch (m) {
                            case "getHolder" -> holder;
                            case "getSize" -> 54;
                            case "clear" -> { if (clearFailure) throw new IllegalStateException("private clear failure"); slots.clear(); yield null; }
                            case "setItem" -> { if (renderFailure) throw new IllegalStateException("private render failure"); slots.put((Integer) a[0], lastIcon); yield null; }
                            default -> throw new AssertionError(m);
                        };
                    });
                }, (material, name, lore) -> {
                    lastIcon = material.name() + ":" + name; icons.put(lastIcon, List.of(lore)); return null;
                });
                created.add(menu); return menu;
            }, wait, Duration.ofSeconds(30), clock::get);
            actors.forEach(p -> p.current = empty);
        }

        final class Actor {
            final UUID id;
            Player player;
            Inventory current;
            final List<String> messages = new ArrayList<>();
            boolean online = true, allowed = true, failPermission, failSend;
            Runnable onSend = () -> { };
            final EntityScheduler scheduler;
            @SuppressWarnings("unchecked") Actor(long id) {
                this.id = new UUID(0, id); actors.add(this);
                scheduler = proxy(EntityScheduler.class, (m, a) -> {
                    assertTrue(m.equals("run") || m.equals("runAtFixedRate"), m);
                    if (m.equals("runAtFixedRate") && periodicFailure) throw new IllegalStateException("private scheduler failure");
                    Callback callback = new Callback(this, (Consumer<ScheduledTask>) a[1], (Runnable) a[2], Fixture.this);
                    if (m.equals("runAtFixedRate")) { periodic.add(callback); if (periodicNull) return null; }
                    else {
                        if (oneShotMode.equals("throw")) throw new IllegalStateException("private scheduler failure");
                        if (oneShotMode.equals("retired")) callback.retire.run();
                        else if (oneShotMode.equals("wrong-thread")) callback.action.accept(callback.task);
                        else oneShots.add(callback);
                        if (oneShotMode.equals("null")) return null;
                    }
                    return callback.task;
                });
                player = newPlayer();
            }
            Player newPlayer() {
                return proxy(Player.class, (m, a) -> {
                    if (m.equals("getUniqueId")) return id;
                    if (m.equals("getScheduler")) return scheduler;
                    assertSame(entityThread, Thread.currentThread()); assertEquals(id, regionOwner.get(), m);
                    return switch (m) {
                        case "isOnline" -> online;
                        case "getServer" -> server;
                        case "hasPermission" -> {
                            assertEquals("stargenesis.lab", a[0]); if (failPermission) throw new IllegalStateException("private permission failure"); yield allowed;
                        }
                        case "sendMessage" -> { if (failSend) throw new IllegalStateException("private send failure"); messages.add((String) a[0]); onSend.run(); yield null; }
                        case "getOpenInventory" -> view(this, current);
                        case "openInventory" -> { if (openFailure) throw new IllegalStateException("private open failure"); current = (Inventory) a[0]; yield view(this, current); }
                        default -> throw new AssertionError(m);
                    };
                });
            }
        }

        InventoryView view(Actor actor, Inventory top) {
            return proxy(InventoryView.class, (m, a) -> switch (m) {
                case "getTopInventory" -> top; case "getBottomInventory" -> empty; case "getPlayer" -> actor.player;
                case "getType" -> InventoryType.CHEST; case "convertSlot" -> a[0]; case "countSlots" -> 90;
                default -> throw new AssertionError(m);
            });
        }
        void command(String... args) { command(alice, args); }
        void command(Actor actor, String... args) { actor.messages.clear(); region(actor, () -> assertTrue(controller.handle(actor.player, args))); }
        void region(Actor actor, Runnable action) {
            assertSame(entityThread, Thread.currentThread()); UUID previous = regionOwner.get(); regionOwner.set(actor.id);
            try { action.run(); } finally { if (previous == null) regionOwner.remove(); else regionOwner.set(previous); }
        }
        void global(Runnable action) { boolean previous = global; global = true; try { action.run(); } finally { global = previous; } }
        void fire(Callback callback) { region(callback.actor, () -> callback.action.accept(callback.task)); }
        <T> T work(Callable<T> action) throws Exception {
            var result = new CompletableFuture<T>(); worker.execute(() -> { try { result.complete(action.call()); } catch (Throwable e) { result.completeExceptionally(e); } });
            return result.get(8, TimeUnit.SECONDS);
        }
        void tick() throws Exception {
            var result = beginTick();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (!result.isDone() && System.nanoTime() < deadline) {
                Callback callback = oneShots.poll(); if (callback != null) fire(callback); else Thread.sleep(1);
            }
            result.get(1, TimeUnit.SECONDS);
        }
        CompletableFuture<Void> beginTick() {
            var result = new CompletableFuture<Void>(); worker.execute(() -> {
                try { controller.tick(); result.complete(null); } catch (Throwable e) { result.completeExceptionally(e); }
            }); return result;
        }
        Callback awaitCallback() throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (oneShots.isEmpty() && System.nanoTime() < deadline) Thread.sleep(1);
            assertFalse(oneShots.isEmpty()); return oneShots.remove();
        }
        LabMenu lastMenu() { return created.getLast(); }
        Actor addActor(long id) { Actor actor = new Actor(id); actor.current = empty; return actor; }
        Path file() { return directoryOfEvidence.resolve(alice.id + ".lab.json"); }
        Map<Integer, String> contents(LabMenu menu) { return rendered.get(menu); }
        void click(LabMenu menu, int slot) {
            region(alice, () -> {
                var event = new InventoryClickEvent(view(alice, menu.getInventory()), InventoryType.SlotType.CONTAINER, slot,
                        ClickType.LEFT, InventoryAction.PICKUP_ALL); controller.onClick(event); assertTrue(event.isCancelled());
            });
        }
        void closeMenu(LabMenu menu) {
            region(alice, () -> { controller.onClose(new InventoryCloseEvent(view(alice, menu.getInventory()), InventoryCloseEvent.Reason.PLAYER)); alice.current = empty; });
        }
        void quit(Actor actor) {
            region(actor, () -> controller.onQuit(new PlayerQuitEvent(actor.player, Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED)));
        }
        @Override public void close() throws Exception {
            cancelFailure = false; clearFailure = false; renderFailure = false; primary = true;
            try { global(controller::close); } finally { worker.close(); }
            assertTrue(worker.isStopped());
        }
    }

    private static final class Callback {
        final Fixture.Actor actor;
        final Consumer<ScheduledTask> action;
        final Runnable retire;
        final ScheduledTask task;
        boolean cancelled;
        Callback(Fixture.Actor actor, Consumer<ScheduledTask> action, Runnable retire, Fixture fixture) {
            this.actor = actor; this.action = action; this.retire = retire;
            task = proxy(ScheduledTask.class, (m, a) -> {
                assertEquals("cancel", m); if (fixture.cancelFailure) throw new IllegalStateException("private cancel failure");
                boolean first = !cancelled; cancelled = true;
                if (first && fixture.cancelRetires && retire != null) retire.run();
                return null;
            });
        }
    }

    private interface Call { Object invoke(String method, Object[] args) throws Throwable; }
    @SuppressWarnings("unchecked") private static <T> T proxy(Class<T> type, Call call) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) return switch (method.getName()) {
                case "toString" -> type.getSimpleName() + " proxy"; case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0]; default -> throw new AssertionError(method);
            };
            return call.invoke(method.getName(), args == null ? new Object[0] : args);
        });
    }
}
