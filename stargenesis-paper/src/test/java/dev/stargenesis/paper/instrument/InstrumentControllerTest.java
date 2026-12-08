package dev.stargenesis.paper.instrument;

import io.papermc.paper.plugin.configuration.PluginMeta;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.*;

class InstrumentControllerTest {
    private static final UUID PLAYER_ID = new UUID(0, 701);

    @Test void everyOperationUsesOnlyTheCurrentPlayerAndOwnUuid() {
        var fixture = new Fixture();
        fixture.handle("open");
        fixture.handle("play");
        fixture.handle("play", "track_1:lead.part-2");
        fixture.handle("playing");
        fixture.handle("pause");
        fixture.handle("seek", "0");
        fixture.handle("seek", "9999");
        fixture.handle("stop");
        assertEquals(List.of(
                new Call("open", fixture.player, null, "", 0),
                new Call("play", fixture.player, null, "", 0),
                new Call("play", fixture.player, null, "track_1:lead.part-2", 0),
                new Call("playing", null, PLAYER_ID, "", 0),
                new Call("pause", null, PLAYER_ID, "", 0),
                new Call("seek", null, PLAYER_ID, "", 0),
                new Call("seek", null, PLAYER_ID, "", 9999),
                new Call("stop", null, PLAYER_ID, "", 0)), fixture.api.calls);
        assertEquals(8, fixture.messages.size());
        assertTrue(fixture.messages.get(1).contains("REQUESTED"));
        assertTrue(fixture.messages.get(1).contains("尚未确认开始"));
        assertTrue(fixture.messages.get(3).contains("playing=true"));
        assertTrue(fixture.messages.get(6).contains("zeroBasedMeasure=9999"));
        assertTrue(fixture.messages.getLast().contains("仍可能随后开始"));
    }

    @Test void statusChecksTheWholeContractWithoutCallingTheApi() {
        var fixture = new Fixture();
        fixture.handle("STATUS");
        assertTrue(fixture.api.calls.isEmpty());
        assertEquals(1, fixture.messages.size());
        assertTrue(fixture.messages.getFirst().contains(QlInstrumentsBridge.VERSION));
        assertTrue(fixture.messages.getFirst().contains("尚未表示实服验收完成"));
        assertTrue(fixture.serviceLookups > 0);
    }

    @Test void commandArgumentsAreCapturedBeforeAccessCallbacks() {
        for (String hook : List.of("afterPlayerLookup", "duringPermission", "duringProviderPermission")) {
            var fixture = new Fixture();
            String[] args = {"play", "track_1"};
            Runnable rewrite = () -> {
                args[0] = "seek";
                args[1] = "9999";
            };
            switch (hook) {
                case "afterPlayerLookup" -> fixture.afterPlayerLookup = rewrite;
                case "duringPermission" -> fixture.duringPermission = rewrite;
                case "duringProviderPermission" -> fixture.duringProviderPermission = rewrite;
                default -> throw new AssertionError(hook);
            }
            assertTrue(fixture.controller.handle(fixture.player, args), hook);
            assertArrayEquals(new String[]{"seek", "9999"}, args, hook);
            assertEquals(List.of(new Call("play", fixture.player, null, "track_1", 0)), fixture.api.calls, hook);
            assertEquals(1, fixture.messages.size(), hook);
            assertTrue(fixture.messages.getFirst().contains("REQUESTED"), hook);
        }
    }

    @Test void invalidArgumentsNeverLookUpServicesOrEchoUntrustedInput() {
        for (String[] args : List.of(new String[]{}, new String[]{"scores"}, new String[]{"edit", "secret"},
                new String[]{"open", "someone"}, new String[]{"play", "<click:run_command:'/op'>"},
                new String[]{"play", "x".repeat(65)}, new String[]{"play", "part", "someone"},
                new String[]{"seek"}, new String[]{"seek", "-1"}, new String[]{"seek", "10000"},
                new String[]{"seek", "1.0"}, new String[]{"seek", " 1"}, new String[]{"seek", "１"},
                new String[]{null}, new String[]{"play", ""}, new String[]{" "})) {
            var fixture = new Fixture();
            fixture.controller.handle(fixture.player, args);
            assertEquals(0, fixture.pluginLookups, java.util.Arrays.toString(args));
            assertEquals(0, fixture.serviceLookups, java.util.Arrays.toString(args));
            assertTrue(fixture.api.calls.isEmpty());
            assertEquals(2, fixture.messages.size());
            assertTrue(fixture.messages.getFirst().startsWith("/genesis instrument"));
            assertFalse(fixture.messages.getFirst().contains("secret"));
            assertFalse(fixture.messages.getFirst().contains("<click"));
        }
        var fixture = new Fixture();
        fixture.controller.handle(fixture.player, null);
        assertEquals(0, fixture.pluginLookups);
        assertEquals(2, fixture.messages.size());
    }

