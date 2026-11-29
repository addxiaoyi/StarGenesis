package dev.stargenesis.paper.arena;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.ArenaRulesetWorkspace;
import dev.stargenesis.paper.runtime.PersistentWorker;
import dev.stargenesis.sim.ArenaAction;
import dev.stargenesis.sim.ArenaConfig;
import dev.stargenesis.sim.ArenaInput;
import dev.stargenesis.sim.ArenaMatchWorld;
import dev.stargenesis.sim.ArenaMatchReplayVerifier;
import dev.stargenesis.paper.arena.ArenaMatchPersistence.MatchSession;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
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

class ArenaCommandAuthorizationTest {
    @TempDir Path directory;
    private static final UUID ALICE = new UUID(0, 9401), BOB = new UUID(0, 9402),
            CAROL = new UUID(0, 9403), DAVE = new UUID(0, 9404), OBSERVER = new UUID(0, 9490);
    private static final List<UUID> PLAYERS = List.of(ALICE, BOB, CAROL, DAVE);
    private static final Map<UUID, String> TEAMS = Map.of(ALICE, "cedar", BOB, "cedar", CAROL, "ember", DAVE, "ember");

    @Test void queuedPruneCannotDeleteHistoryAfterManagementPermissionIsWithdrawn() throws Exception {
        try (var f = new Fixture(directory)) {
            var session = f.seed(true); byte[] before = Files.readAllBytes(f.file(session)); f.alice.manage = true;
            try (var gate = f.block()) { f.command(ALICE, "prune", session.replay().matchId()); f.alice.manage = false; }
            f.finish(); assertTrue(Files.exists(f.file(session)), "Revoked manager deleted Arena history");
            assertArrayEquals(before, Files.readAllBytes(f.file(session)));
        }
    }

    @Test void queuedActionCannotPersistAfterBasePermissionIsWithdrawn() throws Exception {
        try (var f = new Fixture(directory)) {
            var session = f.seed(false); byte[] before = Files.readAllBytes(f.file(session));
            try (var gate = f.block()) { f.command(ALICE, "pass"); f.alice.allowed = false; }
            f.finish(); assertArrayEquals(before, Files.readAllBytes(f.file(session))); assertTrue(f.alice.messages.isEmpty());
        }
    }

    @Test void dashboardStopsSendingLinesWhenPermissionIsWithdrawn() throws Exception {
        try (var f = new Fixture(directory)) {
            f.seed(false); f.alice.onSend = () -> f.alice.allowed = false;
            f.command(ALICE, "dashboard"); f.finish(); assertEquals(1, f.alice.messages.size());
        }
    }

    @Test void joinRestoreCannotRevealSavedMatchesWithoutBasePermission() throws Exception {
        try (var f = new Fixture(directory)) {
            f.seed(false); f.alice.allowed = false;
            f.onRegion(ALICE, () -> f.controller.onJoin(new PlayerJoinEvent(f.alice.player, Component.empty())));
            f.finish(); assertTrue(f.alice.messages.isEmpty());
        }
    }

    @Test void queuedAcceptCannotPersistRosterAfterPermissionIsWithdrawn() throws Exception {
        try (var f = new Fixture(directory)) {
            f.invitations.invite(ALICE, BOB, "cedar");
            try (var gate = f.block()) { f.command(BOB, "accept"); f.bob.allowed = false; }
            f.finish(); assertTrue(f.persistence.loadTeamRoster().isEmpty()); assertTrue(f.bob.messages.isEmpty());
        }
    }

    @Test void startMustReadPlayerPermissionsOnlyOnTheOriginalEntityRegion() throws Exception {
        try (var f = new Fixture(directory)) {
            f.teams(); f.command(ALICE, "start", f.ruleset.metadata().id().value(), "1.0.0", "42"); f.finish();
            assertEquals(1, f.persistence.catalog().size());
        }
    }

    @Test void inviteMustReadPlayerNamesOnlyOnTheirOwningEntityRegion() throws Exception {
        try (var f = new Fixture(directory)) {
            f.command(ALICE, "invite", "Bob", "cedar"); f.finish();
            assertTrue(f.bob.messages.getFirst().contains("邀请"));
        }
    }

