package dev.stargenesis.paper.design;

import dev.stargenesis.api.design.DesignDocument;
import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.paper.runtime.PersistentWorker;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static dev.stargenesis.paper.design.DesignCommandFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class DesignCommandRuntimeTest {
    @TempDir Path directory;

    @Test void signedProgramCloneUsesWorkerCapturedArgumentsAndRepeatableReceiptWithoutExecution() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.importStore.install(OWNER, "program-a"); f.manual = true;
            String[] args = {"clone-program", "player:program-a", "player:copy"};
            String token = f.playerCommand(args); args[1] = "player:missing"; args[2] = "player:wrong";
            assertEquals(0, f.operations.get()); f.fire(f.next()); f.idle(); f.fire(f.next());
            var saved = f.programs.list(OWNER).getFirst();
            assertEquals("player:copy", saved.id().value()); assertEquals(OWNER, saved.author());
            assertNotNull(saved.origin()); assertTrue(f.programs.list(OTHER).isEmpty());
            var before = savedData(directory);
            assertTrue(f.pollPlayer(token).getFirst().contains("已保存私有程序")); f.pollPlayer(token);
            assertEquals(1, f.operations.get()); assertEquals(before, savedData(directory));
        }
    }

    @Test void queuedProgramCloneRechecksBothPermissionsAndIgnoresBlueprintPermission() throws Exception {
        for (boolean withdrawProgram : List.of(false, true)) {
            try (var f = new Fixture(directory.resolve(Boolean.toString(withdrawProgram)), true)) {
                f.importStore.install(OWNER, "program-a"); f.manual = true;
                String token = f.playerCommand("clone-program", "player:program-a", "player:copy");
                var check = f.next(); f.onRegion(() -> { if (withdrawProgram) f.programAllowed = false; else f.allowed = false; });
                f.fire(check); f.idle(); assertEquals(0, f.operations.get()); assertTrue(f.programs.list(OWNER).isEmpty());
                f.onRegion(() -> f.allowed = true); assertTrue(f.pollPlayer(token).getFirst().contains("尚未开始"));
            }
        }
    }

    @Test void programClonePermissionDeniedAtAdmissionDoesNotConsumeARequestSlot() throws Exception {
        try (var f = new Fixture(directory, true, 1, Duration.ofSeconds(5), System::nanoTime)) {
            f.importStore.install(OWNER, "program-a");
            f.onRegion(() -> f.programAllowed = false);
            assertEquals("", f.playerCommand("clone-program", "player:program-a", "player:copy"));
            assertEquals(0, f.operations.get());
            f.onRegion(() -> { f.programAllowed = true; f.blueprintAllowed = false; });
            assertFalse(f.playerCommand("clone-program", "player:program-a", "player:copy").isEmpty());
            f.idle(); assertEquals(1, f.programs.list(OWNER).size());
        }
    }

    @Test void queuedProgramCloneRevalidatesCurrentPublisherTrust() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.importStore.install(OWNER, "program-a"); f.manual = true;
            String token = f.playerCommand("clone-program", "player:program-a", "player:copy");
            var check = f.next(); f.trustStore.revoke(KEY, "queued withdrawal");
            f.fire(check); f.idle(); assertEquals(1, f.operations.get()); assertTrue(f.programs.list(OWNER).isEmpty());
            assertTrue(f.pollPlayer(token).getFirst().contains("未确认完成"));
        }
    }

    @Test void programCloneRejectsPlayerReplacementAndKeepsReceiptPrivate() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.importStore.install(OWNER, "program-a"); f.manual = true;
            String token = f.playerCommand("clone-program", "player:program-a", "player:copy");
            var check = f.next(); f.onRegion(() -> f.player = f.newPlayer());
            f.fire(check); f.idle(); assertEquals(0, f.operations.get()); assertTrue(f.programs.list(OWNER).isEmpty());
            assertTrue(f.pollPlayer(token).getFirst().contains("不属于"));
        }
    }

    @Test void programPermissionWithdrawalInsideStorageKeepsCommittedReceiptUnderImportPermission() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.importStore.install(OWNER, "program-a"); f.manual = true;
            String token = f.playerCommand("clone-program", "player:program-a", "player:copy");
            f.beforeStorage = () -> f.onRegion(() -> f.programAllowed = false);
            f.fire(f.next()); f.idle();
            assertEquals(1, f.programs.list(OWNER).size());
            assertTrue(f.pollPlayer(token).getFirst().contains("已保存私有程序"));
            f.onRegion(() -> f.allowed = false); assertTrue(f.pollPlayer(token).isEmpty());
            assertEquals(1, f.operations.get());
        }
    }

    @Test void signedArenaCloneUsesWorkerCapturedArgumentsAndRepeatableReceiptWithoutPublication() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.importStore.install(OWNER, "arena-a"); f.manual = true;
            String[] args = {"clone-arena", "player:arena-a", "player:copy"};
            String token = f.playerCommand(args); args[1] = "player:missing"; args[2] = "player:wrong";
            assertEquals(0, f.operations.get()); f.fire(f.next()); f.idle(); f.fire(f.next());
            var saved = f.arenas.listDrafts(OWNER).getFirst();
            assertEquals("player:copy", saved.metadata().id().value()); assertEquals(OWNER, saved.metadata().author());
            assertTrue(f.arenas.latestPublished(saved.metadata().id()).isEmpty()); assertTrue(f.arenas.pendingReviews().isEmpty());
            var before = savedData(directory);
            assertTrue(f.pollPlayer(token).getFirst().contains("已保存私有竞技规则草稿")); f.pollPlayer(token);
            assertEquals(1, f.operations.get()); assertEquals(before, savedData(directory));
        }
    }

    @Test void queuedArenaCloneRechecksBothPermissionsAndIgnoresBlueprintPermission() throws Exception {
        for (boolean withdrawArena : List.of(false, true)) {
            try (var f = new Fixture(directory.resolve(Boolean.toString(withdrawArena)), true)) {
                f.importStore.install(OWNER, "arena-a"); f.manual = true;
                String token = f.playerCommand("clone-arena", "player:arena-a", "player:copy");
                var check = f.next(); f.onRegion(() -> { if (withdrawArena) f.arenaAllowed = false; else f.allowed = false; });
                f.fire(check); f.idle(); assertEquals(0, f.operations.get()); assertTrue(f.arenas.listDrafts(OWNER).isEmpty());
                f.onRegion(() -> f.allowed = true); assertTrue(f.pollPlayer(token).getFirst().contains("尚未开始"));
            }
        }
    }

    @Test void arenaClonePermissionDeniedAtAdmissionDoesNotConsumeARequestSlot() throws Exception {
        try (var f = new Fixture(directory, true, 1, Duration.ofSeconds(5), System::nanoTime)) {
            f.importStore.install(OWNER, "arena-a");
            f.onRegion(() -> f.arenaAllowed = false);
            assertEquals("", f.playerCommand("clone-arena", "player:arena-a", "player:copy"));
            assertEquals(0, f.operations.get());
            f.onRegion(() -> { f.arenaAllowed = true; f.blueprintAllowed = false; });
            assertFalse(f.playerCommand("clone-arena", "player:arena-a", "player:copy").isEmpty());
            f.idle(); assertEquals(1, f.arenas.listDrafts(OWNER).size());
        }
    }

    @Test void queuedArenaCloneRevalidatesCurrentPublisherTrust() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.importStore.install(OWNER, "arena-a"); f.manual = true;
            String token = f.playerCommand("clone-arena", "player:arena-a", "player:copy");
            var check = f.next(); f.trustStore.revoke(KEY, "queued withdrawal");
            f.fire(check); f.idle(); assertEquals(1, f.operations.get()); assertTrue(f.arenas.listDrafts(OWNER).isEmpty());
            assertTrue(f.pollPlayer(token).getFirst().contains("未确认完成"));
        }
    }

    @Test void arenaCloneRejectsPlayerReplacementAndKeepsReceiptPrivate() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.importStore.install(OWNER, "arena-a"); f.manual = true;
            String token = f.playerCommand("clone-arena", "player:arena-a", "player:copy");
            var check = f.next(); f.onRegion(() -> f.player = f.newPlayer());
            f.fire(check); f.idle(); assertEquals(0, f.operations.get()); assertTrue(f.arenas.listDrafts(OWNER).isEmpty());
            assertTrue(f.pollPlayer(token).getFirst().contains("不属于"));
        }
    }

    @Test void signedCloneRunsOnWorkerAndPollingReturnsTheSavedOutcomeWithoutAnotherCopy() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.importStore.install(OWNER, "design-a");
            f.manual = true;
            String[] args = {"clone-blueprint", "player:design-a", "player:copy"};
            String token = f.playerCommand(args);
            args[1] = "player:missing"; args[2] = "player:changed";
            assertEquals(0, f.operations.get());
            f.fire(f.next()); f.idle(); f.fire(f.next());
            assertEquals(1, f.operations.get());
            assertEquals("player:copy", f.blueprints.list(OWNER).getFirst().metadata().id().value());
            assertTrue(f.blueprints.list(OTHER).isEmpty());
            var before = savedData(directory);
            assertTrue(f.pollPlayer(token).getFirst().contains("已保存私有蓝图"));
            f.pollPlayer(token);
            assertEquals(before, savedData(directory));
            assertEquals(1, f.operations.get());
        }
    }

    @Test void cloneAdmissionChecksBlueprintPermissionAndConsumesNoReceiptWhenDenied() throws Exception {
        try (var f = new Fixture(directory, true, 1, Duration.ofSeconds(5), System::nanoTime)) {
            f.importStore.install(OWNER, "design-a");
            f.onRegion(() -> f.blueprintAllowed = false);
            assertEquals("", f.playerCommand("clone-blueprint", "player:design-a", "player:copy"));
            assertEquals(0, f.operations.get());
            assertTrue(f.onRegion(() -> f.runtime.submit(f.player, DesignImportController.BLUEPRINT_PERMISSION, () -> List.of("unused"))).isEmpty());
            f.onRegion(() -> f.blueprintAllowed = true);
            assertFalse(f.playerCommand("clone-blueprint", "player:design-a", "player:copy").isEmpty());
            f.idle();
            assertEquals(1, f.blueprints.list(OWNER).size());
        }
    }

    @Test void queuedCloneCannotEnterStorageAfterEitherPermissionIsWithdrawn() throws Exception {
        for (boolean withdrawBlueprint : List.of(false, true)) {
            try (var f = new Fixture(directory.resolve(Boolean.toString(withdrawBlueprint)), true)) {
                f.importStore.install(OWNER, "design-a");
                f.manual = true;
                String token = f.playerCommand("clone-blueprint", "player:design-a", "player:copy");
                var check = f.next();
                f.onRegion(() -> { if (withdrawBlueprint) f.blueprintAllowed = false; else f.allowed = false; });
                f.fire(check); f.idle();
                assertEquals(0, f.operations.get());
                assertTrue(f.blueprints.list(OWNER).isEmpty());
                f.onRegion(() -> f.allowed = true);
                assertTrue(f.pollPlayer(token).getFirst().contains("尚未开始"));
            }
        }
    }

    @Test void publisherRevokedWhileCloneIsQueuedIsRejectedByTheActualStore() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.importStore.install(OWNER, "design-a"); f.manual = true;
            String token = f.playerCommand("clone-blueprint", "player:design-a", "player:copy");
            var check = f.next(); f.trustStore.revoke(KEY, "revoked while queued");
            f.fire(check); f.idle();
            assertEquals(1, f.operations.get());
            assertTrue(f.blueprints.list(OWNER).isEmpty());
            assertTrue(f.pollPlayer(token).getFirst().contains("未确认完成"));
        }
    }

    @Test void blueprintPermissionWithdrawalInsideStorageKeepsCommittedResultUnderImportPermission() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.importStore.install(OWNER, "design-a"); f.manual = true;
            String token = f.playerCommand("clone-blueprint", "player:design-a", "player:copy");
            f.beforeStorage = () -> f.onRegion(() -> f.blueprintAllowed = false);
            f.fire(f.next()); f.idle();
            assertEquals(1, f.blueprints.list(OWNER).size());
            // Editor permission gates the operation; the existing import permission owns its receipt.
            assertTrue(f.pollPlayer(token).getFirst().contains("已保存私有蓝图"));
            f.onRegion(() -> f.allowed = false);
            assertTrue(f.pollPlayer(token).isEmpty());
            assertEquals(1, f.operations.get());
        }
    }

    @Test void cloneSourceAndReceiptStayBoundToTheOriginalPlayerConnection() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.importStore.install(OWNER, "design-a"); f.manual = true;
            String token = f.playerCommand("clone-blueprint", "player:design-a", "player:copy");
            var check = f.next(); f.onRegion(() -> f.player = f.newPlayer());
            f.fire(check); f.idle();
            assertEquals(0, f.operations.get());
            assertTrue(f.blueprints.list(OWNER).isEmpty());
            assertTrue(f.pollPlayer(token).getFirst().contains("不属于"));
        }
    }

    @Test void additionalOperationPermissionAlsoAppliesToExplicitRconConfirmation() throws Exception {
        try (var f = new Fixture(directory, false)) {
            String queued = f.onGlobal(() -> f.runtime.submit(f.remote, DesignImportController.BLUEPRINT_PERMISSION,
                    () -> { f.operations.incrementAndGet(); return List.of("unexpected"); })).getFirst();
            String token = queued.substring(queued.lastIndexOf(' ') + 1);
            f.onGlobal(() -> f.blueprintAllowed = false);
            until(() -> f.pollRemote(f.remote, token).getFirst().contains("尚未开始"));
            assertEquals(0, f.operations.get());
        }
    }

    @Test void actualInstallRunsOffRegionAndCapturedArgumentsAndOwnerRemainStable() throws Exception {
        try (var f = new Fixture(directory, true)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            f.beforeStorage = () -> { entered.countDown(); awaitUninterruptibly(release); };
            String token;
            try {
                String[] args = {"install", "design-a"};
                token = f.playerCommand(args);
                args[1] = "missing";
                await(entered);
                f.onRegion(() -> assertEquals(1, f.messages.size()));
                assertEquals(1, f.operations.get());
            } finally { release.countDown(); }
            until(() -> f.messages.stream().anyMatch(line -> line.contains("已导入到个人库")));
            assertEquals("player:design-a", f.importStore.list(OWNER).getFirst().id().value());
            assertTrue(f.importStore.list(OTHER).isEmpty());
            var saved = savedData(directory);
            f.pollPlayer(token);
            f.pollPlayer(token);
            assertEquals(saved, savedData(directory));
            assertEquals(1, f.operations.get());
        }
    }

    @Test void localConsoleAddRevokeAndListUseGlobalCallbacksAndRealStore() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.consoleCommand("add", "added-key", "incoming");
            until(() -> f.messages.stream().anyMatch(line -> line.contains("active added-key")));
            f.consoleCommand("revoke", "added-key", "retired", "key");
            until(() -> f.messages.stream().anyMatch(line -> line.contains("revoked added-key")));
            var data = savedData(directory);
            f.consoleCommand("list");
            until(() -> f.messages.stream().anyMatch(line -> line.startsWith("REVOKED added-key")));
            assertEquals(data, savedData(directory));
            assertEquals(3, f.operations.get());
            assertTrue(f.callbacks.stream().noneMatch(call -> call.player));
        }
    }

    @Test void revokedQueuedRequestNeverEntersStorage() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.manual = true;
            String token = f.playerCommand("install", "design-a");
            var check = f.next();
            f.onRegion(() -> f.allowed = false);
            f.fire(check);
            f.idle();
            assertEquals(0, f.operations.get());
            assertTrue(f.importStore.list(OWNER).isEmpty());
            f.onRegion(() -> f.allowed = true);
            assertTrue(f.pollPlayer(token).getFirst().contains("尚未开始"));
        }
    }

    @Test void historyMigrationUsesTheWorkerAndPollingDoesNotRepeatStorage() throws Exception {
        try (var f = new Fixture(directory, false)) {
            String token = f.consoleCommand("migrate-history");
            until(() -> f.messages.stream().anyMatch(line -> line.contains("无需迁移")));
            var before = savedData(directory);
            assertEquals(1, f.operations.get());
            f.onGlobal(() -> f.runtime.poll(f.console, token));
            f.onGlobal(() -> f.runtime.poll(f.console, token));
            assertEquals(1, f.operations.get());
            assertEquals(before, savedData(directory));
        }
    }

    @Test void queuedHistoryMigrationCannotStartAfterPublisherPermissionIsRevoked() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.manual = true;
            String token = f.consoleCommand("migrate-history");
            var check = f.next();
            f.onGlobal(() -> f.allowed = false);
            f.fire(check); f.idle();
            assertEquals(0, f.operations.get());
            assertFalse(Files.exists(directory.resolve("trusted-publishers/history-reserve.v2.json")));
            f.onGlobal(() -> f.allowed = true);
            assertTrue(f.onGlobal(() -> f.runtime.poll(f.console, token)).getFirst().contains("尚未开始"));
        }
    }

    @Test void permissionLossInsideCommitKeepsPersistedOutcomeAndSuppressesAutomaticReply() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.manual = true;
            String token = f.playerCommand("install", "design-a");
            f.beforeStorage = () -> f.onRegion(() -> f.allowed = false);
            f.fire(f.next());
            var response = f.next();
            f.fire(response);
            assertEquals(1, f.messages.size());
            assertEquals(1, f.importStore.list(OWNER).size());
            f.onRegion(() -> f.allowed = true);
            assertTrue(f.pollPlayer(token).getFirst().contains("已导入到个人库"));
            assertEquals(1, f.operations.get());
        }
    }

    @Test void everyResponseLineRechecksPermissionAndExplicitReceiptDoesNotRecompute() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.importStore.install(OWNER, "design-a");
            f.manual = true;
            String token = f.playerCommand("inspect", "player:design-a");
            f.fire(f.next());
            var response = f.next();
            f.onSend = () -> f.allowed = false;
            f.fire(response);
            assertEquals(2, f.messages.size()); // Queued receipt and one result line.
            f.onRegion(() -> f.allowed = true);
            f.onSend = () -> { };
            assertEquals(2, f.pollPlayer(token).size());
            assertEquals(1, f.operations.get());
        }
    }

    @Test void completedPrivateReceiptCannotMoveToReplacementPlayerOrConsole() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.manual = true;
            String token = f.playerCommand("install", "design-a");
            f.fire(f.next());
            var response = f.next();
            f.onRegion(() -> f.player = f.newPlayer());
            f.fire(response);
            assertEquals(1, f.messages.size());
            assertTrue(f.pollPlayer(token).getFirst().contains("不属于"));
            assertTrue(f.onGlobal(() -> f.runtime.poll(f.console, token)).getFirst().contains("不属于"));
            assertTrue(f.onGlobal(() -> f.runtime.poll(f.remote, token)).getFirst().contains("不属于"));
            assertEquals(1, f.operations.get());
        }
    }

    @Test void offlineReplacementDisabledAndServerChangeBeforeAuthorizationCancelWork() throws Exception {
        for (String mode : List.of("offline", "replacement", "disabled", "server")) {
            try (var f = new Fixture(directory.resolve(mode), true)) {
                f.manual = true;
                f.playerCommand("install", "design-a");
                var check = f.next();
                f.onRegion(() -> {
                    switch (mode) {
                        case "offline" -> f.online = false;
                        case "replacement" -> f.player = f.newPlayer();
                        case "disabled" -> f.enabled = false;
                        default -> f.sameServer = false;
                    }
                });
                f.fire(check);
                f.idle();
                assertEquals(0, f.operations.get(), mode);
                assertTrue(f.importStore.list(OWNER).isEmpty(), mode);
            }
        }
    }

    @Test void duplicateCallbacksAndReceiptPollingNeverRepeatMutation() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.manual = true;
            String token = f.playerCommand("install", "design-a");
            var check = f.next();
            f.fire(check); f.fire(check);
            var response = f.next();
            f.fire(response); f.fire(response);
            f.pollPlayer(token); f.pollPlayer(token);
            check.retire(); response.retire();
            f.idle();
            assertEquals(1, f.operations.get());
            assertEquals(1, f.importStore.list(OWNER).size());
        }
    }

    @Test void schedulerFailuresAndRetirementDoNotStartStorageAndLateCallbacksStayRejected() throws Exception {
        for (String mode : List.of("exception", "linkage", "null", "retired", "wrong-thread", "callback-then-retired")) {
            try (var f = new Fixture(directory.resolve(mode), true)) {
                f.scheduleMode = mode;
                f.playerCommand("install", "design-a");
                f.idle();
                assertEquals(0, f.operations.get(), mode);
                for (var call : f.callbacks) f.fire(call);
                assertEquals(0, f.operations.get(), mode);
            }
        }
    }

    @Test void permissionWaitTimesOutAndLateCallbackCannotStartMutation() throws Exception {
        try (var f = new Fixture(directory, true, 1, Duration.ofMillis(100), System::nanoTime)) {
            f.manual = true;
            String token = f.playerCommand("install", "design-a");
            var check = f.next();
            f.idle();
            f.fire(check);
            assertEquals(0, f.operations.get());
            assertTrue(check.cancels.get() > 0);
            assertTrue(f.pollPlayer(token).getFirst().contains("尚未开始"));
        }
    }

    @Test void capacityIncludesCompletedReceiptsAndExpirationNeverResubmits() throws Exception {
        var time = new AtomicLong();
        try (var f = new Fixture(directory, true, 1, Duration.ofSeconds(5), time::get)) {
            String token = f.playerCommand("install", "design-a");
            until(() -> f.messages.stream().anyMatch(line -> line.contains("已导入到个人库")));
            f.playerCommand("list");
            assertTrue(f.messages.getLast().contains("繁忙"));
            assertEquals(1, f.operations.get());
            time.set(Duration.ofSeconds(61).toNanos());
            assertTrue(f.pollPlayer(token).getFirst().contains("已过期"));
            assertEquals(1, f.operations.get());
            f.playerCommand("list");
            until(() -> f.operations.get() == 2);
            f.idle();
        }
    }

    @Test void queueDeadlineDoesNotExpireAnAlreadyEnteredWriteOrFreeItsCapacity() throws Exception {
        var time = new AtomicLong();
        try (var f = new Fixture(directory, true, 2, Duration.ofSeconds(5), time::get)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            f.beforeStorage = () -> { entered.countDown(); awaitUninterruptibly(release); };
            String first, second;
            try {
                first = f.playerCommand("install", "design-a");
                await(entered);
                second = f.playerCommand("list");
                time.set(Duration.ofSeconds(40).toNanos());
                assertTrue(f.pollPlayer(second).getFirst().contains("尚未开始"));
                assertTrue(f.pollPlayer(first).getFirst().contains("处理中"));
                f.playerCommand("list");
                assertTrue(f.messages.getLast().contains("繁忙"));
            } finally { release.countDown(); }
            f.idle();
            assertTrue(f.pollPlayer(first).getFirst().contains("已导入到个人库"));
            assertEquals(1, f.operations.get());
        }
    }

    @Test void shutdownWakesAuthorizationWaitAndQueuedWorkCannotResume() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.manual = true;
            f.playerCommand("install", "design-a");
            var check = f.next();
            f.playerCommand("list");
            assertTrue(f.runtime.shutdown(Duration.ofSeconds(1), Duration.ofSeconds(1)).complete());
            f.fire(check);
            assertEquals(0, f.operations.get());
            assertTrue(f.runtime.isStopped());
            assertEquals(2, f.messages.size());
        }
    }

    @Test void stuckStorageRetainsLeaseAndCommittedBytesSurviveShutdownWithoutFalseReply() throws Exception {
        try (var f = new Fixture(directory, true)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            f.afterStorage = () -> { entered.countDown(); awaitUninterruptibly(release); };
            try {
                f.playerCommand("install", "design-a");
                await(entered);
                var result = f.runtime.shutdown(Duration.ofMillis(5), Duration.ofMillis(5));
                assertFalse(result.complete());
                assertFalse(f.runtime.isStopped());
                assertThrows(IOException.class, () -> PersistentWorker.commands("contender", f.leasePath, 1));
            } finally { release.countDown(); }
            until(f.runtime::isStopped);
            assertEquals(1, f.importStore.list(OWNER).size());
            assertEquals(1, f.messages.size());
            try (var reopened = PersistentWorker.commands("reopened", f.leasePath, 1)) { assertFalse(reopened.isShutdown()); }
        }
    }

    @Test void responseFailurePreservesReceiptAndDoesNotReplayOrRedirectMutation() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.manual = true;
            String token = f.playerCommand("install", "design-a");
            f.fire(f.next());
            var response = f.next();
            f.failSend = true;
            f.fire(response);
            f.failSend = false;
            assertTrue(f.pollPlayer(token).getFirst().contains("已导入到个人库"));
            assertEquals(1, f.operations.get());
            assertTrue(f.callbacks.stream().allMatch(call -> call.player));
        }
    }

    @Test void rconReceiptRequiresFreshInvocationAuthorizationAndNeverUsesClosedSender() throws Exception {
        try (var f = new Fixture(directory, false)) {
            String token = f.remoteCommand(f.remote, "add", "added-key", "incoming");
            assertEquals(0, f.operations.get());
            until(() -> {
                var lines = f.pollRemote(f.otherRemote, token);
                return lines.stream().anyMatch(line -> line.contains("active added-key"));
            });
            var before = savedData(directory);
            f.pollRemote(f.otherRemote, token); f.pollRemote(f.remote, token);
            assertEquals(1, f.operations.get());
            assertEquals(before, savedData(directory));
            assertTrue(f.callbacks.isEmpty());
            assertEquals(1, f.messages.size()); // Only original synchronous enqueue receipt.
        }
    }

    @Test void rconWithoutConfirmationOrAfterPermissionRevocationNeverWrites() throws Exception {
        try (var f = new Fixture(directory, false, 2, Duration.ofMillis(100), System::nanoTime)) {
            String token = f.remoteCommand(f.remote, "add", "added-key", "incoming");
            f.onGlobal(() -> f.allowed = false);
            assertTrue(f.pollRemote(f.otherRemote, token).isEmpty());
            f.idle();
            f.onGlobal(() -> f.allowed = true);
            assertTrue(f.pollRemote(f.remote, token).getFirst().contains("尚未开始"));
            assertEquals(0, f.operations.get());
            assertTrue(f.trustStore.listEntries().stream().noneMatch(entry -> entry.keyId().equals("added-key")));
        }
    }

    @Test void rconDifferentReceiptsAreIndependentAndInvalidTokensCannotSubmit() throws Exception {
        try (var f = new Fixture(directory, false)) {
            String first = f.remoteCommand(f.remote, "add", "added-key", "incoming");
            String second = f.remoteCommand(f.otherRemote, "revoke", "added-key", "retired");
            assertNotEquals(first, second);
            assertTrue(f.pollRemote(f.remote, UUID.randomUUID().toString()).getFirst().contains("无效"));
            assertTrue(f.pollRemote(f.remote, "list").getFirst().contains("无效"));
            assertEquals(0, f.operations.get());
            until(() -> f.pollRemote(f.remote, first).stream().anyMatch(line -> line.contains("active added-key")));
            until(() -> f.pollRemote(f.otherRemote, second).stream().anyMatch(line -> line.contains("revoked added-key")));
            for (int i = 0; i < 3; i++) { f.pollRemote(f.remote, first); f.pollRemote(f.otherRemote, second); }
            assertEquals(2, f.operations.get());
            assertFalse(f.trustStore.listEntries().stream().filter(entry -> entry.keyId().equals("added-key")).findFirst().orElseThrow().trusted());
        }
    }

    @Test void invalidPagesOversizedArgsWrongThreadAndUnsupportedSendersNeverQueue() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.imports.handle(f.player, new String[]{"list"});
            f.onRegion(() -> {
                f.imports.handle(f.player, new String[]{"list", "01"});
                f.imports.handle(f.player, new String[]{"install", "a".repeat(1025)});
                assertEquals(List.of("result"), f.imports.complete(f.player, new String[]{"re"}));
                assertTrue(f.imports.complete(f.player, new String[]{"result", ""}).isEmpty());
            });
            assertTrue(f.onGlobal(() -> f.runtime.submit(f.unknown, () -> { fail("Unexpected work"); return List.of(); })).isEmpty());
            assertEquals(0, f.operations.get());
            assertTrue(f.callbacks.isEmpty());
        }
    }

    @Test void realStorageErrorProducesBoundedReceiptAndNoParserDetails() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.storageFailure = new IOException("C:/private/inbox §c\nraw parser failure");
            String token = f.playerCommand("install", "design-a");
            until(() -> f.messages.stream().anyMatch(line -> line.contains("未确认完成")));
            var result = f.pollPlayer(token);
            assertTrue(result.getFirst().contains("未确认完成"));
            assertFalse(result.getFirst().contains("private"));
            safeLines(f.messages);
            assertEquals(1, f.operations.get());
            assertTrue(f.importStore.list(OWNER).isEmpty());
        }
    }

    @Test void callbacksAfterResponseRetirementDoNotSendButReceiptRemainsReadable() throws Exception {
        try (var f = new Fixture(directory, true)) {
            f.manual = true;
            String token = f.playerCommand("install", "design-a");
            f.fire(f.next());
            var response = f.next();
            response.retire();
            f.fire(response);
            assertEquals(1, f.messages.size());
            assertTrue(f.pollPlayer(token).getFirst().contains("已导入到个人库"));
            assertEquals(1, f.operations.get());
        }
    }

    @Test void completedReceiptExpiresBeforeLateAutomaticResponse() throws Exception {
        var time = new AtomicLong();
        try (var f = new Fixture(directory, true, 1, Duration.ofSeconds(5), time::get)) {
            f.manual = true;
            String token = f.playerCommand("install", "design-a");
            f.fire(f.next());
            var response = f.next();
            time.set(Duration.ofSeconds(61).toNanos());
            f.fire(response);
            assertEquals(1, f.messages.size());
            assertTrue(f.pollPlayer(token).getFirst().contains("已过期"));
            assertEquals(1, f.importStore.list(OWNER).size());
        }
    }

    @Test void storedReceiptTextIsBoundedBeforePollingAndFailedExecutionIsNeverRepeated() throws Exception {
        try (var f = new Fixture(directory, true)) {
            var calls = new AtomicInteger();
            var first = f.onRegion(() -> f.runtime.submit(f.player, () -> {
                calls.incrementAndGet(); return List.of("§\n\u202e" + "界".repeat(2000));
            }));
            String token = first.getFirst().substring(first.getFirst().lastIndexOf(' ') + 1);
            f.idle();
            var receipt = f.pollPlayer(token);
            safeLines(receipt);
            assertTrue(receipt.getFirst().endsWith("…"));
            var second = f.onRegion(() -> f.runtime.submit(f.player, () -> {
                calls.incrementAndGet(); throw new IllegalStateException("private failure");
            }));
            String failed = second.getFirst().substring(second.getFirst().lastIndexOf(' ') + 1);
            f.idle();
            assertTrue(f.pollPlayer(failed).getFirst().contains("未确认完成"));
            f.pollPlayer(failed); f.pollPlayer(token);
            assertEquals(2, calls.get());
        }
    }

    @Test void runtimeRejectsInvalidCapacityAndTimeoutsWithoutScheduling() throws Exception {
        try (var f = new Fixture(directory, true)) {
            for (int capacity : List.of(0, 129)) assertThrows(IllegalArgumentException.class,
                    () -> new DesignCommandRuntime(f.plugin, f.worker, DesignImportController.PERMISSION, "design", capacity,
                            Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofSeconds(60), System::nanoTime));
            for (Duration invalid : List.of(Duration.ZERO, Duration.ofSeconds(-1), Duration.ofSeconds(6)))
                assertThrows(IllegalArgumentException.class, () -> new DesignCommandRuntime(f.plugin, f.worker,
                        DesignImportController.PERMISSION, "design", 1, invalid, Duration.ofSeconds(30), Duration.ofSeconds(60), System::nanoTime));
            assertThrows(IllegalArgumentException.class, () -> f.runtime.shutdown(Duration.ofMillis(-1), Duration.ZERO));
            assertFalse(f.runtime.isStopped());
            assertTrue(f.callbacks.isEmpty());
        }
    }

    @Test void storedReceiptKeepsAnExactLimitLineAndRepairsMalformedUtf16() throws Exception {
        try (var f = new Fixture(directory, true)) {
            String exact = "界".repeat(511) + "🚀";
            var first = f.onRegion(() -> f.runtime.submit(f.player, () -> List.of(exact, "a\uD800b\uDC00🚀")));
            String token = first.getFirst().substring(first.getFirst().lastIndexOf(' ') + 1);
            f.idle();
            assertEquals(List.of(exact, "a\uFFFDb\uFFFD🚀"), f.pollPlayer(token));
            assertEquals(List.of(exact, "a\uFFFDb\uFFFD🚀"), f.pollPlayer(token));
        }
    }

    @Test void publicFactoriesOwnSeparateLeasesAndReleaseThemOnClose() throws Exception {
        try (var f = new Fixture(directory, true)) {
            try (var publishers = PublisherTrustController.open(f.plugin, directory)) {
                assertThrows(IOException.class, () -> PublisherTrustController.open(f.plugin, directory));
                assertThrows(IOException.class, () -> DesignImportController.open(f.plugin, directory));
                assertFalse(publishers.isStopped());
            }
            try (var reopened = PublisherTrustController.open(f.plugin, directory)) { assertFalse(reopened.isStopped()); }
        }
    }

    @Test void onePlayerCannotFillAllGlobalReceiptSlotsAndAnotherPlayerCanStillSubmit() throws Exception {
        try (var f = new Fixture(directory, true, 32, Duration.ofSeconds(5), System::nanoTime)) {
            f.manual = true;
            var tokens = new ArrayList<String>();
            for (int i = 0; i < 8; i++) tokens.add(f.playerCommand("list"));
            assertTrue(tokens.stream().allMatch(token -> !token.isEmpty()));
            f.next();
            assertEquals("", f.playerCommand("list"), "Ninth player request must not reserve another slot");
            assertTrue(f.messages.getLast().contains("额度"));
            var other = f.onRegion(() -> f.newPlayer(OTHER));
            var reply = f.onRegion(() -> f.runtime.submit(other, () -> List.of("other player")));
            assertTrue(reply.getFirst().contains(" result "));
            assertEquals(0, f.operations.get());
        }
    }

    @Test void reconnectCannotResetPlayerQuotaOrClaimPreviousConnectionReceipts() throws Exception {
        try (var f = new Fixture(directory, true, 32, Duration.ofSeconds(5), System::nanoTime)) {
            f.manual = true;
            String first = f.playerCommand("list");
            f.next();
            for (int i = 1; i < 8; i++) assertFalse(f.playerCommand("list").isEmpty());
            f.onRegion(() -> f.player = f.newPlayer());
            assertEquals("", f.playerCommand("list"));
            assertTrue(f.pollPlayer(first).getFirst().contains("不属于"));
            assertEquals(0, f.operations.get());
        }
    }

    @Test void rconSenderReplacementSharesOneQuotaButConsoleAndPlayersKeepSeparateAllowances() throws Exception {
        try (var f = new Fixture(directory, false, 32, Duration.ofSeconds(5), System::nanoTime)) {
            f.manual = true;
            for (int i = 0; i < 8; i++) assertFalse(f.remoteCommand(i % 2 == 0 ? f.remote : f.otherRemote, "list").isEmpty());
            assertEquals("", f.remoteCommand(f.sender(RemoteConsoleCommandSender.class), "list"));
            assertTrue(f.messages.getLast().contains("额度"));
            assertFalse(f.consoleCommand("list").isEmpty());
            var playerReply = f.onRegion(() -> f.runtime.submit(f.player, () -> List.of("player")));
            assertTrue(playerReply.getFirst().contains(" result "));
            assertEquals(0, f.operations.get());
        }
    }

    @Test void completedAndDeliveredReceiptsStillCountUntilTheirOwnExpiry() throws Exception {
        var time = new AtomicLong();
        try (var f = new Fixture(directory, true, 32, Duration.ofSeconds(5), time::get)) {
            for (int i = 0; i < 8; i++) {
                assertFalse(f.playerCommand("list").isEmpty());
                f.idle(); f.onRegion(() -> { });
                time.addAndGet(Duration.ofSeconds(1).toNanos());
            }
            assertEquals(8, f.operations.get());
            assertEquals("", f.playerCommand("list"));
            time.set(Duration.ofSeconds(60).toNanos()); // Only the first result expires.
            assertFalse(f.playerCommand("list").isEmpty());
            f.idle(); f.onRegion(() -> { });
            assertEquals("", f.playerCommand("list"));
            assertEquals(9, f.operations.get());
        }
    }

    @Test void queuedCancellationRetainsQuotaAndAnEnteredWriteCannotExpireOutOfItsSlot() throws Exception {
        var time = new AtomicLong();
        try (var f = new Fixture(directory, true, 32, Duration.ofSeconds(5), time::get)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            f.afterStorage = () -> { entered.countDown(); awaitUninterruptibly(release); };
            String writing;
            try {
                writing = f.playerCommand("install", "design-a"); await(entered);
                for (int i = 0; i < 7; i++) assertFalse(f.playerCommand("list").isEmpty());
                time.set(Duration.ofSeconds(31).toNanos());
                assertTrue(f.pollPlayer(writing).getFirst().contains("处理中"));
                assertEquals("", f.playerCommand("list"));
                time.set(Duration.ofSeconds(92).toNanos());
                for (int i = 0; i < 7; i++) assertFalse(f.playerCommand("list").isEmpty());
                assertEquals("", f.playerCommand("list"));
            } finally { release.countDown(); }
            f.idle();
            assertTrue(f.pollPlayer(writing).getFirst().contains("已导入到个人库"));
        }
    }

    @Test void concurrentRconSendersCannotBothConsumeTheLastSharedSlot() throws Exception {
        try (var f = new Fixture(directory, false, 32, Duration.ofSeconds(5), System::nanoTime)) {
            for (int i = 0; i < 7; i++) assertFalse(f.remoteCommand(f.remote, "list").isEmpty());
            var start = new CountDownLatch(1);
            var callers = Executors.newFixedThreadPool(2);
            try {
                var responses = new ArrayList<Future<String>>();
                for (int i = 0; i < 2; i++) responses.add(callers.submit(() -> {
                    await(start);
                    var remote = proxy(RemoteConsoleCommandSender.class, (method, args) -> {
                        assertEquals("hasPermission", method);
                        assertEquals(PublisherTrustController.PERMISSION, args[0]);
                        return true;
                    });
                    return f.runtime.submit(remote, () -> List.of("unused")).getFirst();
                }));
                start.countDown();
                int accepted = 0;
                for (var response : responses) if (response.get(5, TimeUnit.SECONDS).contains(" result ")) accepted++;
                assertEquals(1, accepted);
                assertEquals(0, f.operations.get());
            } finally { shutdown(callers); }
        }
    }

    @Test void globalCapacityStillBoundsMultiplePlayerBucketsAndDeniedRequestsConsumeNothing() throws Exception {
        try (var f = new Fixture(directory, true, 32, Duration.ofSeconds(5), System::nanoTime)) {
            f.manual = true;
            f.onRegion(() -> f.allowed = false);
            f.playerCommand("list");
            f.onRegion(() -> f.allowed = true);
            var actors = new ArrayList<Player>();
            actors.add(f.player);
            for (int i = 1; i < 5; i++) {
                UUID id = new UUID(0, 90000 + i);
                actors.add(f.onRegion(() -> f.newPlayer(id)));
            }
            for (int i = 0; i < 4; i++) {
                var actor = actors.get(i);
                for (int j = 0; j < 8; j++) assertTrue(f.onRegion(() -> f.runtime.submit(actor, () -> List.of("unused"))).getFirst().contains(" result "));
            }
            assertTrue(f.onRegion(() -> f.runtime.submit(actors.get(4), () -> List.of("unused"))).getFirst().contains("繁忙"));
            assertEquals(0, f.operations.get());
        }
    }

    private static void until(BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(2);
        assertTrue(condition.getAsBoolean(), "Timed out awaiting design command outcome");
    }
    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
    }
    private static void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try {
            while (true) {
                try { assertTrue(latch.await(Math.max(0, end - System.nanoTime()), TimeUnit.NANOSECONDS)); return; }
                catch (InterruptedException ignored) { interrupted = true; }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }

    private static final class Fixture implements AutoCloseable {
        private final AtomicReference<Thread> regionThread = new AtomicReference<>(), globalThread = new AtomicReference<>();
        private final ExecutorService region = executor("design-test-region", regionThread), global = executor("design-test-global", globalThread);
        private final List<String> messages = new CopyOnWriteArrayList<>();
        private final List<Callback> callbacks = new CopyOnWriteArrayList<>();
        private final BlockingQueue<Callback> pending = new LinkedBlockingQueue<>();
        private final AtomicInteger operations = new AtomicInteger();
        private volatile boolean enabled = true, online = true, allowed = true, blueprintAllowed = true, arenaAllowed = true, programAllowed = true, sameServer = true, manual, failSend;
        private volatile String scheduleMode = "normal";
        private volatile Runnable beforeStorage = () -> { }, afterStorage = () -> { }, onSend = () -> { };
        private volatile IOException storageFailure;
        private volatile Player player;
        private final Map<UUID, Player> otherPlayers = new ConcurrentHashMap<>();
        private final ConsoleCommandSender console;
        private final RemoteConsoleCommandSender remote, otherRemote;
        private final CommandSender unknown;
        private final Plugin plugin;
        private final EntityScheduler entityScheduler;
        private final SignedDesignPackageStore importStore;
        private final dev.stargenesis.paper.blueprint.BlueprintStore blueprints;
        private final dev.stargenesis.paper.arena.ArenaRulesetStore arenas;
        private final dev.stargenesis.paper.program.ProgramStore programs;
        private final PublisherKeyStore trustStore;
        private final Path leasePath;
        private final PersistentWorker worker;
        private final DesignCommandRuntime runtime;
        private final DesignImportController imports;
        private final PublisherTrustController publishers;

        private Fixture(Path directory, boolean importing) throws Exception {
            this(directory, importing, 8, Duration.ofSeconds(5), System::nanoTime);
        }
        @SuppressWarnings("unchecked")
        private Fixture(Path directory, boolean importing, int capacity, Duration permissionTimeout, LongSupplier clock) throws Exception {
            entityScheduler = proxy(EntityScheduler.class, (method, args) -> {
                assertEquals("run", method); return schedule(true, (Consumer<ScheduledTask>) args[1], (Runnable) args[2]);
            });
            var globalScheduler = proxy(GlobalRegionScheduler.class, (method, args) -> {
                assertEquals("run", method); return schedule(false, (Consumer<ScheduledTask>) args[1], () -> { });
            });
            player = newPlayer();
            console = sender(ConsoleCommandSender.class);
            remote = sender(RemoteConsoleCommandSender.class);
            otherRemote = sender(RemoteConsoleCommandSender.class);
            unknown = sender(CommandSender.class);
            var server = proxy(Server.class, (method, args) -> switch (method) {
                case "isOwnedByCurrentRegion" -> Thread.currentThread() == regionThread.get();
                case "isGlobalTickThread" -> Thread.currentThread() == globalThread.get();
                case "getPlayer" -> { assertSame(regionThread.get(), Thread.currentThread()); yield OWNER.equals(args[0]) ? player : otherPlayers.get(args[0]); }
                case "getConsoleSender" -> console;
                case "getGlobalRegionScheduler" -> globalScheduler;
                default -> throw new AssertionError(method);
            });
            plugin = proxy(Plugin.class, (method, args) -> switch (method) {
                case "getServer" -> sameServer ? server : null;
                case "isEnabled" -> enabled;
                default -> throw new AssertionError(method);
            });
            var keys = trusted(directory, KEY);
            stage(directory, keys, "design-a", "worker-test");
            stageArena(directory, keys, "arena-a");
            stageProgram(directory, keys, "program-a");
            Files.createDirectories(directory.resolve("publisher-inbox"));
            Files.writeString(directory.resolve("publisher-inbox/incoming.pub"), pem(keys));
            importStore = new SignedDesignPackageStore(directory);
            blueprints = new dev.stargenesis.paper.blueprint.BlueprintStore(directory.resolve("blueprints"), new dev.stargenesis.design.DesignCodec());
            arenas = new dev.stargenesis.paper.arena.ArenaRulesetStore(directory.resolve("arenas"));
            programs = new dev.stargenesis.paper.program.ProgramStore(directory.resolve("programs"), new dev.stargenesis.design.TypedProgramCodec());
            trustStore = new PublisherKeyStore(directory.resolve("trusted-publishers"));
            leasePath = directory.resolve(importing ? ".import-commands" : ".publisher-commands");
            worker = PersistentWorker.commands("test-design-command-worker", leasePath, capacity);
            runtime = new DesignCommandRuntime(plugin, worker,
                    importing ? DesignImportController.PERMISSION : PublisherTrustController.PERMISSION,
                    importing ? "/genesis design" : "/genesis design publishers", capacity,
                    permissionTimeout, Duration.ofSeconds(30), Duration.ofSeconds(60), clock);
            imports = new DesignImportController(new DesignImportController.Access() {
                public List<SignedDesignPackageStore.Imported> list(UUID owner) throws IOException { storage(); return importStore.list(owner); }
                public DesignDocument load(UUID owner, DesignId id) throws IOException { storage(); return importStore.load(owner, id); }
                public SignedDesignPackageStore.Imported install(UUID owner, String alias) throws IOException {
                    storage(); var result = importStore.install(owner, alias); afterStorage.run(); return result;
                }
            }, runtime, new SignedBlueprintImportService((owner, id) -> { storage(); return importStore.loadVerified(owner, id); },
                    copy -> { var saved = blueprints.save(copy.metadata().author(), copy, ""); afterStorage.run(); return saved; }),
                    new SignedArenaImportService((owner, id) -> { storage(); return importStore.loadVerified(owner, id); },
                    copy -> { var saved = arenas.saveDraft(copy.metadata().author(), copy, ""); afterStorage.run(); return saved; }),
                    new SignedProgramImportService((owner, id) -> { storage(); return importStore.loadVerified(owner, id); },
                    (owner, id, program, origin) -> { var saved = programs.createImported(owner, id, program, origin); afterStorage.run(); return saved; }));
            publishers = new PublisherTrustController(new PublisherTrustController.Access() {
                public List<PublisherKeyStore.PublisherEntry> listEntries() throws IOException { storage(); return trustStore.listEntries(); }
                public PublisherKeyStore.PublisherEntry addFromInbox(String key, String alias) throws IOException { storage(); return trustStore.addFromInbox(key, alias); }
                public PublisherKeyStore.PublisherEntry revoke(String key, String reason) throws IOException { storage(); return trustStore.revoke(key, reason); }
                public PublisherKeyStore.HistoryCapacity migrateLegacyHistory() throws IOException { storage(); return trustStore.migrateLegacyHistory(); }
            }, runtime);
        }
        private void storage() throws IOException {
            assertNotSame(regionThread.get(), Thread.currentThread());
            assertNotSame(globalThread.get(), Thread.currentThread());
            operations.incrementAndGet(); beforeStorage.run();
            if (storageFailure != null) throw storageFailure;
        }
        private ScheduledTask schedule(boolean player, Consumer<ScheduledTask> action, Runnable retired) {
            assertNotSame(regionThread.get(), Thread.currentThread());
            assertNotSame(globalThread.get(), Thread.currentThread());
            if (scheduleMode.equals("exception")) throw new RejectedExecutionException("Fixture rejected");
            if (scheduleMode.equals("linkage")) throw new NoClassDefFoundError("Fixture missing scheduler");
            if (scheduleMode.equals("null")) return null;
            var call = new Callback(player, action, retired); callbacks.add(call);
            if (scheduleMode.equals("retired")) call.retire();
            else if (scheduleMode.equals("wrong-thread")) call.run();
            else if (scheduleMode.equals("callback-then-retired")) { fire(call); call.retire(); }
            else if (manual) pending.add(call);
            else (player ? region : global).execute(call::run);
            return call.task;
        }
        private Player newPlayer() {
            return newPlayer(OWNER);
        }
        private Player newPlayer(UUID id) {
            var created = proxy(Player.class, (method, args) -> {
                assertSame(regionThread.get(), Thread.currentThread(), "Player called on wrong thread");
                return switch (method) {
                    case "getUniqueId" -> id;
                    case "getScheduler" -> entityScheduler;
                    case "isOnline" -> online;
                    default -> senderCall(method, args);
                };
            });
            if (!id.equals(OWNER)) otherPlayers.put(id, created);
            return created;
        }
        private <T extends CommandSender> T sender(Class<T> type) {
            return proxy(type, (method, args) -> {
                assertSame(globalThread.get(), Thread.currentThread(), "Console/RCON called outside command thread");
                return senderCall(method, args);
            });
        }
        private Object senderCall(String method, Object[] args) {
            return switch (method) {
                case "hasPermission" -> {
                    assertTrue(List.of(DesignImportController.PERMISSION, PublisherTrustController.PERMISSION,
                            DesignImportController.BLUEPRINT_PERMISSION, DesignImportController.ARENA_PERMISSION,
                            DesignImportController.PROGRAM_PERMISSION).contains(args[0]));
                    yield DesignImportController.BLUEPRINT_PERMISSION.equals(args[0]) ? blueprintAllowed
                            : DesignImportController.ARENA_PERMISSION.equals(args[0]) ? arenaAllowed
                            : DesignImportController.PROGRAM_PERMISSION.equals(args[0]) ? programAllowed : allowed;
                }
                case "sendMessage" -> {
                    if (failSend) throw new IllegalStateException("Closed response buffer");
                    messages.add((String) args[0]); onSend.run(); yield null;
                }
                default -> throw new AssertionError(method);
            };
        }
        private String playerCommand(String... args) {
            int before = messages.size(); onRegion(() -> imports.handle(player, args)); return token(before);
        }
        private String consoleCommand(String... args) {
            int before = messages.size(); onGlobal(() -> publishers.handle(console, args)); return token(before);
        }
        private String remoteCommand(CommandSender sender, String... args) {
            int before = messages.size(); onGlobal(() -> publishers.handle(sender, args)); return token(before);
        }
        private String token(int begin) {
            return messages.subList(begin, messages.size()).stream().filter(line -> line.contains(" result "))
                    .map(line -> line.substring(line.lastIndexOf(' ') + 1)).findFirst().orElse("");
        }
        private List<String> pollPlayer(String token) { return onRegion(() -> runtime.poll(player, token)); }
        private List<String> pollRemote(CommandSender sender, String token) { return onGlobal(() -> runtime.poll(sender, token)); }
        private void onRegion(Runnable action) { run(region, () -> { action.run(); return null; }); }
        private <T> T onRegion(Supplier<T> action) { return run(region, action); }
        private void onGlobal(Runnable action) { run(global, () -> { action.run(); return null; }); }
        private <T> T onGlobal(Supplier<T> action) { return run(global, action); }
        private void fire(Callback call) { run(call.player ? region : global, () -> { call.run(); return null; }); }
        private Callback next() throws InterruptedException { var result = pending.poll(5, TimeUnit.SECONDS); assertNotNull(result); return result; }
        private void idle() { var marker = new CountDownLatch(1); worker.execute(marker::countDown); await(marker); }
        @Override public void close() {
            try { assertTrue(runtime.shutdown(Duration.ofSeconds(2), Duration.ofSeconds(1)).complete()); }
            finally { shutdown(region); shutdown(global); }
        }
    }
    private static final class Callback {
        private final boolean player;
        private final Consumer<ScheduledTask> action;
        private final Runnable retired;
        private final AtomicInteger cancels = new AtomicInteger();
        private final ScheduledTask task = proxy(ScheduledTask.class, (method, args) -> {
            assertEquals("cancel", method); cancels.incrementAndGet(); return ScheduledTask.CancelledState.CANCELLED_BY_CALLER;
        });
        private Callback(boolean player, Consumer<ScheduledTask> action, Runnable retired) { this.player = player; this.action = action; this.retired = retired; }
        private void run() { action.accept(task); }
        private void retire() { retired.run(); }
    }
    private static ExecutorService executor(String name, AtomicReference<Thread> reference) {
        return Executors.newSingleThreadExecutor(action -> { var thread = new Thread(action, name); thread.setDaemon(true); reference.set(thread); return thread; });
    }
    private static <T> T run(ExecutorService executor, Supplier<T> action) {
        try { return executor.submit(action::get).get(5, TimeUnit.SECONDS); }
        catch (ExecutionException failure) {
            if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
            if (failure.getCause() instanceof Error error) throw error;
            throw new AssertionError(failure.getCause());
        } catch (Exception failure) { throw new AssertionError(failure); }
    }
    private static void shutdown(ExecutorService executor) {
        executor.shutdownNow();
        try { assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS)); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
    }
    @FunctionalInterface private interface Call { Object invoke(String method, Object[] args); }
    private static <T> T proxy(Class<T> type, Call call) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (instance, method, args) -> call.invoke(method.getName(), args)));
    }
}