    @Test void invalidConnectionAndRegionCannotReachPermissionsOrProviders() {
        for (String defect : List.of("region", "offline", "reconnect", "server", "host")) {
            var fixture = new Fixture();
            switch (defect) {
                case "region" -> fixture.owned = false;
                case "offline" -> fixture.online = false;
                case "reconnect" -> fixture.current = fixture.player();
                case "server" -> fixture.playerServer = null;
                case "host" -> fixture.hostEnabled = false;
                default -> throw new AssertionError(defect);
            }
            fixture.handle("play");
            assertEquals(0, fixture.permissions, defect);
            assertEquals(0, fixture.pluginLookups, defect);
            assertTrue(fixture.api.calls.isEmpty(), defect);
            assertTrue(fixture.messages.isEmpty(), defect);
        }
    }

    @Test void permissionDenialDoesNotAccessProviders() {
        var fixture = new Fixture();
        fixture.allowed = false;
        fixture.handle("play");
        assertEquals(1, fixture.permissions);
        assertEquals(0, fixture.providerPermissions);
        assertEquals(0, fixture.pluginLookups);
        assertTrue(fixture.api.calls.isEmpty());
        assertEquals(1, fixture.messages.size());
        assertTrue(fixture.messages.getFirst().contains(InstrumentAccess.PERMISSION));
    }

    @Test void providerPermissionDenialBlocksEveryOperationAndCompletionWithoutProviderAccess() {
        for (String action : List.of("status", "open", "play", "playing", "pause", "seek", "stop")) {
            var fixture = new Fixture();
            fixture.providerAllowed = false;
            if (action.equals("seek")) fixture.handle(action, "0");
            else fixture.handle(action);
            assertTrue(fixture.controller.complete(fixture.player, new String[]{""}).isEmpty(), action);
            assertTrue(fixture.allowed, action);
            assertEquals(4, fixture.permissions, action);
            assertEquals(2, fixture.providerPermissions, action);
            assertEquals(0, fixture.pluginLookups, action);
            assertEquals(0, fixture.serviceLookups, action);
            assertTrue(fixture.api.calls.isEmpty(), action);
            assertEquals(1, fixture.messages.size(), action);
            assertTrue(fixture.messages.getFirst().contains(InstrumentAccess.PERMISSION), action);
            assertTrue(fixture.messages.getFirst().contains(InstrumentAccess.PROVIDER_PERMISSION), action);
        }
    }

    @Test void permissionFailuresAreIsolatedWithoutProviderAccess() {
        var fixture = new Fixture();
        fixture.duringPermission = () -> { throw new IllegalStateException("private permission data"); };
        assertDoesNotThrow(() -> fixture.handle("play"));
        assertEquals(0, fixture.pluginLookups);
        assertTrue(fixture.messages.isEmpty());
    }

    @Test void providerPermissionFailuresAreIsolatedWithoutProviderAccessOrCompletion() {
        for (boolean linkage : List.of(false, true)) {
            var fixture = new Fixture();
            fixture.duringProviderPermission = () -> {
                if (linkage) throw new NoSuchMethodError("private provider permission data");
                throw new IllegalStateException("private provider permission data");
            };
            assertDoesNotThrow(() -> fixture.handle("play"));
            assertTrue(fixture.controller.complete(fixture.player, new String[]{""}).isEmpty());
            assertEquals(4, fixture.permissions);
            assertEquals(2, fixture.providerPermissions);
            assertEquals(0, fixture.pluginLookups);
            assertEquals(0, fixture.serviceLookups);
            assertTrue(fixture.api.calls.isEmpty());
            assertTrue(fixture.messages.isEmpty());
        }
    }

    @Test void consoleOnlyReceivesThePlayerRequirementAfterPermissionChecks() {
        var fixture = new Fixture();
        var console = proxy(CommandSender.class, (method, arguments) -> switch (method) {
            case "hasPermission" -> {
                if (InstrumentAccess.PROVIDER_PERMISSION.equals(arguments[0])) yield fixture.providerAllowed;
                assertEquals(InstrumentAccess.PERMISSION, arguments[0]);
                yield fixture.allowed;
            }
            case "sendMessage" -> { fixture.messages.add((String) arguments[0]); yield null; }
            default -> throw new AssertionError(method);
        });
        fixture.controller.handle(console, new String[]{"play"});
        assertTrue(fixture.messages.getFirst().contains("当前在线玩家"));
        fixture.providerAllowed = false;
        fixture.controller.handle(console, new String[]{"status"});
        assertEquals(1, fixture.messages.size());
        fixture.providerAllowed = true;
        fixture.allowed = false;
        fixture.controller.handle(console, new String[]{"status"});
        assertEquals(1, fixture.messages.size());
        assertEquals(0, fixture.pluginLookups);
        assertEquals(0, fixture.serviceLookups);
    }

    @Test void providerMustBeTheAuditedEnabledPluginOnTheSameServer() {
        for (String defect : List.of("absent", "version", "disabled", "server", "name", "owner", "type", "provider", "missing")) {
            var fixture = new Fixture();
            switch (defect) {
                case "absent" -> fixture.installed = null;
                case "version" -> fixture.version = "0.2.0-rc.4";
                case "disabled" -> fixture.providerEnabled = false;
                case "server" -> fixture.providerServer = null;
                case "name" -> fixture.providerName = "Impostor";
                case "owner" -> fixture.registration = fixture.registration(fixture.apiType, fixture.provider, fixture.host);
                case "type" -> fixture.registration = fixture.registration(Object.class, fixture.provider, fixture.providerPlugin);
                case "provider" -> fixture.registration = fixture.registration(fixture.apiType, new Object(), fixture.providerPlugin);
                case "missing" -> fixture.registration = null;
                default -> throw new AssertionError(defect);
            }
            fixture.handle("play");
            assertTrue(fixture.api.calls.isEmpty(), defect);
            assertEquals(1, fixture.messages.size(), defect);
            assertFalse(fixture.messages.getFirst().contains("REQUESTED"), defect);
        }
    }