    @Test void queuedInviteCannotCreateAnInvitationAfterPermissionIsWithdrawn() throws Exception {
        try (var f = new Fixture(directory)) {
            try (var gate = f.block()) { f.command(ALICE, "invite", "Bob", "cedar"); f.globals(); f.alice.allowed = false; }
            f.finish(); assertThrows(IllegalStateException.class, () -> f.invitations.accept(BOB, (a, b, team) -> { }));
            assertTrue(f.bob.messages.isEmpty());
        }
    }

    @Test void fourPlayersCanInviteStartSubmitWithdrawObserveFinishAndReplayThroughCommands() throws Exception {
        try (var f = new Fixture(directory)) {
            f.command(ALICE, "invite", "Bob", "cedar"); f.finish(); f.command(BOB, "accept"); f.finish();
            f.command(CAROL, "invite", "Dave", "ember"); f.finish(); f.command(DAVE, "accept"); f.finish();
            assertEquals(TEAMS, f.persistence.loadTeamRoster()); f.start();
            var initial = f.persistence.catalog().getFirst(); String id = initial.replay().matchId();
            assertTrue(PLAYERS.stream().allMatch(p -> f.actors.get(p).messages.stream().anyMatch(s -> s.contains("Arena match started"))));
            f.command(OBSERVER, "watch", id); f.finish(); assertEquals(List.of(OBSERVER), f.saved(initial).spectators());
            f.command(OBSERVER, "pass"); f.finish(); assertTrue(f.saved(initial).pending().isEmpty());
            f.alice.messages.clear(); f.command(ALICE, "claim", "1", "0", "1"); f.finish();
            assertTrue(f.alice.messages.getFirst().contains("动作已封存"));
            assertEquals(Set.of(ALICE), f.saved(initial).pending().keySet());
            f.command(ALICE, "withdraw"); f.finish(); assertTrue(f.saved(initial).pending().isEmpty());
            for (UUID player : PLAYERS) { f.command(player, "pass"); f.finish(); }
            assertEquals(1, f.saved(initial).replay().frames().size()); assertTrue(f.saved(initial).pending().isEmpty());
            f.command(OBSERVER, "unwatch"); f.finish(); assertTrue(f.saved(initial).spectators().isEmpty());
            for (UUID player : PLAYERS) { f.command(player, "pass"); f.finish(); }
            var terminal = f.saved(initial); assertEquals(2, terminal.replay().frames().size());
            assertTrue(ArenaMatchReplayVerifier.verify(terminal.replay()).passed());
            f.alice.messages.clear(); f.command(ALICE, "replay"); f.finish();
            assertTrue(f.alice.messages.getFirst().contains("Arena replay verified"));
            f.command(ALICE, "leave"); f.finish(); assertFalse(f.persistence.loadTeamRoster().containsKey(ALICE));
            f.alice.manage = true; f.command(ALICE, "prune", id); f.finish(); assertTrue(f.persistence.catalog().isEmpty());
        }
    }

    @Test void managementIsRequiredForPruningWhileOrdinaryCommandsKeepOnlyBasePermission() throws Exception {
        try (var f = new Fixture(directory)) {
            var history = f.seed(true); f.command(ALICE, "prune", history.replay().matchId()); f.finish();
            assertTrue(Files.exists(f.file(history))); assertTrue(f.alice.messages.getFirst().contains("permission denied"));
            f.alice.messages.clear(); f.alice.manage = true;
            try (var gate = f.block()) { f.command(ALICE, "dashboard"); f.alice.manage = false; }
            f.finish(); assertEquals(4, f.alice.messages.size());
            f.alice.manage = true; f.command(ALICE, "prune", history.replay().matchId()); f.finish();
            assertFalse(Files.exists(f.file(history)));
        }
    }

    @Test void deniedAdmissionAndWrongRegionCannotScheduleMatchWork() throws Exception {
        try (var f = new Fixture(directory)) {
            var session = f.seed(false); byte[] before = Files.readAllBytes(f.file(session));
            assertTrue(f.controller.handle(f.alice.player, new String[]{"match", "pass"}));
            f.alice.allowed = false; f.command(ALICE, "pass"); f.finish();
            assertEquals(0, f.scheduled.get()); assertEquals(1, f.alice.messages.size());
            assertArrayEquals(before, Files.readAllBytes(f.file(session)));
        }
    }

