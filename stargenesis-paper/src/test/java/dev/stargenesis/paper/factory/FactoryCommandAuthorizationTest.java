package dev.stargenesis.paper.factory;

import dev.stargenesis.paper.runtime.PersistentWorker;
import dev.stargenesis.sim.FactoryAction;
import dev.stargenesis.sim.FactoryConfig;
import dev.stargenesis.sim.FactoryInput;
import dev.stargenesis.sim.FactoryReplay;
import dev.stargenesis.sim.FactoryReplayVerifier;
import dev.stargenesis.sim.FactoryWorld;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class FactoryCommandAuthorizationTest {
    @TempDir Path directory;
    private static final UUID ALICE = new UUID(0, 9201), BOB = new UUID(0, 9202),
            CAROL = new UUID(0, 9203), DAVE = new UUID(0, 9204);
    private static final List<UUID> PLAYERS = List.of(ALICE, BOB, CAROL, DAVE);
    private static final FactoryConfig SHORT = new FactoryConfig(100, 16, 16, 4, 2, 6, 16, 0, 5_000);

    @Test void queuedPruneAndResetCannotDeleteHistoryAfterManagementPermissionIsWithdrawn() throws Exception {
        for (String command : List.of("prune", "reset")) {
            try (var f = new Fixture(directory.resolve(command))) {
                var replay = f.seed(true); byte[] before = Files.readAllBytes(f.file(replay));
                f.alice.manage = true;
                try (var gate = f.block()) { f.command(ALICE, command, replay.matchId()); f.alice.manage = false; }
                f.finish(); assertTrue(Files.exists(f.file(replay)), "Revoked manager deleted factory history");
                assertArrayEquals(before, Files.readAllBytes(f.file(replay)));
            }
        }
    }

    @Test void queuedStepCannotAdvanceAfterBasePermissionIsWithdrawn() throws Exception {
        try (var f = new Fixture(directory)) {
            var replay = f.seed(false); byte[] before = Files.readAllBytes(f.file(replay));
            try (var gate = f.block()) { f.command(ALICE, "step", "1"); f.alice.allowed = false; }
            f.finish(); assertArrayEquals(before, Files.readAllBytes(f.file(replay)));
            assertTrue(f.alice.messages.isEmpty());
        }
    }

    @Test void queuedManagerCatalogCannotRevealForeignHistoryAfterRevocation() throws Exception {
        try (var f = new Fixture(directory)) {
            var replay = f.seedForeign(); f.alice.manage = true;
            try (var gate = f.block()) { f.command(ALICE, "matches"); f.alice.manage = false; }
            f.finish(); assertFalse(f.alice.messages.stream().anyMatch(line -> line.contains(replay.matchId())));
        }
    }

    @Test void dashboardStopsSendingLinesWhenPermissionIsWithdrawn() throws Exception {
        try (var f = new Fixture(directory)) {
            var replay = f.seed(false); byte[] before = Files.readAllBytes(f.file(replay));
            f.alice.onSend = () -> f.alice.allowed = false;
            f.command(ALICE, "dashboard"); f.finish();
            assertEquals(1, f.alice.messages.size()); assertArrayEquals(before, Files.readAllBytes(f.file(replay)));
        }
    }

    @Test void queuedInviteCannotCreateAnInvitationAfterPermissionIsWithdrawn() throws Exception {
        try (var f = new Fixture(directory)) {
            try (var gate = f.block()) { f.command(ALICE, "invite", "Bob"); f.globals(); f.alice.allowed = false; }
            f.finish(); assertThrows(IllegalStateException.class, () -> f.work(() -> f.service.accept(BOB)));
            assertTrue(f.service.organizations().isEmpty()); assertTrue(f.bob.messages.isEmpty());
        }
    }

    @Test void queuedAcceptCannotPersistOrganizationsAfterPermissionIsWithdrawn() throws Exception {
        try (var f = new Fixture(directory)) {
            f.work(() -> { f.service.invite(ALICE, BOB); return null; });
            try (var gate = f.block()) { f.command(BOB, "accept"); f.bob.allowed = false; }
            f.finish(); assertTrue(f.persistence.loadOrganizations().isEmpty());
            assertTrue(f.service.organizations().isEmpty());
        }
    }

    @Test void fourPlayersCanInviteAcceptStartBidStepAndReplayThroughTheActualController() throws Exception {
        try (var f = new Fixture(directory)) {
            f.command(ALICE, "invite", "Bob"); f.finish();
            assertTrue(f.bob.messages.getFirst().contains("邀请"));
            f.command(BOB, "accept"); f.finish();
            f.command(CAROL, "invite", "Dave"); f.finish();
            f.command(DAVE, "accept"); f.finish();
            assertEquals(4, f.persistence.loadOrganizations().size());
            f.command(ALICE, "start", "42"); f.finish();
            assertEquals(1, f.persistence.catalog().size());
            assertTrue(f.actors.values().stream().allMatch(a -> a.messages.stream().anyMatch(s -> s.contains("四人工厂已开始"))));
            f.command(ALICE, "bid", "10"); f.finish(); f.command(ALICE, "step", "2"); f.finish();
            var saved = f.persistence.catalog().getFirst(); assertEquals(3, saved.frames().size());
            assertTrue(FactoryReplayVerifier.verify(saved).passed());
            f.alice.messages.clear(); f.command(ALICE, "replay"); f.finish();
            assertTrue(f.alice.messages.getFirst().contains("回放通过"));
        }
    }

    @Test void managementIsRequiredForPruningButNotForAnOrdinaryPlayersOwnCommands() throws Exception {
        try (var f = new Fixture(directory)) {
            var history = f.seed(true);
            f.command(ALICE, "prune", history.matchId()); f.command(ALICE, "reset"); f.finish();
            assertTrue(Files.exists(f.file(history))); assertEquals(2, f.alice.messages.size());
            f.alice.manage = true;
            try (var gate = f.block()) { f.command(ALICE, "dashboard"); f.alice.manage = false; }
            f.alice.messages.clear(); f.finish(); assertTrue(f.alice.messages.size() > 1);
            f.alice.manage = true; f.command(ALICE, "prune", history.matchId()); f.finish();
            assertFalse(Files.exists(f.file(history)));
            var next = f.seed(true); f.command(ALICE, "reset", next.matchId()); f.finish();
            assertFalse(Files.exists(f.file(next)));
        }
    }

    @Test void catalogPrivilegeCannotExpandWhileQueuedAndManagerRepliesStopAfterWithdrawal() throws Exception {
        try (var f = new Fixture(directory)) {
            var foreign = f.seedForeign();
            try (var gate = f.block()) { f.command(ALICE, "matches"); f.alice.manage = true; }
            f.finish(); assertFalse(f.alice.messages.stream().anyMatch(s -> s.contains(foreign.matchId())));
            f.seedForeign(); f.alice.messages.clear(); f.alice.onSend = () -> f.alice.manage = false;
            f.command(ALICE, "matches"); f.finish(); assertEquals(1, f.alice.messages.size());
        }
    }

    @Test void deniedAdmissionAndWrongRegionCannotScheduleServiceWork() throws Exception {
        try (var f = new Fixture(directory)) {
            var replay = f.seed(false); byte[] before = Files.readAllBytes(f.file(replay));
            assertTrue(f.controller.handle(f.alice.player, new String[]{"step", "1"}));
            f.alice.allowed = false; f.command(ALICE, "step", "1"); f.finish();
            assertEquals(0, f.scheduled.get()); assertEquals(1, f.alice.messages.size());
            assertArrayEquals(before, Files.readAllBytes(f.file(replay)));
        }
    }

    @Test void disabledOfflineReplacementAndChangedServerContextsCannotAuthorizeAQueuedStep() throws Exception {
        for (String context : List.of("disabled", "offline", "replacement", "server")) {
            try (var f = new Fixture(directory.resolve(context))) {
                var replay = f.seed(false); byte[] before = Files.readAllBytes(f.file(replay));
                f.command(ALICE, "step", "1"); var callback = f.next();
                switch (context) {
                    case "disabled" -> f.enabled = false;
                    case "offline" -> f.alice.online = false;
                    case "replacement" -> f.alice.player = f.alice.newPlayer();
                    case "server" -> f.sameServer = false;
                }
                f.fire(callback); f.finish();
                assertArrayEquals(before, Files.readAllBytes(f.file(replay))); assertTrue(f.alice.messages.isEmpty());
            }
        }
    }

    @Test void reconnectRetiresQueuedCommandsEvenWhenTheSamePlayerObjectIsReused() throws Exception {
        try (var f = new Fixture(directory)) {
            var replay = f.seed(false); byte[] before = Files.readAllBytes(f.file(replay));
            try (var gate = f.block()) { f.command(ALICE, "step", "1"); f.reconnect(ALICE); }
            f.finish(); assertArrayEquals(before, Files.readAllBytes(f.file(replay)));
            f.command(ALICE, "step", "1"); f.finish();
            assertEquals(1, f.persistence.load(replay.matchId()).orElseThrow().frames().size());
        }
    }

    @Test void joinRestoreRechecksPermissionBeforeReadingAndResponding() throws Exception {
        try (var f = new Fixture(directory)) {
            f.seed(false); f.reconnect(ALICE); var callback = f.next(); f.alice.allowed = false;
            f.fire(callback); f.finish(); assertTrue(f.alice.messages.isEmpty());
            f.alice.allowed = true; f.reconnect(ALICE); f.finish();
            assertTrue(f.alice.messages.getFirst().contains("已恢复工厂"));
        }
    }

    @Test void schedulerFaultsWrongThreadAndRetirementCannotAuthorizeWork() throws Exception {
        for (String mode : List.of("null", "throw", "linkage", "retired", "wrong-thread", "grant-retired")) {
            try (var f = new Fixture(directory.resolve(mode))) {
                var replay = f.seed(false); byte[] before = Files.readAllBytes(f.file(replay)); f.mode = mode;
                f.command(ALICE, "step", "1"); f.finish(); assertArrayEquals(before, Files.readAllBytes(f.file(replay)));
            }
        }
    }

    @Test void permissionLookupFailureRejectsTheRequestWithoutExposingDetails() throws Exception {
        try (var f = new Fixture(directory)) {
            var replay = f.seed(false); byte[] before = Files.readAllBytes(f.file(replay));
            f.command(ALICE, "step", "1"); var check = f.next(); f.alice.failPermission = true; f.fire(check); f.finish();
            assertArrayEquals(before, Files.readAllBytes(f.file(replay))); assertTrue(f.alice.messages.isEmpty());
        }
    }

    @Test void permissionTimeoutRetiresLateAndRepeatedCallbacks() throws Exception {
        try (var f = new Fixture(directory, Duration.ofMillis(40))) {
            var replay = f.seed(false); byte[] before = Files.readAllBytes(f.file(replay));
            f.command(ALICE, "step", "1"); var check = f.next(); f.idle();
            assertTrue(check.cancels.get() > 0); f.fire(check); f.fire(check); f.finish();
            assertArrayEquals(before, Files.readAllBytes(f.file(replay)));
            assertEquals(1, f.alice.messages.size()); assertTrue(f.alice.messages.getFirst().contains("尚未执行"));
        }
    }

    @Test void queueAndGlobalDelayShareTheOriginalStartDeadline() throws Exception {
        for (String command : List.of("step", "start", "invite")) {
            try (var f = new Fixture(directory.resolve(command))) {
                var replay = f.seed(false); byte[] before = Files.readAllBytes(f.file(replay));
                try (var gate = f.block()) {
                    f.command(ALICE, command, command.equals("invite") ? "Bob" : "1");
                    f.clock.set(Duration.ofSeconds(30).toNanos()); f.globals();
                }
                f.finish(); assertArrayEquals(before, Files.readAllBytes(f.file(replay)));
                assertEquals(1, f.scheduled.get()); assertTrue(f.alice.messages.getFirst().contains("尚未执行"));
            }
        }
    }

    @Test void repeatedPermissionAndResponseCallbacksCannotReplayACommittedStep() throws Exception {
        try (var f = new Fixture(directory)) {
            var replay = f.seed(false); f.command(ALICE, "step", "1"); var check = f.next();
            f.fire(check); f.fire(check); f.idle(); var response = f.next();
            f.fire(response); var messages = List.copyOf(f.alice.messages); f.fire(response); f.fire(check);
            assertEquals(messages, f.alice.messages);
            assertEquals(1, f.persistence.load(replay.matchId()).orElseThrow().frames().size());
        }
    }

    @Test void revokedRetiredOrFailedRepliesNeverUndoOrReplayACommittedStep() throws Exception {
        for (String mode : List.of("revoked", "retired", "failure")) {
            try (var f = new Fixture(directory.resolve(mode))) {
                var replay = f.seed(false); f.command(ALICE, "step", "1"); f.fire(f.next()); f.idle();
                var response = f.next(); byte[] committed = Files.readAllBytes(f.file(replay));
                switch (mode) {
                    case "revoked" -> f.alice.allowed = false;
                    case "retired" -> response.retire.run();
                    case "failure" -> f.alice.failSend = true;
                }
                f.fire(response); f.fire(response); f.finish();
                assertTrue(f.alice.messages.isEmpty()); assertArrayEquals(committed, Files.readAllBytes(f.file(replay)));
                assertEquals(1, f.persistence.load(replay.matchId()).orElseThrow().frames().size());
            }
        }
    }

    @Test void closeCancelsAuthorizationAndReleasesTheDirectoryBeforeLateCallbacks() throws Exception {
        try (var f = new Fixture(directory)) {
            var replay = f.seed(false); byte[] before = Files.readAllBytes(f.file(replay));
            f.command(ALICE, "step", "1"); var check = f.next(); f.controller.close();
            assertTrue(f.controller.isStopped()); f.fire(check); f.fire(check);
            assertArrayEquals(before, Files.readAllBytes(f.file(replay))); assertTrue(f.alice.messages.isEmpty());
            try (var next = PersistentWorker.commands("factory-reopen", directory, 1)) { assertFalse(next.isShutdown()); }
            f.command(ALICE, "step", "1"); assertArrayEquals(before, Files.readAllBytes(f.file(replay)));
        }
    }

    @Test void fullQueueRejectsNewWorkAndReconnectRetiresEveryOldCommand() throws Exception {
        try (var f = new Fixture(directory)) {
            var replay = f.seed(false); byte[] before = Files.readAllBytes(f.file(replay));
            try (var gate = f.block()) {
                for (int i = 0; i < 129; i++) f.command(ALICE, "step", "1");
                f.fire(f.next()); assertEquals(1, f.alice.messages.size());
                assertTrue(f.alice.messages.getFirst().contains("队列已满")); f.reconnect(ALICE);
            }
            f.finish(); assertArrayEquals(before, Files.readAllBytes(f.file(replay)));
            f.command(ALICE, "step", "1"); f.finish();
            assertEquals(1, f.persistence.load(replay.matchId()).orElseThrow().frames().size());
        }
    }

    @Test void inviteRechecksBothConnectionsAfterThePermissionCallbackWait() throws Exception {
        try (var f = new Fixture(directory)) {
            f.command(ALICE, "invite", "Bob"); f.globals(); var check = f.next(); f.reconnect(BOB);
            f.fire(check); f.finish();
            assertThrows(IllegalStateException.class, () -> f.work(() -> f.service.accept(BOB)));
            assertTrue(f.bob.messages.isEmpty());
        }
    }

    @Test void notificationIsBoundToItsOriginalConnectionAndCurrentRecipientPermission() throws Exception {
        for (String mode : List.of("revoked", "reconnect", "retired", "failure", "duplicate")) {
            try (var f = new Fixture(directory.resolve(mode))) {
                f.command(ALICE, "invite", "Bob"); f.globals(); f.fire(f.next()); f.idle();
                var notification = f.next(); assertEquals(BOB, notification.owner);
                switch (mode) {
                    case "revoked" -> f.bob.allowed = false;
                    case "reconnect" -> f.reconnect(BOB);
                    case "retired" -> notification.retire.run();
                    case "failure" -> f.bob.failSend = true;
                }
                f.fire(notification); f.fire(notification); f.finish();
                assertEquals(mode.equals("duplicate") ? 1 : 0, f.bob.messages.size());
            }
        }
    }

    @Test void delayedStartExcludesAReconnectedParticipantFromItsOriginalOnlineSnapshot() throws Exception {
        try (var f = new Fixture(directory)) {
            f.teams();
            try (var gate = f.block()) { f.command(ALICE, "start", "42"); f.globals(); f.reconnect(BOB); }
            f.finish(); assertTrue(f.persistence.catalog().isEmpty());
            f.command(ALICE, "start", "42"); f.finish(); assertEquals(1, f.persistence.catalog().size());
        }
    }

    @Test void duplicatedGlobalStartCannotCreateTwoMatchesAndNotificationFailureCannotUndoTheFirst() throws Exception {
        for (boolean failNotification : List.of(false, true)) {
            try (var f = new Fixture(directory.resolve(Boolean.toString(failNotification)))) {
                f.teams(); f.command(ALICE, "start", "42");
                Runnable start = f.global.remove(); f.global.add(start); f.global.add(start); f.globals();
                if (failNotification) f.globalFailure = true;
                f.finish(); assertEquals(1, f.persistence.catalog().size());
                assertTrue(f.alice.messages.stream().anyMatch(s -> s.contains("工厂 0/100")));
            }
        }
    }

    @Test void globalSchedulingFailureDoesNotCreateAnInvitationOrStartAMatch() throws Exception {
        try (var f = new Fixture(directory)) {
            f.globalFailure = true; f.command(ALICE, "invite", "Bob"); f.command(ALICE, "start", "42"); f.finish();
            assertTrue(f.persistence.catalog().isEmpty()); assertTrue(f.service.organizations().isEmpty());
            assertEquals(2, f.alice.messages.size()); assertTrue(f.alice.messages.stream().allMatch(s -> s.contains("未能调度")));
        }
    }

    @Test void organizationWriteFailurePreservesInvitationAndExplicitRetryCommitsOnce() throws Exception {
        try (var f = new Fixture(directory)) {
            f.command(ALICE, "invite", "Bob"); f.finish();
            Path temporary = directory.resolve("organizations.json.tmp"); Files.createDirectory(temporary);
            f.bob.messages.clear(); f.command(BOB, "accept"); f.finish();
            assertTrue(f.persistence.loadOrganizations().isEmpty()); assertEquals(1, f.bob.messages.size());
            assertTrue(f.bob.messages.getFirst().contains("存档未能读写")); assertFalse(f.bob.messages.getFirst().contains(directory.toString()));
            Files.delete(temporary); f.command(BOB, "accept"); f.finish();
            assertEquals(Map.of(ALICE, BOB, BOB, ALICE), f.persistence.loadOrganizations());
            f.command(BOB, "accept"); f.finish(); assertEquals(2, f.persistence.loadOrganizations().size());
        }
    }

    @Test void matchWriteFailureAndMalformedInputPreserveOriginalBytesWithBoundedPlainErrors() throws Exception {
        try (var f = new Fixture(directory)) {
            var replay = f.seed(false); byte[] before = Files.readAllBytes(f.file(replay));
            Path temporary = f.file(replay).resolveSibling(f.file(replay).getFileName() + ".tmp"); Files.createDirectory(temporary);
            f.command(ALICE, "step", "1"); f.finish();
            assertArrayEquals(before, Files.readAllBytes(f.file(replay))); assertTrue(f.alice.messages.getFirst().contains("存档未能读写"));
            Files.delete(temporary); f.alice.messages.clear(); f.command(ALICE, "step", "§\n" + "x".repeat(600)); f.finish();
            String line = f.alice.messages.getFirst(); assertFalse(line.contains("§")); assertFalse(line.contains("\n"));
            assertTrue(line.codePointCount(0, line.length()) <= 512); assertArrayEquals(before, Files.readAllBytes(f.file(replay)));
            f.command(ALICE, "step", "1"); f.finish(); assertEquals(1, f.persistence.load(replay.matchId()).orElseThrow().frames().size());
        }
    }

    @Test void permissionWithdrawalAfterServiceEntryDoesNotRollBackItsCommit() throws Exception {
        try (var f = new Fixture(directory)) {
            var replay = f.seed(false);
            synchronized (f.persistence) {
                f.command(ALICE, "step", "1"); f.fire(f.next()); f.awaitStorageLock(); f.alice.allowed = false;
            }
            f.finish(); assertEquals(1, f.persistence.load(replay.matchId()).orElseThrow().frames().size());
            assertTrue(f.alice.messages.isEmpty());
        }
    }

    @Test void queuedCommandArgumentsAreCopiedAtAdmission() throws Exception {
        try (var f = new Fixture(directory)) {
            var replay = f.seed(false); String[] request = {"step", "1"};
            try (var gate = f.block()) { f.command(ALICE, request); request[1] = "6"; }
            f.finish(); assertEquals(1, f.persistence.load(replay.matchId()).orElseThrow().frames().size());
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Path root;
        final AtomicReference<Thread> regionThread = new AtomicReference<>();
        final AtomicReference<Thread> workerThread = new AtomicReference<>();
        final AtomicLong clock = new AtomicLong();
        final AtomicInteger scheduled = new AtomicInteger();
        final ExecutorService region = Executors.newSingleThreadExecutor(r -> {
            var thread = new Thread(r, "factory-test-region"); thread.setDaemon(true); regionThread.set(thread); return thread;
        });
        final ThreadLocal<UUID> regionOwner = new ThreadLocal<>();
        final ThreadLocal<Boolean> globalThread = ThreadLocal.withInitial(() -> false);
        final Map<UUID, Actor> actors = new LinkedHashMap<>();
        final BlockingQueue<Callback> pending = new LinkedBlockingQueue<>();
        final Queue<Runnable> global = new ConcurrentLinkedQueue<>();
        final PersistentWorker worker;
        final FactoryPersistence persistence;
        final FactoryService service;
        final FactoryController controller;
        final Plugin plugin;
        final Actor alice, bob;
        volatile boolean enabled = true, sameServer = true, globalFailure;
        volatile String mode = "normal";

        Fixture(Path root) throws Exception { this(root, Duration.ofSeconds(3)); }
        @SuppressWarnings("unchecked") Fixture(Path root, Duration permissionWait) throws Exception {
            this.root = root;
            var logger = Logger.getAnonymousLogger(); logger.setLevel(Level.OFF);
            for (int i = 0; i < PLAYERS.size(); i++) actors.put(PLAYERS.get(i), new Actor(PLAYERS.get(i), List.of("Alice", "Bob", "Carol", "Dave").get(i)));
            alice = actors.get(ALICE); bob = actors.get(BOB);
            GlobalRegionScheduler globalScheduler = proxy(GlobalRegionScheduler.class, (method, args) -> {
                assertEquals("execute", method); if (globalFailure) throw new RejectedExecutionException("private global failure");
                global.add((Runnable) args[1]); return null;
            });
            Server server = proxy(Server.class, (method, args) -> switch (method) {
                case "isOwnedByCurrentRegion" -> onOwner((Player) args[0]);
                case "getOnlinePlayers" -> actors.values().stream().filter(a -> a.online).map(a -> a.player).toList();
                case "getGlobalRegionScheduler" -> globalScheduler;
                case "getPlayer" -> {
                    assertTrue(globalThread.get() || regionOwner.get() != null);
                    Actor actor = actors.get(args[0]); yield actor != null && actor.online ? actor.player : null;
                }
                case "getPlayerExact" -> {
                    assertTrue(globalThread.get());
                    yield actors.values().stream().filter(a -> a.online && a.name.equals(args[0])).map(a -> a.player).findFirst().orElse(null);
                }
                default -> throw new AssertionError(method);
            });
            plugin = proxy(Plugin.class, (method, args) -> switch (method) {
                case "getServer" -> sameServer ? server : null;
                case "isEnabled" -> enabled;
                case "getLogger" -> logger;
                default -> throw new AssertionError(method);
            });
            worker = PersistentWorker.commands("factory-test-worker", root, 128);
            persistence = new FactoryPersistence(root); service = new FactoryService(persistence);
            controller = new FactoryController(plugin, worker, service, permissionWait, Duration.ofSeconds(30), clock::get);
        }

        final class Actor {
            final UUID id; final String name;
            final List<String> messages = new CopyOnWriteArrayList<>();
            final EntityScheduler scheduler;
            volatile Player player;
            volatile boolean allowed = true, manage, online = true, failSend, failPermission;
            volatile Runnable onSend = () -> { };

            @SuppressWarnings("unchecked") Actor(UUID id, String name) {
                this.id = id; this.name = name;
                scheduler = proxy(EntityScheduler.class, (method, args) -> {
                    assertEquals("run", method); scheduled.incrementAndGet();
                    if (mode.equals("null")) return null;
                    if (mode.equals("throw")) throw new RejectedExecutionException("private scheduler failure");
                    if (mode.equals("linkage")) throw new NoClassDefFoundError("private scheduler failure");
                    var callback = new Callback(id, (Consumer<ScheduledTask>) args[1], (Runnable) args[2]);
                    if (mode.equals("retired")) callback.retire.run();
                    else if (mode.equals("wrong-thread")) callback.run();
                    else if (mode.equals("grant-retired")) { fire(callback); callback.retire.run(); }
                    else pending.add(callback);
                    return callback.task;
                });
                player = newPlayer();
            }
            Player newPlayer() {
                return proxy(Player.class, (method, args) -> {
                    if (method.equals("getScheduler")) return scheduler;
                    if (method.equals("getUniqueId")) return id; // Immutable identity is safe during global enumeration.
                    assertEquals(id, regionOwner.get(), "Mutable player API must run on its owning region");
                    assertSame(regionThread.get(), Thread.currentThread());
                    return switch (method) {
                        case "getName" -> name;
                        case "isOnline" -> online;
                        case "hasPermission" -> {
                            if (failPermission) throw new IllegalStateException("private permission failure");
                            yield switch ((String) args[0]) {
                            case "stargenesis.factory" -> allowed;
                            case "stargenesis.factory.manage" -> manage;
                            default -> throw new AssertionError(args[0]);
                            };
                        }
                        case "sendMessage" -> {
                            if (failSend) throw new IllegalStateException("private send failure");
                            messages.add((String) args[0]); onSend.run(); yield null;
                        }
                        default -> throw new AssertionError(method);
                    };
                });
            }
        }

        boolean onOwner(Player player) {
            return Thread.currentThread() == regionThread.get() && actors.values().stream()
                    .anyMatch(a -> a.id.equals(regionOwner.get()) && a.player == player);
        }
        Path file(FactoryReplay replay) { return root.resolve(replay.matchId() + ".factory.json"); }
        FactoryReplay seed(boolean terminal) throws Exception { return seed(PLAYERS, terminal); }
        FactoryReplay seedForeign() throws Exception { return seed(List.of(new UUID(0, 9301), new UUID(0, 9302), new UUID(0, 9303), new UUID(0, 9304)), true); }
        FactoryReplay seed(List<UUID> players, boolean terminal) throws Exception {
            return work(() -> {
                try (var world = new FactoryWorld(UUID.randomUUID(), players, 42, SHORT)) {
                    if (terminal) for (int tick = 0; tick < SHORT.maxTicks(); tick++) world.step(new FactoryInput(tick, FactoryAction.pass(players.getFirst())));
                    var replay = world.replay(); persistence.save(replay); return replay;
                }
            });
        }
        <T> T work(Callable<T> action) throws Exception {
            var result = new CompletableFuture<T>(); worker.execute(() -> {
                try { workerThread.set(Thread.currentThread()); result.complete(action.call()); } catch (Throwable error) { result.completeExceptionally(error); }
            });
            try { return result.get(5, TimeUnit.SECONDS); }
            catch (ExecutionException error) { if (error.getCause() instanceof Exception failure) throw failure; throw (Error) error.getCause(); }
        }
        void command(UUID owner, String... args) { onRegion(owner, () -> assertTrue(controller.handle(actors.get(owner).player, args))); }
        void teams() throws Exception {
            work(() -> { service.invite(ALICE, BOB); service.accept(BOB); service.invite(CAROL, DAVE); service.accept(DAVE); return null; });
        }
        void reconnect(UUID owner) {
            onRegion(owner, () -> {
                Player player = actors.get(owner).player;
                controller.onQuit(new PlayerQuitEvent(player, Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED));
                controller.onJoin(new PlayerJoinEvent(player, Component.empty()));
            });
        }
        Callback next() throws Exception { var callback = pending.poll(3, TimeUnit.SECONDS); assertNotNull(callback); return callback; }
        void idle() throws Exception { barrier().get(4, TimeUnit.SECONDS); }
        CompletableFuture<Void> barrier() throws Exception {
            var idle = new CompletableFuture<Void>(); long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (true) {
                try { worker.execute(() -> idle.complete(null)); return idle; }
                catch (RejectedExecutionException full) { if (System.nanoTime() >= deadline) throw full; Thread.sleep(1); }
            }
        }
        void awaitStorageLock() throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (true) {
                var info = ManagementFactory.getThreadMXBean().getThreadInfo(workerThread.get().threadId());
                if (info != null && info.getThreadState() == Thread.State.BLOCKED && info.getLockInfo() != null
                        && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(persistence)
                        && info.getLockOwnerId() == Thread.currentThread().threadId()) return;
                assertTrue(System.nanoTime() < deadline, "Worker did not enter storage after authorization"); Thread.sleep(1);
            }
        }
        Gate block() throws Exception { var gate = new Gate(); worker.execute(gate::waitForRelease); assertTrue(gate.entered.await(3, TimeUnit.SECONDS)); return gate; }
        void globals() {
            globalThread.set(true);
            try { Runnable action; while ((action = global.poll()) != null) action.run(); }
            finally { globalThread.remove(); }
        }
        void fire(Callback callback) { onRegion(callback.owner, callback::run); }
        void finish() throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            for (int round = 0; round < 3; round++) {
                globals(); var idle = barrier();
                while (!idle.isDone()) {
                    globals(); var callback = pending.poll(5, TimeUnit.MILLISECONDS); if (callback != null) fire(callback);
                    assertTrue(System.nanoTime() < deadline, "Worker did not finish");
                }
                idle.get(); globals(); Callback callback; while ((callback = pending.poll()) != null) fire(callback);
            }
        }
        void onRegion(UUID owner, Runnable action) {
            try { region.submit(() -> {
                regionOwner.set(owner); try { action.run(); } finally { regionOwner.remove(); }
            }).get(3, TimeUnit.SECONDS); }
            catch (ExecutionException error) {
                if (error.getCause() instanceof Error fatal) throw fatal;
                if (error.getCause() instanceof RuntimeException failure) throw failure;
                throw new AssertionError(error.getCause());
            } catch (Exception error) { throw new AssertionError(error); }
        }
        @Override public void close() throws Exception {
            try { controller.close(); assertTrue(controller.isStopped()); }
            finally { region.shutdownNow(); assertTrue(region.awaitTermination(3, TimeUnit.SECONDS)); }
        }
    }

    private static final class Gate implements AutoCloseable {
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        void waitForRelease() {
            entered.countDown();
            try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
            catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new AssertionError(error); }
        }
        @Override public void close() { release.countDown(); }
    }
    private static final class Callback {
        final UUID owner; final Consumer<ScheduledTask> action; final Runnable retire; final ScheduledTask task;
        final AtomicInteger cancels = new AtomicInteger();
        Callback(UUID owner, Consumer<ScheduledTask> action, Runnable retire) {
            this.owner = owner; this.action = action; this.retire = retire;
            task = proxy(ScheduledTask.class, (method, args) -> {
                assertEquals("cancel", method); cancels.incrementAndGet(); return ScheduledTask.CancelledState.CANCELLED_BY_CALLER;
            });
        }
        void run() { action.accept(task); }
    }
    @FunctionalInterface private interface Call { Object apply(String method, Object[] args); }
    private static <T> T proxy(Class<T> type, Call call) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (self, method, args) -> call.apply(method.getName(), args)));
    }
}