    @Test void absenceAndServiceReplacementAreRediscoveredOnTheNextCommand() {
        var fixture = new Fixture();
        fixture.installed = null;
        fixture.handle("play");
        assertTrue(fixture.api.calls.isEmpty());
        fixture.installed = fixture.providerPlugin;
        fixture.registration = fixture.registration(fixture.apiType, fixture.provider, fixture.providerPlugin);
        fixture.handle("play");
        assertEquals(1, fixture.api.calls.size());
        assertTrue(fixture.messages.getLast().contains("REQUESTED"));
    }

    @Test void theWholeExactPublicFinalInstanceContractIsRequiredEvenForStatus() {
        for (Object api : List.of(new MissingApi(), new WrongReturnApi(), new StaticApi(), new InheritedApi(), new NonFinalApi(), new PrivateApi())) {
            var fixture = new Fixture(api.getClass(), api);
            fixture.handle("status");
            assertEquals(1, fixture.messages.size(), api.getClass().getSimpleName());
            assertFalse(fixture.messages.getFirst().contains("API可用"), api.getClass().getSimpleName());
        }
        var fixture = new Fixture();
        var unavailable = new InstrumentController(fixture.host,
                new QlInstrumentsBridge(fixture.host, "dev.stargenesis.notavailable.InstrumentsApi"));
        unavailable.handle(fixture.player, new String[]{"status"});
        assertEquals(1, fixture.messages.size());
        assertFalse(fixture.messages.getFirst().contains("API可用"));
    }

    @Test void anApiDelegatedToTheParentLoaderDoesNotBelongToTheInstalledPlugin() {
        var fixture = new Fixture(FakeApi.class, new FakeApi(), new ClassLoader(FakeApi.class.getClassLoader()) { });
        fixture.handle("play");
        assertTrue(fixture.api.calls.isEmpty());
        assertEquals(0, fixture.serviceLookups);
        assertEquals(1, fixture.messages.size());
        assertFalse(fixture.messages.getFirst().contains("REQUESTED"));
    }

    @Test void contextChangesDuringPluginLookupPreventEveryApiOperationAndReply() {
        for (String change : List.of("permission", "offline", "region", "reconnect", "server", "host", "close")) {
            var fixture = new Fixture();
            fixture.duringPluginLookup = () -> fixture.change(change);
            fixture.handle("play");
            assertTrue(fixture.api.calls.isEmpty(), change);
            assertTrue(fixture.messages.isEmpty(), change);
        }
    }

    @Test void serviceReplacementDuringLookupCannotReachTheOldProvider() {
        var fixture = new Fixture();
        fixture.duringServiceLookup = () -> fixture.registration = fixture.registration(fixture.apiType, fixture.provider, fixture.providerPlugin);
        fixture.handle("play");
        assertTrue(fixture.api.calls.isEmpty());
        assertEquals(1, fixture.messages.size());
    }

    @Test void contextChangesDuringServiceLookupPreventTheApiAndReply() {
        var fixture = new Fixture();
        fixture.duringServiceLookup = () -> fixture.allowed = false;
        fixture.handle("play");
        assertTrue(fixture.api.calls.isEmpty());
        assertTrue(fixture.messages.isEmpty());
    }

    @Test void providerPermissionRevocationDuringDiscoveryPreventsEveryOperationAndReply() {
        for (String lookup : List.of("plugin", "service")) {
            for (String action : List.of("status", "open", "play", "playing", "pause", "seek", "stop")) {
                var fixture = new Fixture();
                Runnable revoke = () -> fixture.providerAllowed = false;
                if (lookup.equals("plugin")) fixture.duringPluginLookup = revoke;
                else fixture.duringServiceLookup = revoke;
                if (action.equals("seek")) fixture.handle(action, "0");
                else fixture.handle(action);
                assertTrue(fixture.allowed, lookup + ":" + action);
                assertTrue(fixture.providerPermissions > 1, lookup + ":" + action);
                assertTrue(fixture.api.calls.isEmpty(), lookup + ":" + action);
                assertTrue(fixture.messages.isEmpty(), lookup + ":" + action);
            }
        }
    }