    @Test void matchHelpChecksBasePermissionBeforeEveryLineWithoutQueuingServiceWork() throws Exception {
        try (var f = new Fixture(directory)) {
            f.alice.onSend = () -> f.alice.allowed = false; f.command(ALICE); f.finish();
            assertEquals(1, f.alice.messages.size()); assertEquals(0, f.scheduled.get());
        }
    }

    @Test void disabledOfflineReplacementAndChangedServerCannotAuthorizePendingActions() throws Exception {
        for (String context : List.of("disabled", "offline", "replacement", "server")) {
            try (var f = new Fixture(directory.resolve(context))) {
                var session = f.seed(false); byte[] before = Files.readAllBytes(f.file(session));
                f.command(ALICE, "pass"); var check = f.next();
                switch (context) {
                    case "disabled" -> f.enabled = false;
                    case "offline" -> f.alice.online = false;
                    case "replacement" -> f.alice.player = f.alice.newPlayer();
                    case "server" -> f.sameServer = false;
                }
                f.fire(check); f.finish(); assertArrayEquals(before, Files.readAllBytes(f.file(session)));
                assertTrue(f.alice.messages.isEmpty());
            }
        }
    }

    @Test void reconnectRetiresQueuedActionsEvenWhenThePlayerObjectIsReused() throws Exception {
        try (var f = new Fixture(directory)) {
            var session = f.seed(false); byte[] before = Files.readAllBytes(f.file(session));
            try (var gate = f.block()) { f.command(ALICE, "pass"); f.reconnect(ALICE); }
            f.finish(); assertArrayEquals(before, Files.readAllBytes(f.file(session)));
            f.command(ALICE, "pass"); f.finish(); assertEquals(Set.of(ALICE), f.saved(session).pending().keySet());
        }
    }

    @Test void joinRestoreRechecksPermissionAfterAdmissionAndStillRestoresOnAValidReconnect() throws Exception {
        try (var f = new Fixture(directory)) {
            f.seed(false); f.reconnect(ALICE); var check = f.next(); f.alice.allowed = false;
            f.fire(check); f.finish(); assertTrue(f.alice.messages.isEmpty());
            f.alice.allowed = true; f.reconnect(ALICE); f.finish();
            assertTrue(f.alice.messages.getFirst().contains("已恢复 Arena match"));
        }
    }

    @Test void schedulerFaultsWrongRegionAndRetirementCannotAuthorizeAnAction() throws Exception {
        for (String mode : List.of("null", "throw", "linkage", "retired", "wrong-thread", "grant-retired")) {
            try (var f = new Fixture(directory.resolve(mode))) {
                var session = f.seed(false); byte[] before = Files.readAllBytes(f.file(session)); f.mode = mode;
                f.command(ALICE, "pass"); f.finish(); assertArrayEquals(before, Files.readAllBytes(f.file(session)));
            }
        }
    }

    @Test void permissionQueryFailureRejectsTheRequestWithoutExposingDetails() throws Exception {
        try (var f = new Fixture(directory)) {
            var session = f.seed(false); byte[] before = Files.readAllBytes(f.file(session));
            f.command(ALICE, "pass"); var check = f.next(); f.alice.failPermission = true; f.fire(check); f.finish();
            assertArrayEquals(before, Files.readAllBytes(f.file(session))); assertTrue(f.alice.messages.isEmpty());
        }
    }

    @Test void timedOutPermissionWaitRejectsLateAndDuplicateCallbacks() throws Exception {
        try (var f = new Fixture(directory, Duration.ofMillis(40))) {
            var session = f.seed(false); byte[] before = Files.readAllBytes(f.file(session));
            f.command(ALICE, "pass"); var check = f.next(); f.idle();
            assertTrue(check.cancels.get() > 0); f.fire(check); f.fire(check); f.finish();
            assertArrayEquals(before, Files.readAllBytes(f.file(session))); assertEquals(1, f.alice.messages.size());
            assertTrue(f.alice.messages.getFirst().contains("尚未执行"));
        }
    }

