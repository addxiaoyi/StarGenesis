package dev.stargenesis.paper;

import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import static dev.stargenesis.paper.GenesisCommandsTest.proxy;
import static org.junit.jupiter.api.Assertions.*;

class GenesisPlayerNamesTest {
    @Test void startupOnlyReadsNamesInTheScheduledPlayerRegion() {
        var f = new Fixture(); var alice = f.actor("Alice"); var bob = f.actor("Bob");
        f.cache.start(); assertEquals(0, alice.nameReads + bob.nameReads);
        f.drain(); assertEquals(List.of("Alice", "Bob"), f.snapshot(alice));
        assertEquals(1, alice.nameReads); assertEquals(1, bob.nameReads);
    }
    @Test void joinsAreCopiedAndCompletionDoesNotReadOtherPlayersNames() {
        var f = new Fixture(); var alice = f.actor("Alice"); var bob = f.actor("Bob");
        f.join(alice); f.join(bob); bob.name = "NewName";
        assertEquals(List.of("Alice", "Bob"), f.snapshot(alice)); assertEquals(1, bob.nameReads);
    }
    @Test void hiddenPlayersAreExcludedAndCanBecomeVisibleAgain() {
        var f = new Fixture(); var alice = f.actor("Alice"); var bob = f.actor("Bob");
        f.join(alice); f.join(bob); alice.hidden.add(bob.player);
        assertEquals(List.of("Alice"), f.snapshot(alice)); alice.hidden.clear();
        assertEquals(List.of("Alice", "Bob"), f.snapshot(alice));
    }
    @Test void disconnectedNamesAreNotSuggestedEvenBeforeQuitDelivery() {
        var f = new Fixture(); var alice = f.actor("Alice"); var bob = f.actor("Bob");
        f.join(alice); f.join(bob); f.online.remove(bob.id);
        assertEquals(List.of("Alice"), f.snapshot(alice));
    }
    @Test void oldConnectionQuitCannotRemoveItsReplacement() {
        var f = new Fixture(); var alice = f.actor("Alice"); var old = f.actor("Bob");
        f.join(alice); f.join(old); var replacement = f.actor(old.id, "Bobby"); f.join(replacement); f.quit(old);
        assertEquals(List.of("Alice", "Bobby"), f.snapshot(alice));
    }
    @Test void replacedConnectionStartupCallbackCannotPublishStaleName() {
        var f = new Fixture(); var alice = f.actor("Alice"); var old = f.actor("Bob");
        f.cache.start(); var replacement = f.actor(old.id, "Bobby"); f.join(replacement); f.drain();
        assertEquals(List.of("Alice", "Bobby"), f.snapshot(alice)); assertEquals(0, old.nameReads);
    }
    @Test void wrongRegionJoinDoesNotReadNameAndWrongRegionViewerGetsNothing() {
        var f = new Fixture(); var alice = f.actor("Alice");
        f.cache.onJoin(new PlayerJoinEvent(alice.player, Component.empty())); assertEquals(0, alice.nameReads);
        f.join(alice); assertTrue(f.cache.snapshot(alice.player).isEmpty());
    }
    @Test void disableOrServerChangePreventsCaptureAndSnapshot() {
        var f = new Fixture(); var alice = f.actor("Alice"); f.enabled = false; f.join(alice);
        assertEquals(0, alice.nameReads); assertTrue(f.snapshot(alice).isEmpty());
        f.enabled = true; f.join(alice); f.sameServer = false; assertTrue(f.snapshot(alice).isEmpty());
    }
    @Test void invalidNamesAreRejectedAndOrdinaryMinecraftNamesAreKept() {
        var f = new Fixture(); var viewer = f.actor("Valid_123"); f.join(viewer);
        for (String name : new String[]{"bad\nname", "§aName", "a".repeat(17), "", null}) f.join(f.actor(name));
        assertEquals(List.of("Valid_123"), f.snapshot(viewer));
    }
    @Test void nameReadFailureDoesNotStopOtherCaptures() {
        var f = new Fixture(); var alice = f.actor("Alice"); var bob = f.actor("Bob"); bob.failName = true;
        f.cache.start(); assertDoesNotThrow(f::drain); assertEquals(List.of("Alice"), f.snapshot(alice));
    }
    @Test void permissionContextLossDuringVisibilityCheckDiscardsSnapshot() {
        var f = new Fixture(); var alice = f.actor("Alice"); f.join(alice); alice.afterSee = () -> f.online.remove(alice.id);
        assertTrue(f.snapshot(alice).isEmpty());
    }
    @Test void visibilityFailureReturnsNoPartialList() {
        var f = new Fixture(); var alice = f.actor("Alice"); f.join(alice); alice.failSee = true;
        assertTrue(assertDoesNotThrow(() -> f.snapshot(alice)).isEmpty());
    }
    @Test void nullSchedulerResultCannotPublishThroughLateCallback() {
        var f = new Fixture(); var alice = f.actor("Alice"); alice.scheduleMode = "null";
        f.cache.start(); f.drain(); assertTrue(f.snapshot(alice).isEmpty()); assertEquals(0, alice.nameReads);
    }
    @Test void throwingSchedulerCannotPublishThroughLateCallback() {
        var f = new Fixture(); var alice = f.actor("Alice"); alice.scheduleMode = "throw";
        assertDoesNotThrow(f.cache::start); f.drain(); assertTrue(f.snapshot(alice).isEmpty());
    }
    @Test void retiredTaskCannotPublishThroughLateCallback() {
        var f = new Fixture(); var alice = f.actor("Alice"); f.cache.start();
        f.queued.getFirst().retired.run(); f.drain(); assertTrue(f.snapshot(alice).isEmpty());
    }
    @Test void startupCallbackRunsAtMostOnce() {
        var f = new Fixture(); var alice = f.actor("Alice"); f.cache.start();
        f.drain(); alice.name = "Changed"; f.drain();
        assertEquals(List.of("Alice"), f.snapshot(alice)); assertEquals(1, alice.nameReads);
    }
    @Test void repeatedStartRegistersAndSchedulesOnlyOnce() {
        var f = new Fixture(); f.actor("Alice"); f.cache.start(); f.cache.start();
        assertEquals(1, f.registrations); assertEquals(1, f.queued.size());
    }
    @Test void closeCancelsQueuedTasksAndRejectsLateCallbacksAndJoins() {
        var f = new Fixture(); var alice = f.actor("Alice"); f.cache.start(); f.cache.close();
        assertEquals(1, f.queued.getFirst().cancels); f.drain(); f.join(alice); f.cache.start(); f.cache.close();
        assertEquals(0, alice.nameReads); assertTrue(f.snapshot(alice).isEmpty()); assertEquals(1, f.registrations);
    }
    @Test void failedCancellationCanRetryWithoutReopeningTheCache() {
        var f = new Fixture(); var alice = f.actor("Alice"); f.cache.start();
        var task = f.queued.getFirst(); task.cancelFailure = true;
        assertThrows(IllegalStateException.class, f.cache::close); f.drain(); assertEquals(0, alice.nameReads);
        task.cancelFailure = false; assertDoesNotThrow(f.cache::close); assertEquals(2, task.cancels);
    }
    @Test void closeBeforeSchedulerReturnsStillCancelsItsHandle() {
        var f = new Fixture(); var alice = f.actor("Alice");
        alice.afterSchedule = () -> assertThrows(IllegalStateException.class, f.cache::close);
        f.cache.start(); assertEquals(1, f.queued.getFirst().cancels);
        f.drain(); assertEquals(0, alice.nameReads); assertDoesNotThrow(f.cache::close);
    }
    @Test void retirementBeforeSchedulerReturnsCannotPublishItsLateCallback() {
        var f = new Fixture(); var alice = f.actor("Alice"); alice.afterSchedule = () -> f.queued.getFirst().retired.run();
        f.cache.start(); f.drain(); assertEquals(0, alice.nameReads); assertEquals(1, f.queued.getFirst().cancels);
        assertDoesNotThrow(f.cache::close);
    }
    @Test void closeDuringVisibilityCheckDiscardsResult() {
        var f = new Fixture(); var alice = f.actor("Alice"); f.join(alice); alice.afterSee = f.cache::close;
        assertTrue(f.snapshot(alice).isEmpty());
    }
    @Test void boundedCacheDoesNotGrowBeyondCapacityAndCanReuseQuitSlots() {
        var f = new Fixture(); var viewer = f.actor("Viewer"); f.join(viewer);
        for (int i = 1; i < GenesisPlayerNames.MAX_NAMES; i++) f.join(f.actor("Player" + i));
        var extra = f.actor("Extra"); f.join(extra); assertEquals(GenesisPlayerNames.MAX_NAMES, f.snapshot(viewer).size());
        assertFalse(f.snapshot(viewer).contains("Extra"));
        f.quit(f.actors.get(1)); f.join(extra); assertTrue(f.snapshot(viewer).contains("Extra"));
        assertEquals(GenesisPlayerNames.MAX_NAMES, f.snapshot(viewer).size());
    }
    @Test void startupSchedulingIsBounded() {
        var f = new Fixture(); for (int i = 0; i < GenesisPlayerNames.MAX_NAMES + 5; i++) f.actor("P" + i);
        f.cache.start(); assertEquals(GenesisPlayerNames.MAX_NAMES, f.queued.size()); f.cache.close();
        assertTrue(f.queued.stream().allMatch(task -> task.cancels == 1));
    }