    @Test void providerChangesInTheFinalPermissionCheckCannotReachTheOldProvider() {
        var baseline = new Fixture();
        var finalPermission = new AtomicInteger();
        baseline.api.duringCall = () -> finalPermission.set(baseline.permissions);
        baseline.handle("play");
        assertEquals(1, baseline.api.calls.size());
        assertTrue(finalPermission.get() > 0);
        for (String change : List.of("registration", "removed", "disabled", "version", "server")) {
            var fixture = new Fixture();
            var changes = new AtomicInteger();
            fixture.duringPermission = () -> {
                if (fixture.permissions != finalPermission.get()) return;
                changes.incrementAndGet();
                switch (change) {
                    case "registration" -> fixture.registration = fixture.registration(fixture.apiType, fixture.provider, fixture.providerPlugin);
                    case "removed" -> fixture.installed = null;
                    case "disabled" -> fixture.providerEnabled = false;
                    case "version" -> fixture.version = "2.0.0";
                    case "server" -> fixture.providerServer = null;
                    default -> throw new AssertionError(change);
                }
            };
            fixture.handle("play");
            assertEquals(1, changes.get(), change);
            assertTrue(fixture.api.calls.isEmpty(), change);
            assertEquals(1, fixture.messages.size(), change);
            assertFalse(fixture.messages.getFirst().contains("REQUESTED"), change);
        }
    }

    @Test void contextChangesDuringTheFinalProviderLookupPreventTheApiAndReplyWithoutAnotherPermissionCallback() {
        var baseline = new Fixture();
        var finalLookup = new AtomicInteger();
        var finalPermission = new AtomicInteger();
        baseline.api.duringCall = () -> {
            finalLookup.set(baseline.pluginLookups);
            finalPermission.set(baseline.permissions);
        };
        baseline.handle("play");
        assertEquals(1, baseline.api.calls.size());
        assertTrue(finalLookup.get() > 0);
        for (String change : List.of("offline", "region", "reconnect", "server", "host", "close")) {
            var fixture = new Fixture();
            var changes = new AtomicInteger();
            fixture.duringPluginLookup = () -> {
                if (fixture.pluginLookups != finalLookup.get()) return;
                changes.incrementAndGet();
                fixture.change(change);
            };
            fixture.handle("play");
            assertEquals(1, changes.get(), change);
            assertEquals(finalPermission.get(), fixture.permissions, change);
            assertTrue(fixture.api.calls.isEmpty(), change);
            assertTrue(fixture.messages.isEmpty(), change);
        }
    }

    @Test void contextChangesDuringTheFinalServiceLookupPreventTheApiAndReplyWithoutAnotherPermissionCallback() {
        var baseline = new Fixture();
        var finalLookup = new AtomicInteger();
        var finalPermission = new AtomicInteger();
        baseline.api.duringCall = () -> {
            finalLookup.set(baseline.serviceLookups);
            finalPermission.set(baseline.permissions);
        };
        baseline.handle("play");
        assertEquals(1, baseline.api.calls.size());
        assertTrue(finalLookup.get() > 0);
        for (String change : List.of("offline", "region", "reconnect", "server", "host", "close")) {
            var fixture = new Fixture();
            var changes = new AtomicInteger();
            fixture.duringServiceLookup = () -> {
                if (fixture.serviceLookups != finalLookup.get()) return;
                changes.incrementAndGet();
                fixture.change(change);
            };
            fixture.handle("play");
            assertEquals(1, changes.get(), change);
            assertEquals(finalPermission.get(), fixture.permissions, change);
            assertTrue(fixture.api.calls.isEmpty(), change);
            assertTrue(fixture.messages.isEmpty(), change);
        }
    }

    @Test void contextChangesDuringEachApiOperationSuppressSuccessAndDoNotReplayTheEffect() {
        for (String action : List.of("open", "play", "playing", "pause", "seek", "stop")) {
            for (String change : List.of("permission", "offline", "region", "reconnect", "server", "host", "close")) {
                var fixture = new Fixture();
                fixture.api.duringCall = () -> fixture.change(change);
                if (action.equals("seek")) fixture.handle(action, "12");
                else fixture.handle(action);
                assertEquals(1, fixture.api.calls.size(), action + ":" + change);
                assertTrue(fixture.messages.isEmpty(), action + ":" + change);
            }
        }
    }

    @Test void providerPermissionRevocationDuringEachApiOperationSuppressesSuccessWithoutRetry() {
        for (String action : List.of("open", "play", "playing", "pause", "seek", "stop")) {
            var fixture = new Fixture();
            fixture.api.duringCall = () -> fixture.providerAllowed = false;
            if (action.equals("seek")) fixture.handle(action, "0");
            else fixture.handle(action);
            assertTrue(fixture.allowed, action);
            assertEquals(1, fixture.api.calls.size(), action);
            assertTrue(fixture.messages.isEmpty(), action);
        }
    }

    @Test void temporaryProviderPermissionLossOrFailureAfterTheApiPermanentlyCancelsTheInvocationWithoutRetry() {
        for (String failure : List.of("denied", "runtime", "linkage")) {
            var fixture = new Fixture();
            var checks = new AtomicInteger();
            var permissionsAtCall = new AtomicInteger();
            fixture.api.duringCall = () -> {
                permissionsAtCall.set(fixture.permissions);
                fixture.duringProviderPermission = () -> {
                    if (checks.incrementAndGet() != 1) return;
                    if (failure.equals("runtime")) throw new IllegalStateException("temporary provider permission failure");
                    if (failure.equals("linkage")) throw new NoSuchMethodError("temporary provider permission failure");
                    fixture.providerAllowed = false;
                };
                fixture.afterProviderPermission = () -> fixture.providerAllowed = true;
            };
            fixture.handle("play");
            assertTrue(fixture.allowed, failure);
            assertTrue(fixture.providerAllowed, failure);
            assertEquals(1, fixture.api.calls.size(), failure);
            assertEquals(1, checks.get(), failure);
            assertEquals(permissionsAtCall.get() + 2, fixture.permissions, failure);
            assertTrue(fixture.messages.isEmpty(), failure);
        }
    }