    @Test void queueAndGlobalWaitUseTheOriginalCommandDeadline() throws Exception {
        for (String command : List.of("pass", "start", "invite")) {
            try (var f = new Fixture(directory.resolve(command))) {
                var session = f.seed(false); byte[] before = Files.readAllBytes(f.file(session));
                try (var gate = f.block()) {
                    if (command.equals("invite")) f.command(ALICE, command, "Bob", "cedar"); else f.command(ALICE, command);
                    f.clock.set(Duration.ofSeconds(30).toNanos()); f.globals();
                }
                f.finish(); assertArrayEquals(before, Files.readAllBytes(f.file(session))); assertEquals(1, f.scheduled.get());
                assertTrue(f.alice.messages.getFirst().contains("尚未执行"));
            }
        }
    }

    @Test void repeatedPermissionAndReplyCallbacksCannotSubmitAnActionTwice() throws Exception {
        try (var f = new Fixture(directory)) {
            var session = f.seed(false); f.command(ALICE, "pass"); var check = f.next();
            f.fire(check); f.fire(check); f.idle(); var response = f.next();
            f.fire(response); var messages = List.copyOf(f.alice.messages); f.fire(response); f.fire(check);
            assertEquals(messages, f.alice.messages); assertEquals(1, messages.size());
            assertEquals(Set.of(ALICE), f.saved(session).pending().keySet());
        }
    }

    @Test void revokedRetiredOrFailedReplyCannotUndoOrRepeatACommittedAction() throws Exception {
        for (String mode : List.of("revoked", "retired", "failure")) {
            try (var f = new Fixture(directory.resolve(mode))) {
                var session = f.seed(false); f.command(ALICE, "pass"); f.fire(f.next()); f.idle();
                var response = f.next(); byte[] committed = Files.readAllBytes(f.file(session));
                switch (mode) {
                    case "revoked" -> f.alice.allowed = false;
                    case "retired" -> response.retire.run();
                    case "failure" -> f.alice.failSend = true;
                }
                f.fire(response); f.fire(response); f.finish();
                assertTrue(f.alice.messages.isEmpty()); assertArrayEquals(committed, Files.readAllBytes(f.file(session)));
                assertEquals(Set.of(ALICE), f.saved(session).pending().keySet());
            }
        }
    }

    @Test void closeCancelsWaitingAuthorizationAndReleasesTheDirectoryBeforeLateCallbacks() throws Exception {
        try (var f = new Fixture(directory)) {
            var session = f.seed(false); byte[] before = Files.readAllBytes(f.file(session));
            f.command(ALICE, "pass"); var check = f.next(); f.controller.close();
            assertTrue(f.controller.isStopped()); f.fire(check); f.fire(check);
            assertArrayEquals(before, Files.readAllBytes(f.file(session))); assertTrue(f.alice.messages.isEmpty());
            try (var next = PersistentWorker.commands("arena-reopen", f.matchDirectory, 1)) { assertFalse(next.isShutdown()); }
            f.command(ALICE, "pass"); assertArrayEquals(before, Files.readAllBytes(f.file(session)));
        }
    }

    @Test void fullQueueRejectsNewWorkAndReconnectRetiresAllOldRequests() throws Exception {
        try (var f = new Fixture(directory)) {
            var session = f.seed(false); byte[] before = Files.readAllBytes(f.file(session));
            try (var gate = f.block()) {
                for (int i = 0; i < 129; i++) f.command(ALICE, "pass");
                f.fire(f.next()); assertEquals(1, f.alice.messages.size());
                assertTrue(f.alice.messages.getFirst().contains("队列已满")); f.reconnect(ALICE);
            }
            f.finish(); assertArrayEquals(before, Files.readAllBytes(f.file(session)));
            f.command(ALICE, "pass"); f.finish(); assertEquals(Set.of(ALICE), f.saved(session).pending().keySet());
        }
    }

    @Test void inviteRechecksBothConnectionsAfterThePermissionWait() throws Exception {
        try (var f = new Fixture(directory)) {
            f.command(ALICE, "invite", "Bob", "cedar"); f.globals(); var check = f.next(); f.reconnect(BOB);
            f.fire(check); f.finish();
            assertThrows(IllegalStateException.class, () -> f.invitations.accept(BOB, (a, b, team) -> { }));
            assertTrue(f.bob.messages.isEmpty());
        }
    }

