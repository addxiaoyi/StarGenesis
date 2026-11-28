package dev.stargenesis.paper;

import dev.stargenesis.api.sim.SimulationBudget;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.DesignCodec;
import net.kyori.adventure.text.Component;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.persistence.PersistentDataContainer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class PlayerMenuRequestsTest {
    @TempDir Path directory;
    private final Thread ownerThread = Thread.currentThread();
    private final PlayerMenuRequests menus = new PlayerMenuRequests();
    private Inventory inventory = inventory();
    private final Player player = player(new UUID(0, 411));

    @Test void olderCompletionCannotConsumeNewerRequest() {
        var older = menus.begin(player);
        var newer = menus.begin(player);
        assertFalse(menus.current(player, older));
        assertFalse(menus.take(player, older));
        assertTrue(menus.current(player, newer));
        assertTrue(menus.take(player, newer));
        assertFalse(menus.take(player, newer));
        assertFalse(menus.take(player, older));
    }

    @Test void newerCompletionDoesNotReviveOlderRequest() {
        var older = menus.begin(player);
        var newer = menus.begin(player);
        assertTrue(menus.take(player, newer));
        assertFalse(menus.take(player, older));
    }

    @Test void closingAndReopeningSameInventoryStillCancelsRequest() {
        var request = menus.begin(player);
        menus.onClose(new InventoryCloseEvent(player.getOpenInventory()));
        assertFalse(menus.take(player, request));
        assertTrue(menus.take(player, menus.begin(player)));
    }

    @Test void originChangeRejectsAndConsumesTheRequestEvenWithoutCloseEvent() {
        Inventory original = inventory;
        var request = menus.begin(player);
        inventory = inventory();
        assertFalse(menus.current(player, request));
        assertFalse(menus.take(player, request));
        inventory = original;
        assertFalse(menus.current(player, request));
    }

    @Test void otherPlayerCannotConsumeOrCancelRequest() {
        var request = menus.begin(player);
        Player other = player(new UUID(0, 412));
        menus.cancel(other);
        assertFalse(menus.take(other, request));
        assertTrue(menus.take(player, request));
    }

    @Test void oldConnectionQuitAndCloseCannotCancelNewConnectionWithSameUuid() {
        var old = menus.begin(player);
        Player replacement = player(player.getUniqueId());
        var current = menus.begin(replacement);
        menus.onQuit(new PlayerQuitEvent(player, Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED));
        menus.onClose(new InventoryCloseEvent(player.getOpenInventory()));
        assertFalse(menus.take(player, old));
        assertFalse(menus.take(player, current));
        assertTrue(menus.take(replacement, current));
    }

    @Test void quittingCancelsCurrentConnection() {
        var request = menus.begin(player);
        menus.onQuit(new PlayerQuitEvent(player, Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED));
        assertFalse(menus.take(player, request));
    }

    @Test void shutdownClearsPendingAndRejectsNewRequests() {
        var request = menus.begin(player);
        menus.close(); menus.close();
        assertFalse(menus.current(player, request));
        assertFalse(menus.take(player, request));
        assertNull(menus.begin(player));
        assertFalse(menus.take(player, null));
    }

    @Test void independentPlayersKeepIndependentIntents() {
        Player other = player(new UUID(0, 412));
        var first = menus.begin(player);
        var second = menus.begin(other);
        assertTrue(menus.take(player, first));
        assertTrue(menus.take(other, second));
    }

    @Test void everyPersonalDomainSupersedesEveryOtherDomainInEitherCompletionOrder() throws Exception {
        try (var fixture = new Stores()) {
            for (Domain older : fixture.domains) for (Domain newer : fixture.domains) {
                var first = older.begin.apply(player);
                var second = newer.begin.apply(player);
                assertNotNull(first); assertNotNull(second);
                assertFalse(older.take.test(player, first));
                assertTrue(newer.take.test(player, second));
                first = older.begin.apply(player); second = newer.begin.apply(player);
                assertTrue(newer.take.test(player, second));
                assertFalse(older.take.test(player, first));
            }
        }
    }

    @Test void sharedAndPersonalRequestsSupersedeEachOther() throws Exception {
        try (var fixture = new Stores()) {
            for (Domain domain : fixture.domains) {
                var shared = menus.begin(player);
                var personal = domain.begin.apply(player);
                assertFalse(menus.take(player, shared));
                assertTrue(domain.take.test(player, personal));
                personal = domain.begin.apply(player);
                shared = menus.begin(player);
                assertFalse(domain.take.test(player, personal));
                assertTrue(menus.take(player, shared));
            }
        }
    }

    @Test void storeReconnectRetiresOldIntentAndOldDisconnectPreservesNewIntent() throws Exception {
        try (var fixture = new Stores()) {
            var old = fixture.program.beginView(player);
            Player replacement = player(player.getUniqueId());
            fixture.program.connected(replacement);
            assertFalse(menus.current(player, old));
            assertNull(fixture.program.beginView(player));
            var current = fixture.program.beginView(replacement);
            fixture.program.disconnected(player);
            assertFalse(fixture.program.takeView(player, current));
            assertTrue(fixture.program.takeView(replacement, current));
            fixture.program.disconnected(replacement);
            assertNull(fixture.program.beginView(replacement));
        }
    }

    @Test void debugReadAndLaboratoryCreationCanConsumeOneRequestAcrossBothStores() throws Exception {
        try (var fixture = new Stores()) {
            var request = fixture.program.beginView(player);
            fixture.program.saved(player, (program, failure) -> {
                assertNull(failure); assertNotNull(program);
                assertTrue(fixture.program.currentView(player, request));
                fixture.lab.debug(player, program, (session, problem) -> {
                    assertNull(problem); assertNotNull(session);
                    assertTrue(fixture.lab.takeView(player, request));
                });
            });
            fixture.callback(); fixture.callback();
            assertFalse(fixture.program.currentView(player, request));
        }
    }

    @Test void newerOpenBetweenDebugStagesRejectsLateDebuggerAndRetainsNewIntent() throws Exception {
        try (var fixture = new Stores()) {
            var request = fixture.program.beginView(player);
            fixture.program.saved(player, (program, failure) -> {
                assertNull(failure); assertTrue(fixture.program.currentView(player, request));
                fixture.lab.debug(player, program, (session, problem) -> {
                    assertNull(problem); assertNotNull(session);
                    assertFalse(fixture.lab.takeView(player, request));
                });
            });
            fixture.callback();
            var newer = fixture.blueprint.beginView(player);
            fixture.callback();
            assertTrue(fixture.blueprint.takeView(player, newer));
        }
    }

    private record Domain(Function<Player, PlayerMenuRequests.Request> begin,
                          BiPredicate<Player, PlayerMenuRequests.Request> take) { }

    private final class Stores implements AutoCloseable {
        final LinkedBlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
        final ProgramPlayerStore program;
        final BlueprintPlayerStore blueprint;
        final LaboratoryPlayerStore lab;
        final EcologyPlayerStore ecology;
        final ProtocolPlayerStore protocol;
        final ArenaPlayerStore arena;
        final List<Domain> domains;

        Stores() throws Exception {
            var files = new PlayerStateFileStore(directory);
            var codec = new DesignCodec();
            var editor = dev.stargenesis.design.ProgramEditorSession.create(player.getUniqueId());
            editor.preview();
            files.save(player.getUniqueId(), "program", Map.of("program-saved-v1", editor.save(codec).getBytes(StandardCharsets.UTF_8)));
            program = new ProgramPlayerStore("test", files, (p, work, retired) -> callbacks.add(work), (m, f) -> fail(m, f), System::nanoTime, menus);
            blueprint = new BlueprintPlayerStore("test", files, (p, work, retired) -> callbacks.add(work), (m, f) -> fail(m, f), System::nanoTime, menus);
            lab = new LaboratoryPlayerStore("test", SimulationBudget.defaults(), 100, files,
                    (p, work, retired) -> callbacks.add(work), (m, f) -> fail(m, f), System::nanoTime, menus);
            ecology = new EcologyPlayerStore("test", files, (p, work, retired) -> callbacks.add(work), (m, f) -> fail(m, f), System::nanoTime, menus);
            protocol = new ProtocolPlayerStore(new NamespacedKey("test", "protocol-chips-v1"), new NamespacedKey("test", "protocol-inbox-v1"), files,
                    (p, work, retired) -> callbacks.add(work), (m, f) -> fail(m, f), System::nanoTime, System::currentTimeMillis, menus);
            ArenaRuleset starter;
            try (var input = getClass().getResourceAsStream("/examples/arena_ruleset-v2.json")) {
                starter = (ArenaRuleset) codec.load(new String(java.util.Objects.requireNonNull(input).readAllBytes(), StandardCharsets.UTF_8));
            }
            var releases = new PublishedDesignStore(directory.resolve("published-designs"), codec);
            arena = new ArenaPlayerStore("test", files, releases, new ArenaReviewQueue(directory, codec, releases), starter,
                    (p, work, retired) -> callbacks.add(work), (m, f) -> fail(m, f), System::nanoTime, menus);
            program.connected(player); blueprint.connected(player); lab.connected(player);
            ecology.connected(player); protocol.connected(player); arena.connected(player);
            domains = List.of(new Domain(program::beginView, program::takeView), new Domain(blueprint::beginView, blueprint::takeView),
                    new Domain(lab::beginView, lab::takeView), new Domain(ecology::beginView, ecology::takeView),
                    new Domain(protocol::beginView, protocol::takeView), new Domain(arena::beginView, arena::takeView));
        }

        void callback() throws Exception {
            Runnable work = callbacks.poll(5, TimeUnit.SECONDS); assertNotNull(work); work.run();
        }

        @Override public void close() {
            assertTrue(program.close()); assertTrue(blueprint.close()); assertTrue(lab.close());
            assertTrue(ecology.close()); assertTrue(protocol.close()); assertTrue(arena.close());
        }
    }

    private Inventory inventory() {
        return (Inventory) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Inventory.class},
                (proxy, method, args) -> { throw new AssertionError(method); });
    }

    private Player player(UUID id) {
        var pdc = (PersistentDataContainer) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{PersistentDataContainer.class},
                (proxy, method, args) -> { assertSame(ownerThread, Thread.currentThread()); return null; });
        return (Player) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Player.class}, (proxy, method, args) -> {
            assertSame(ownerThread, Thread.currentThread(), "Bukkit access escaped owner thread");
            return switch (method.getName()) {
                case "getUniqueId" -> id;
                case "getPersistentDataContainer" -> pdc;
                case "getOpenInventory" -> Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{InventoryView.class}, (view, call, values) -> {
                    assertSame(ownerThread, Thread.currentThread());
                    return switch (call.getName()) {
                        case "getTopInventory" -> inventory;
                        case "getPlayer" -> proxy;
                        default -> throw new AssertionError(call);
                    };
                });
                default -> throw new AssertionError(method);
            };
        });
    }
}