    @Test void temporaryPermissionRevocationAfterTheApiPermanentlyCancelsTheInvocationWithoutRetry() {
        var fixture = new Fixture();
        var checks = new AtomicInteger();
        fixture.api.duringCall = () -> {
            fixture.duringPermission = () -> fixture.allowed = checks.incrementAndGet() != 1;
            fixture.afterPermission = () -> fixture.allowed = true;
        };
        fixture.handle("play");
        assertEquals(1, fixture.api.calls.size());
        assertEquals(1, checks.get());
        assertTrue(fixture.allowed);
        assertTrue(fixture.messages.isEmpty());
    }

    @Test void temporaryPermissionCheckFailureAfterTheApiPermanentlyCancelsTheInvocationWithoutRetry() {
        var fixture = new Fixture();
        var checks = new AtomicInteger();
        fixture.api.duringCall = () -> fixture.duringPermission = () -> {
            if (checks.incrementAndGet() == 1) throw new IllegalStateException("temporary authorization failure");
        };
        fixture.handle("play");
        assertEquals(1, fixture.api.calls.size());
        assertEquals(1, checks.get());
        assertTrue(fixture.messages.isEmpty());
    }

    @Test void aRestoredOriginalConnectionAfterTheApiCannotReviveTheInvocationOrRetryTheEffect() {
        var fixture = new Fixture();
        var changes = new AtomicInteger();
        fixture.api.duringCall = () -> {
            fixture.current = fixture.player();
            fixture.afterPlayerLookup = () -> {
                changes.incrementAndGet();
                fixture.current = fixture.player;
            };
        };
        fixture.handle("play");
        assertEquals(1, fixture.api.calls.size());
        assertEquals(1, changes.get());
        assertSame(fixture.player, fixture.current);
        assertTrue(fixture.messages.isEmpty());
    }

    @Test void providerChangesDuringTheApiRejectSuccessWithoutReplayingTheEffect() {
        for (String change : List.of("registration", "removed", "disabled", "version", "server")) {
            var fixture = new Fixture();
            fixture.api.duringCall = () -> {
                switch (change) {
                    case "registration" -> fixture.registration = fixture.registration(fixture.apiType, fixture.provider, fixture.providerPlugin);
                    case "removed" -> fixture.installed = null;
                    case "disabled" -> fixture.providerEnabled = false;
                    case "version" -> fixture.version = "2.0.0";
                    case "server" -> fixture.providerServer = null;
                    default -> throw new AssertionError(change);
                }
            };
            fixture.handle("play");
            assertEquals(1, fixture.api.calls.size(), change);
            assertEquals(1, fixture.messages.size(), change);
            assertFalse(fixture.messages.getFirst().contains("REQUESTED"), change);
        }
    }

    @Test void providerRuntimeAndLinkageFailuresAreIsolatedWithoutMessageLeakage() {
        for (boolean linkage : List.of(false, true)) {
            var fixture = new Fixture();
            fixture.api.duringCall = () -> {
                if (linkage) throw new NoSuchMethodError("private upstream data");
                throw new IllegalArgumentException("private upstream data");
            };
            assertDoesNotThrow(() -> fixture.handle("play"));
            assertEquals(1, fixture.api.calls.size());
            assertEquals(1, fixture.messages.size());
            assertFalse(fixture.messages.getFirst().contains("private upstream data"));
            assertTrue(fixture.messages.getFirst().length() < 160);
        }
    }

    @Test void aReentrantCommandCannotStartAnotherOperationOrCompletion() {
        var fixture = new Fixture();
        fixture.api.duringCall = () -> {
            fixture.controller.handle(fixture.player, new String[]{"play"});
            assertTrue(fixture.controller.complete(fixture.player, new String[]{""}).isEmpty());
        };
        fixture.handle("play");
        assertEquals(1, fixture.api.calls.size());
        assertEquals(1, fixture.messages.size());
    }

    @Test void directBridgeReentryIsRejectedAndBridgeCloseIsPermanent() {
        var fixture = new Fixture();
        var bridge = new QlInstrumentsBridge(fixture.host, FakeApi.class.getName());
        fixture.api.duringCall = () -> assertThrows(IllegalStateException.class,
                () -> bridge.execute(QlInstrumentsBridge.Operation.PLAY, fixture.player, PLAYER_ID, "", 0, () -> { }, () -> { }));
        bridge.execute(QlInstrumentsBridge.Operation.PLAY, fixture.player, PLAYER_ID, "", 0, () -> { }, () -> { });
        assertEquals(1, fixture.api.calls.size());
        int lookups = fixture.pluginLookups;
        bridge.close();
        assertThrows(IllegalStateException.class,
                () -> bridge.execute(QlInstrumentsBridge.Operation.STATUS, fixture.player, PLAYER_ID, "", 0, () -> { }, () -> { }));
        assertEquals(lookups, fixture.pluginLookups);
    }