    @Test void inviterDisconnectDuringAcceptAuthorizationCancelsTheInvitationBeforeRosterWrite() throws Exception {
        try (var f = new Fixture(directory)) {
            f.invitations.invite(ALICE, BOB, "cedar"); f.command(BOB, "accept"); var check = f.next();
            f.reconnect(ALICE); f.fire(check); f.finish(); assertTrue(f.persistence.loadTeamRoster().isEmpty());
        }
    }

    @Test void invitationNotificationRequiresOriginalConnectionCurrentPermissionAndSingleDelivery() throws Exception {
        for (String mode : List.of("revoked", "reconnect", "retired", "failure", "duplicate")) {
            try (var f = new Fixture(directory.resolve(mode))) {
                f.command(ALICE, "invite", "Bob", "cedar"); f.globals(); f.fire(f.next()); f.idle();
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

    @Test void delayedStartCannotReuseAReconnectedParticipantsOldOnlineSnapshot() throws Exception {
        try (var f = new Fixture(directory)) {
            f.teams();
            try (var gate = f.block()) {
                f.command(ALICE, "start", f.ruleset.metadata().id().value(), "1.0.0", "42"); f.globals(); f.reconnect(BOB);
            }
            f.finish(); assertTrue(f.persistence.catalog().isEmpty()); f.start(); assertEquals(1, f.persistence.catalog().size());
        }
    }

    @Test void duplicateGlobalStartAndNotificationFailureCannotReplayOrUndoTheCommittedMatch() throws Exception {
        for (boolean failNotification : List.of(false, true)) {
            try (var f = new Fixture(directory.resolve(Boolean.toString(failNotification)))) {
                f.teams(); f.alice.messages.clear();
                f.command(ALICE, "start", f.ruleset.metadata().id().value(), "1.0.0", "42");
                var start = f.global.remove(); f.global.add(start); f.global.add(start); f.globals();
                if (failNotification) f.globalFailure = true;
                f.finish(); assertEquals(1, f.persistence.catalog().size());
                assertTrue(f.alice.messages.stream().anyMatch(s -> s.contains("Arena match 已创建")));
            }
        }
    }

    @Test void globalScheduleFailureLeavesNoInvitationOrMatchAndReportsRetry() throws Exception {
        try (var f = new Fixture(directory)) {
            f.globalFailure = true; f.command(ALICE, "invite", "Bob", "cedar"); f.command(ALICE, "start"); f.finish();
            assertTrue(f.persistence.catalog().isEmpty()); assertTrue(f.persistence.loadTeamRoster().isEmpty());
            assertEquals(2, f.alice.messages.size()); assertTrue(f.alice.messages.stream().allMatch(s -> s.contains("未能调度")));
        }
    }

    @Test void rosterWriteFailureKeepsTheInvitationRetryableAndExplicitRetryCommitsOnce() throws Exception {
        try (var f = new Fixture(directory)) {
            f.command(ALICE, "invite", "Bob", "cedar"); f.finish(); f.bob.messages.clear();
            Path temporary = f.matchDirectory.resolve("teams.json.tmp"); Files.createDirectory(temporary);
            f.command(BOB, "accept"); f.finish(); assertTrue(f.persistence.loadTeamRoster().isEmpty());
            assertEquals(1, f.bob.messages.size()); assertTrue(f.bob.messages.getFirst().contains("存档未能读写"));
            assertFalse(f.bob.messages.getFirst().contains(directory.toString())); Files.delete(temporary);
            f.command(BOB, "accept"); f.finish(); assertEquals(Map.of(ALICE, "cedar", BOB, "cedar"), f.persistence.loadTeamRoster());
            f.command(BOB, "accept"); f.finish(); assertEquals(2, f.persistence.loadTeamRoster().size());
        }
    }

    @Test void failedFinalActionWritePreservesThreePendingActionsAndRetryCommitsExactlyOneRound() throws Exception {
        try (var f = new Fixture(directory)) {
            var session = f.seed(false);
            for (UUID player : PLAYERS.subList(0, 3)) { f.command(player, "pass"); f.finish(); }
            byte[] before = Files.readAllBytes(f.file(session));
            Path temporary = f.file(session).resolveSibling(f.file(session).getFileName() + ".tmp"); Files.createDirectory(temporary);
            f.command(DAVE, "pass"); f.finish(); assertArrayEquals(before, Files.readAllBytes(f.file(session)));
            assertEquals(3, f.saved(session).pending().size()); Files.delete(temporary);
            f.command(DAVE, "pass"); f.finish();
            assertTrue(f.saved(session).pending().isEmpty()); assertEquals(1, f.saved(session).replay().frames().size());
            assertTrue(ArenaMatchReplayVerifier.verify(f.saved(session).replay()).passed());
        }
    }

    @Test void malformedClaimPreservesMatchAndReturnsBoundedPlainText() throws Exception {
        try (var f = new Fixture(directory)) {
            var session = f.seed(false); byte[] before = Files.readAllBytes(f.file(session));
            f.command(ALICE, "claim", "§\n" + "x".repeat(600), "0", "1"); f.finish();
            String line = f.alice.messages.getFirst(); assertFalse(line.contains("§")); assertFalse(line.contains("\n"));
            assertTrue(line.codePointCount(0, line.length()) <= 512); assertArrayEquals(before, Files.readAllBytes(f.file(session)));
        }
    }

    @Test void permissionWithdrawalAfterServiceEntryDoesNotRollBackTheCommittedAction() throws Exception {
        try (var f = new Fixture(directory)) {
            var session = f.seed(false);
            synchronized (f.persistence) {
                f.command(ALICE, "pass"); f.fire(f.next()); f.awaitStorageLock(); f.alice.allowed = false;
            }
            f.finish(); assertEquals(Set.of(ALICE), f.saved(session).pending().keySet()); assertTrue(f.alice.messages.isEmpty());
        }
    }

    @Test void queuedArgumentsAreCopiedBeforeReturningToTheCaller() throws Exception {
        try (var f = new Fixture(directory)) {
            var session = f.seed(false); String[] request = {"match", "pass"};
            try (var gate = f.block()) {
                f.onRegion(ALICE, () -> assertTrue(f.controller.handle(f.alice.player, request))); request[1] = "withdraw";
            }
            f.finish(); assertEquals(Set.of(ALICE), f.saved(session).pending().keySet());
        }
    }

    @Test void withdrawnObserverPermissionCannotPersistAQueuedWatch() throws Exception {
        try (var f = new Fixture(directory)) {
            var session = f.seed(false); byte[] before = Files.readAllBytes(f.file(session));
            try (var gate = f.block()) { f.command(OBSERVER, "watch", session.replay().matchId()); f.actors.get(OBSERVER).allowed = false; }
            f.finish(); assertArrayEquals(before, Files.readAllBytes(f.file(session))); assertTrue(f.actors.get(OBSERVER).messages.isEmpty());
        }
    }

    @Test void invalidInviteInputsNeverScheduleGlobalLookupAndSelfInviteDoesNotCreateAnInvitation() throws Exception {
        try (var f = new Fixture(directory)) {
            f.command(ALICE, "invite"); f.command(ALICE, "invite", "Bob", "INVALID");
            assertTrue(f.global.isEmpty()); assertTrue(f.pending.isEmpty());
            f.command(ALICE, "invite", "Alice", "cedar"); f.finish();
            assertThrows(IllegalStateException.class, () -> f.invitations.accept(ALICE, (a, b, team) -> { }));
            assertTrue(f.persistence.loadTeamRoster().isEmpty());
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Path root, matchDirectory;
        final AtomicReference<Thread> regionThread = new AtomicReference<>();
        final AtomicReference<Thread> workerThread = new AtomicReference<>();
        final AtomicLong clock = new AtomicLong();
        final AtomicInteger scheduled = new AtomicInteger();
        final ExecutorService region = Executors.newSingleThreadExecutor(r -> {
            var thread = new Thread(r, "arena-test-region"); thread.setDaemon(true); regionThread.set(thread); return thread;
        });
        final ThreadLocal<UUID> regionOwner = new ThreadLocal<>();
        final ThreadLocal<Boolean> globalThread = ThreadLocal.withInitial(() -> false);
        final Map<UUID, Actor> actors = new LinkedHashMap<>();
        final BlockingQueue<Callback> pending = new LinkedBlockingQueue<>();
        final Queue<Runnable> global = new ConcurrentLinkedQueue<>();
        final PersistentWorker worker;
        final ArenaRulesetStore store;
        final ArenaRuleset ruleset;
        final ArenaMatchPersistence persistence;
        final ArenaInvitations invitations = new ArenaInvitations();
        final ArenaController controller;
        final Plugin plugin;
        final Actor alice, bob;
        volatile boolean enabled = true, sameServer = true, globalFailure;
        volatile String mode = "normal";

        Fixture(Path root) throws Exception { this(root, Duration.ofSeconds(3)); }
        @SuppressWarnings("unchecked") Fixture(Path root, Duration permissionWait) throws Exception {
            this.root = root; matchDirectory = root.resolve("matches");
            var logger = Logger.getAnonymousLogger(); logger.setLevel(Level.OFF);
            for (int i = 0; i < PLAYERS.size(); i++) actors.put(PLAYERS.get(i), new Actor(PLAYERS.get(i), List.of("Alice", "Bob", "Carol", "Dave").get(i)));
            actors.put(OBSERVER, new Actor(OBSERVER, "Observer")); alice = actors.get(ALICE); bob = actors.get(BOB);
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
            store = new ArenaRulesetStore(root.resolve("rulesets"));
            var draft = store.create(ALICE, new DesignId("test:short_arena"));
            var workspace = new ArenaRulesetWorkspace(draft); workspace.resize(4, 4); workspace.duration(2);
            workspace.publicRead(true); workspace.allowClone(true);
            ruleset = store.saveDraft(ALICE, workspace.current(), draft.metadata().hash());
            store.submitForReview(ALICE, ruleset.metadata().id(), ruleset.metadata().hash());
            store.approveReview(OBSERVER, ruleset.metadata().id(), ruleset.metadata().version());
            worker = PersistentWorker.commands("arena-test-worker", matchDirectory, 128);
            persistence = new ArenaMatchPersistence(matchDirectory);
            controller = new ArenaController(plugin, store, worker, persistence, invitations,
                    permissionWait, Duration.ofSeconds(30), clock::get);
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
                    if (method.equals("getUniqueId")) return id;
                    assertEquals(id, regionOwner.get(), "Player API " + method + " must run on its owning region");
                    assertSame(regionThread.get(), Thread.currentThread());
                    return switch (method) {
                        case "getName" -> name;
                        case "isOnline" -> online;
                        case "hasPermission" -> {
                            if (failPermission) throw new IllegalStateException("private permission failure");
                            yield switch ((String) args[0]) {
                                case "stargenesis.arena" -> allowed;
                                case "stargenesis.arena.manage" -> manage;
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
        Path file(MatchSession session) { return matchDirectory.resolve(session.replay().matchId() + ".match.json"); }
        MatchSession saved(MatchSession session) throws Exception { return persistence.load(session.replay().matchId()).orElseThrow(); }
        MatchSession seed(boolean terminal) throws Exception {
            return work(() -> {
                try (var world = new ArenaMatchWorld(UUID.randomUUID(), 42, new ArenaConfig(4, 4, 2, ruleset.unitBudget()),
                        ruleset.metadata().id().value(), ruleset.metadata().version(), ruleset.metadata().hash(), TEAMS)) {
                    if (terminal) for (int tick = 0; tick < 2; tick++)
                        world.step(new ArenaInput(tick, PLAYERS.stream().map(ArenaAction::pass).toList()));
                    var session = MatchSession.initial(world.replay()); persistence.save(session); return session;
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
        void command(UUID owner, String... args) {
            var request = new String[args.length + 1]; request[0] = "match"; System.arraycopy(args, 0, request, 1, args.length);
            onRegion(owner, () -> assertTrue(controller.handle(actors.get(owner).player, request)));
        }
        void teams() throws Exception {
            invitations.invite(ALICE, BOB, "cedar"); command(BOB, "accept"); finish();
            invitations.invite(CAROL, DAVE, "ember"); command(DAVE, "accept"); finish();
            assertEquals(TEAMS, persistence.loadTeamRoster());
        }
        void start() throws Exception { command(ALICE, "start", ruleset.metadata().id().value(), "1.0.0", "42"); finish(); }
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
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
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
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (self, method, args) -> {
            if (method.getDeclaringClass() == Object.class) return switch (method.getName()) {
                case "equals" -> self == args[0]; case "hashCode" -> System.identityHashCode(self); case "toString" -> type.getSimpleName();
                default -> throw new AssertionError(method);
            };
            return call.apply(method.getName(), args);
        }));
    }
}