    static final class Fixture {
        final Map<UUID, Player> online = new HashMap<>();
        final List<Actor> actors = new ArrayList<>();
        final List<Task> queued = new ArrayList<>();
        final Server server;
        final Plugin plugin;
        final GenesisPlayerNames cache;
        Player owner;
        boolean enabled = true, sameServer = true;
        int registrations;
        Fixture() {
            var manager = proxy(PluginManager.class, (m, a) -> {
                assertEquals("registerEvents", m); registrations++; return null;
            });
            server = proxy(Server.class, (m, a) -> switch (m) {
                case "getPluginManager" -> manager;
                case "getOnlinePlayers" -> List.copyOf(online.values());
                case "getPlayer" -> online.get(a[0]);
                case "isOwnedByCurrentRegion" -> owner == a[0];
                default -> throw new AssertionError(m);
            });
            plugin = proxy(Plugin.class, (m, a) -> switch (m) {
                case "getServer" -> sameServer ? server : null;
                case "isEnabled" -> enabled;
                default -> throw new AssertionError(m);
            });
            cache = new GenesisPlayerNames(plugin);
        }
        Actor actor(String name) { return actor(new UUID(0, actors.size() + 1), name); }
        Actor actor(UUID id, String name) { var actor = new Actor(this, id, name); actors.add(actor); online.put(id, actor.player); return actor; }
        void region(Actor actor, Runnable body) { var old = owner; owner = actor.player; try { body.run(); } finally { owner = old; } }
        void join(Actor actor) { region(actor, () -> cache.onJoin(new PlayerJoinEvent(actor.player, Component.empty()))); }
        void quit(Actor actor) {
            online.remove(actor.id, actor.player);
            region(actor, () -> cache.onQuit(new PlayerQuitEvent(actor.player, Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED)));
        }
        void drain() { for (Task task : List.copyOf(queued)) region(task.actor, () -> task.callback.accept(task.task)); }
        List<String> snapshot(Actor viewer) {
            var result = new ArrayList<String>(); region(viewer, () -> result.addAll(cache.snapshot(viewer.player))); return result;
        }
    }
    static final class Actor {
        final UUID id;
        Player player;
        final Set<Player> hidden = new HashSet<>();
        String name, scheduleMode = "normal";
        int nameReads;
        boolean failName, failSee;
        Runnable afterSee = () -> { }, afterSchedule = () -> { };
        @SuppressWarnings("unchecked") Actor(Fixture f, UUID id, String name) {
            this.id = id; this.name = name;
            var scheduler = proxy(EntityScheduler.class, (m, a) -> {
                assertEquals("run", m); var task = new Task(this, (Consumer<ScheduledTask>) a[1], (Runnable) a[2]); f.queued.add(task);
                afterSchedule.run();
                if (scheduleMode.equals("throw")) throw new IllegalStateException("scheduler");
                return scheduleMode.equals("null") ? null : task.task;
            });
            player = proxy(Player.class, (m, a) -> {
                if (m.equals("getScheduler")) return scheduler;
                assertSame(player, f.owner, "player reads require owning region");
                return switch (m) {
                    case "getUniqueId" -> id;
                    case "getServer" -> f.server;
                    case "isOnline" -> f.online.get(id) == player;
                    case "getName" -> { nameReads++; if (failName) throw new IllegalStateException("name"); yield this.name; }
                    case "canSee" -> { if (failSee) throw new IllegalStateException("visibility"); afterSee.run(); yield !hidden.contains(a[0]); }
                    default -> throw new AssertionError(m);
                };
            });
        }
    }
    static final class Task {
        final Actor actor;
        final Consumer<ScheduledTask> callback;
        final Runnable retired;
        final ScheduledTask task;
        int cancels;
        boolean cancelFailure;
        Task(Actor actor, Consumer<ScheduledTask> callback, Runnable retired) {
            this.actor = actor; this.callback = callback; this.retired = retired;
            task = proxy(ScheduledTask.class, (m, a) -> {
                assertEquals("cancel", m); cancels++; if (cancelFailure) throw new IllegalStateException("cancel");
                return null;
            });
        }
    }
}