    @Test void independentRegionThreadsCanUseTheSameControllerAndBridgeConcurrently() throws InterruptedException {
        var fixture = new Fixture();
        UUID secondId = new UUID(0, 702);
        Player secondPlayer = fixture.player(secondId);
        fixture.additionalPlayers.put(secondId, secondPlayer);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var completed = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var failure = new AtomicReference<Throwable>();
        fixture.api.duringCall = () -> {
            if (calls.incrementAndGet() == 1) {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("First invocation was not released");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }
        };
        Thread first = new Thread(() -> {
            try { fixture.controller.handle(fixture.player, new String[]{"play"}); }
            catch (Throwable thrown) { failure.compareAndSet(null, thrown); }
        }, "instrument-test-first-region");
        Thread second = new Thread(() -> {
            try { fixture.controller.handle(secondPlayer, new String[]{"pause"}); }
            catch (Throwable thrown) { failure.compareAndSet(null, thrown); }
            finally { completed.countDown(); }
        }, "instrument-test-second-region");
        first.setDaemon(true);
        second.setDaemon(true);
        first.start();
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            second.start();
            assertTrue(completed.await(5, TimeUnit.SECONDS));
            assertEquals(2, calls.get());
            assertTrue(fixture.api.calls.stream().anyMatch(call -> call.action().equals("pause") && secondId.equals(call.playerId())));
        } finally {
            release.countDown();
            first.join(5000);
            if (second.getState() != Thread.State.NEW) second.join(5000);
            if (first.isAlive()) first.interrupt();
            if (second.isAlive()) second.interrupt();
        }
        assertFalse(first.isAlive());
        assertFalse(second.isAlive());
        assertNull(failure.get());
        assertEquals(2, fixture.api.calls.size());
        assertEquals(2, fixture.messages.size());
    }

    @Test void completedAndFailedInvocationsRemoveTheirThreadLocalGuard() {
        var fixture = new Fixture();
        fixture.api.duringCall = () -> { throw new IllegalStateException("provider failure"); };
        fixture.handle("play");
        fixture.api.duringCall = () -> { };
        fixture.handle("play");
        assertEquals(List.of("play", "playing"), fixture.controller.complete(fixture.player, new String[]{"pl"}));
        fixture.handle("pause");
        assertEquals(3, fixture.api.calls.size());
        assertTrue(fixture.messages.get(1).contains("REQUESTED"));
        assertTrue(fixture.messages.getLast().contains("暂停"));
    }

    @Test void failedDeliveryIsNotRetriedAsAnOperationError() {
        var fixture = new Fixture();
        fixture.afterSend = () -> { throw new IllegalStateException("connection closed"); };
        fixture.handle("play");
        assertEquals(1, fixture.api.calls.size());
        assertEquals(1, fixture.messages.size());
    }

    @Test void failedFirstUsageDeliveryCancelsTheSecondLineWithoutRetry() {
        for (boolean linkage : List.of(false, true)) {
            var fixture = new Fixture();
            fixture.afterSend = () -> {
                if (fixture.messages.size() != 1) return;
                if (linkage) throw new NoSuchMethodError("temporary delivery failure");
                throw new IllegalStateException("temporary delivery failure");
            };
            fixture.handle("unknown");
            assertEquals(1, fixture.messages.size());
            assertTrue(fixture.messages.getFirst().startsWith("/genesis instrument"));
            assertEquals(0, fixture.pluginLookups);
            assertTrue(fixture.api.calls.isEmpty());
        }
    }

    @Test void failedDenialDeliveryCannotSendAnErrorAfterPermissionRecovers() {
        for (boolean linkage : List.of(false, true)) {
            var fixture = new Fixture();
            fixture.allowed = false;
            fixture.afterSend = () -> {
                fixture.allowed = true;
                if (fixture.messages.size() != 1) return;
                if (linkage) throw new NoSuchMethodError("temporary denial delivery failure");
                throw new IllegalStateException("temporary denial delivery failure");
            };
            fixture.handle("play");
            assertTrue(fixture.allowed);
            assertEquals(1, fixture.messages.size());
            assertTrue(fixture.messages.getFirst().contains("permission denied"));
            assertEquals(0, fixture.pluginLookups);
            assertTrue(fixture.api.calls.isEmpty());
        }
    }

    @Test void usageDeliveryStopsAfterConnectionOrPermissionChanges() {
        var fixture = new Fixture();
        fixture.afterSend = () -> fixture.allowed = false;
        fixture.handle("unknown");
        assertEquals(1, fixture.messages.size());
        assertEquals(0, fixture.pluginLookups);
    }

    @Test void completionIsFixedBoundedAuthorizedAndNeverLooksUpProviders() {
        var fixture = new Fixture();
        assertEquals(List.of("status", "open", "play", "playing", "pause", "seek", "stop"),
                fixture.controller.complete(fixture.player, new String[]{""}));
        assertEquals(List.of("play", "playing"), fixture.controller.complete(fixture.player, new String[]{"PL"}));
        assertTrue(fixture.controller.complete(fixture.player, new String[]{"play", ""}).isEmpty());
        assertTrue(fixture.controller.complete(fixture.player, new String[]{"x".repeat(17)}).isEmpty());
        assertTrue(fixture.controller.complete(fixture.player, new String[]{null}).isEmpty());
        assertTrue(fixture.controller.complete(fixture.player, null).isEmpty());
        fixture.allowed = false;
        assertTrue(fixture.controller.complete(fixture.player, new String[]{""}).isEmpty());
        fixture.allowed = true;
        fixture.duringPermission = () -> fixture.online = false;
        assertTrue(fixture.controller.complete(fixture.player, new String[]{""}).isEmpty());
        assertEquals(0, fixture.pluginLookups);
        assertEquals(0, fixture.serviceLookups);
        assertTrue(fixture.messages.isEmpty());
    }

    @Test void completionPrefixIsCapturedBeforeAccessCallbacks() {
        for (String hook : List.of("afterPlayerLookup", "duringPermission", "duringProviderPermission")) {
            var fixture = new Fixture();
            String[] args = {"pl"};
            Runnable rewrite = () -> args[0] = "st";
            switch (hook) {
                case "afterPlayerLookup" -> fixture.afterPlayerLookup = rewrite;
                case "duringPermission" -> fixture.duringPermission = rewrite;
                case "duringProviderPermission" -> fixture.duringProviderPermission = rewrite;
                default -> throw new AssertionError(hook);
            }
            assertEquals(List.of("play", "playing"), fixture.controller.complete(fixture.player, args), hook);
            assertArrayEquals(new String[]{"st"}, args, hook);
            assertEquals(0, fixture.pluginLookups, hook);
            assertEquals(0, fixture.serviceLookups, hook);
            assertTrue(fixture.api.calls.isEmpty(), hook);
            assertTrue(fixture.messages.isEmpty(), hook);
        }
    }

    @Test void providerPermissionRevocationDuringCompletionSuppressesResultsEvenAfterPermissionRecovers() {
        var fixture = new Fixture();
        fixture.duringProviderPermission = () -> fixture.providerAllowed = fixture.providerPermissions != 2;
        fixture.afterProviderPermission = () -> fixture.providerAllowed = true;
        assertTrue(fixture.controller.complete(fixture.player, new String[]{""}).isEmpty());
        assertTrue(fixture.allowed);
        assertTrue(fixture.providerAllowed);
        assertEquals(4, fixture.permissions);
        assertEquals(2, fixture.providerPermissions);
        assertEquals(0, fixture.pluginLookups);
        assertEquals(0, fixture.serviceLookups);
        assertTrue(fixture.api.calls.isEmpty());
        assertTrue(fixture.messages.isEmpty());
    }

    @Test void closePermanentlyRetiresCommandsAndCompletion() {
        var fixture = new Fixture();
        fixture.controller.close();
        fixture.controller.close();
        fixture.handle("play");
        assertTrue(fixture.controller.complete(fixture.player, new String[]{""}).isEmpty());
        assertEquals(0, fixture.pluginLookups);
        assertEquals(0, fixture.serviceLookups);
        assertTrue(fixture.messages.isEmpty());
        assertTrue(fixture.api.calls.isEmpty());
    }

    private record Call(String action, Player player, UUID playerId, String part, int measure) { }

    public static final class FakeApi {
        final List<Call> calls = Collections.synchronizedList(new ArrayList<>());
        Runnable duringCall = () -> { };
        private void call(String action, Player player, UUID playerId, String part, int measure) {
            calls.add(new Call(action, player, playerId, part, measure));
            duringCall.run();
        }
        public void openHeld(Player player) { call("open", player, null, "", 0); }
        public void playHeld(Player player) { call("play", player, null, "", 0); }
        public void playHeld(Player player, String part) { call("play", player, null, part, 0); }
        public boolean playing(UUID playerId) { call("playing", null, playerId, "", 0); return true; }
        public void pause(UUID playerId) { call("pause", null, playerId, "", 0); }
        public void seek(UUID playerId, int measure) { call("seek", null, playerId, "", measure); }
        public void stop(UUID playerId) { call("stop", null, playerId, "", 0); }
    }

    public static final class MissingApi { public void openHeld(Player player) { throw new AssertionError(); } }
    public static final class WrongReturnApi { public int openHeld(Player player) { throw new AssertionError(); } }
    public static final class StaticApi { public static void openHeld(Player player) { throw new AssertionError(); } }
    public static class ParentApi { public void openHeld(Player player) { throw new AssertionError(); } }
    public static final class InheritedApi extends ParentApi { }
    public static class NonFinalApi { public void openHeld(Player player) { throw new AssertionError(); } }
    private static final class PrivateApi { public void openHeld(Player player) { throw new AssertionError(); } }

    private static final class Fixture {
        boolean allowed = true, providerAllowed = true, online = true, owned = true, hostEnabled = true, providerEnabled = true;
        String version = QlInstrumentsBridge.VERSION, providerName = QlInstrumentsBridge.NAME;
        int permissions, providerPermissions, pluginLookups, serviceLookups;
        Runnable duringPluginLookup = () -> { }, duringServiceLookup = () -> { }, duringPermission = () -> { }, afterSend = () -> { };
        Runnable afterPlayerLookup = () -> { }, afterPermission = () -> { };
        Runnable duringProviderPermission = () -> { }, afterProviderPermission = () -> { };
        final List<String> messages = Collections.synchronizedList(new ArrayList<>());
        final Map<UUID, Player> additionalPlayers = new ConcurrentHashMap<>();
        final FakeApi api;
        final Class<?> apiType;
        final Object provider;
        final Server server;
        Server providerServer, playerServer;
        final Plugin host, providerPlugin;
        Plugin installed;
        final Player player;
        Player current;
        RegisteredServiceProvider<?> registration;
        final InstrumentController controller;

        Fixture() { this(FakeApi.class, new FakeApi()); }

        Fixture(Class<?> apiType, Object provider) { this(apiType, provider, apiType.getClassLoader()); }

        Fixture(Class<?> apiType, Object provider, ClassLoader providerLoader) {
            this.apiType = apiType;
            this.provider = provider;
            api = provider instanceof FakeApi fake ? fake : null;
            var plugins = proxy(PluginManager.class, (method, arguments) -> {
                assertEquals("getPlugin", method);
                assertEquals(QlInstrumentsBridge.NAME, arguments[0]);
                pluginLookups++;
                duringPluginLookup.run();
                return installed;
            });
            var services = proxy(ServicesManager.class, (method, arguments) -> {
                assertEquals("getRegistration", method);
                assertSame(apiType, arguments[0]);
                serviceLookups++;
                RegisteredServiceProvider<?> result = registration;
                duringServiceLookup.run();
                return result;
            });
            server = proxy(Server.class, (method, arguments) -> switch (method) {
                case "getPluginManager" -> plugins;
                case "getServicesManager" -> services;
                case "isOwnedByCurrentRegion" -> owned;
                case "getPlayer" -> {
                    Player result = PLAYER_ID.equals(arguments[0]) ? current : additionalPlayers.get(arguments[0]);
                    afterPlayerLookup.run();
                    yield result;
                }
                default -> throw new AssertionError(method);
            });
            providerServer = server;
            playerServer = server;
            host = proxy(Plugin.class, (method, arguments) -> switch (method) {
                case "getServer" -> server;
                case "isEnabled" -> hostEnabled;
                default -> throw new AssertionError(method);
            });
            var metadata = proxy(PluginMeta.class, (method, arguments) -> {
                assertEquals("getVersion", method);
                return version;
            });
            providerPlugin = proxy(providerLoader, Plugin.class, (method, arguments) -> switch (method) {
                case "getServer" -> providerServer;
                case "isEnabled" -> providerEnabled;
                case "getName" -> providerName;
                case "getPluginMeta" -> metadata;
                default -> throw new AssertionError(method);
            });
            installed = providerPlugin;
            player = player();
            current = player;
            registration = registration(apiType, provider, providerPlugin);
            controller = new InstrumentController(host, new QlInstrumentsBridge(host, apiType.getName()));
        }

        Player player() { return player(PLAYER_ID); }

        Player player(UUID playerId) {
            return proxy(Player.class, (method, arguments) -> switch (method) {
                case "getServer" -> playerServer;
                case "getUniqueId" -> playerId;
                case "isOnline" -> online;
                case "hasPermission" -> {
                    boolean providerPermission = InstrumentAccess.PROVIDER_PERMISSION.equals(arguments[0]);
                    assertTrue(providerPermission || InstrumentAccess.PERMISSION.equals(arguments[0]));
                    permissions++;
                    if (providerPermission) providerPermissions++;
                    duringPermission.run();
                    if (providerPermission) duringProviderPermission.run();
                    boolean result = providerPermission ? providerAllowed : allowed;
                    afterPermission.run();
                    if (providerPermission) afterProviderPermission.run();
                    yield result;
                }
                case "sendMessage" -> { messages.add((String) arguments[0]); afterSend.run(); yield null; }
                default -> throw new AssertionError(method);
            });
        }

        void handle(String... args) { assertTrue(controller.handle(player, args)); }

        void change(String reason) {
            switch (reason) {
                case "permission" -> allowed = false;
                case "offline" -> online = false;
                case "region" -> owned = false;
                case "reconnect" -> current = player();
                case "server" -> playerServer = null;
                case "host" -> hostEnabled = false;
                case "close" -> controller.close();
                default -> throw new AssertionError(reason);
            }
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        RegisteredServiceProvider<?> registration(Class<?> type, Object instance, Plugin owner) {
            return new RegisteredServiceProvider(type, instance, ServicePriority.Normal, owner);
        }
    }

    private static <T> T proxy(Class<T> type, BiFunction<String, Object[], Object> call) {
        return proxy(type.getClassLoader(), type, call);
    }

    private static <T> T proxy(ClassLoader loader, Class<T> type, BiFunction<String, Object[], Object> call) {
        return type.cast(Proxy.newProxyInstance(loader, new Class<?>[]{type},
                (instance, method, arguments) -> call.apply(method.getName(), arguments)));
    }
}
