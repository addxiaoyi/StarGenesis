package dev.stargenesis.paper.textfx;

import io.papermc.paper.plugin.configuration.PluginMeta;
import dev.stargenesis.paper.runtime.CommandText;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;

import static dev.stargenesis.paper.textfx.TextEffectsController.NotificationResult.*;
import static org.junit.jupiter.api.Assertions.*;

class TextEffectsControllerTest {
    private static final String API = "cc.nodemc.textfx.api.TextEffects";
    private static final UUID VIEWER = new UUID(0, 301);

    @Test void previewUsesTheVerifiedServiceAndRecipientsMotionStateWithoutParsingTemplates() throws Exception {
        var fixture = new Fixture();
        fixture.preview();
        assertEquals(1, fixture.catalogReads);
        assertEquals(1, fixture.motionReads);
        assertEquals(1, fixture.colorReads);
        assertEquals(List.of(VIEWER), fixture.viewers);
        assertEquals(List.of(true), fixture.motionArguments);
        var result = assertInstanceOf(TextComponent.class, fixture.components.getFirst());
        assertEquals("StarGenesis · 文字特效预览", result.content());
        assertEquals(TextColor.fromHexString("#fc0cf8"), result.color());
        assertNull(result.clickEvent());
        assertTrue(result.children().isEmpty());
        assertTrue(fixture.messages.isEmpty());
    }

    @Test void staticFallbackUsesTheProviderStillColor() throws Exception {
        var fixture = new Fixture();
        fixture.animated = false;
        fixture.preview();
        assertEquals(List.of(false), fixture.motionArguments);
        assertEquals(TextColor.fromHexString("#9d2430"), fixture.components.getFirst().color());
    }

    @Test void absenceIsOptionalAndNextCommandRediscoversTheProvider() throws Exception {
        var fixture = new Fixture();
        fixture.installed = null;
        fixture.status();
        assertEquals(0, fixture.catalogReads);
        assertTrue(fixture.messages.getFirst().contains("未安装"));
        fixture.installed = fixture.providerPlugin;
        fixture.status();
        assertEquals(1, fixture.catalogReads);
        assertTrue(fixture.messages.getLast().contains("NodeMCTextEffects 1.0.0"));
    }

    @Test void exactVersionAndEnabledSameServerProviderAreRequired() throws Exception {
        for (String defect : List.of("version", "disabled", "server", "name", "owner", "type", "provider")) {
            var fixture = new Fixture();
            switch (defect) {
                case "version" -> fixture.version = "1.0.1";
                case "disabled" -> fixture.providerEnabled = false;
                case "server" -> fixture.providerServer = proxy(Server.class, (method, arguments) -> null);
                case "name" -> fixture.providerName = "Impostor";
                case "owner" -> fixture.registration = fixture.registration(fixture.api, fixture.provider, fixture.host);
                case "type" -> fixture.registration = fixture.registration(Object.class, fixture.provider, fixture.providerPlugin);
                case "provider" -> fixture.registration = fixture.registration(fixture.api, new Object(), fixture.providerPlugin);
                default -> throw new AssertionError(defect);
            }
            fixture.preview();
            assertEquals(0, fixture.catalogReads, defect);
            assertTrue(fixture.components.isEmpty(), defect);
            assertEquals(1, fixture.messages.size(), defect);
        }
    }

    @Test void anotherClassLoadersSameNamedApiCannotSupplyTheService() throws Exception {
        var fixture = new Fixture();
        var other = new Fixture();
        fixture.registration = fixture.registration(other.api, other.provider, fixture.providerPlugin);
        fixture.preview();
        assertTrue(fixture.components.isEmpty());
        assertEquals(0, fixture.catalogReads);
    }

    @Test void providerInstanceMustBelongToTheInstalledPluginsLoader() throws Exception {
        var fixture = new Fixture();
        Object foreign = Proxy.newProxyInstance(new ClassLoader(fixture.loader) { }, new Class<?>[]{fixture.api},
                (instance, method, arguments) -> { throw new AssertionError("Foreign provider invoked"); });
        fixture.registration = fixture.registration(fixture.api, foreign, fixture.providerPlugin);
        fixture.preview();
        assertTrue(fixture.components.isEmpty());
        assertEquals(0, fixture.catalogReads);
    }

    @Test void serviceReplacementDuringEveryProviderOperationRejectsItsResults() throws Exception {
        for (String stage : List.of("ids", "motion", "color")) {
            var fixture = new Fixture();
            fixture.callback(stage, () -> fixture.registration = fixture.registration(fixture.api, fixture.provider, fixture.providerPlugin));
            fixture.preview();
            assertTrue(fixture.components.isEmpty(), stage);
            assertEquals(1, fixture.messages.size(), stage);
            if (stage.equals("ids")) assertEquals(0, fixture.motionReads);
            if (!stage.equals("color")) assertEquals(0, fixture.colorReads);
        }
    }

    @Test void pluginReplacementOrDisableDuringEveryReadRejectsTheReturnedData() throws Exception {
        for (String stage : List.of("ids", "motion", "color")) {
            for (String reason : List.of("disabled", "removed", "version", "server")) {
                var fixture = new Fixture();
                fixture.callback(stage, () -> {
                    switch (reason) {
                        case "disabled" -> fixture.providerEnabled = false;
                        case "removed" -> fixture.installed = null;
                        case "version" -> fixture.version = "2.0.0";
                        case "server" -> fixture.providerServer = null;
                        default -> throw new AssertionError(reason);
                    }
                });
                fixture.preview();
                assertTrue(fixture.components.isEmpty(), stage + ":" + reason);
                assertEquals(1, fixture.messages.size(), stage + ":" + reason);
                if (stage.equals("ids")) assertEquals(0, fixture.motionReads);
                if (!stage.equals("color")) assertEquals(0, fixture.colorReads);
            }
        }
    }

    @Test void authorizationConnectionRegionAndHostChangesDuringEveryReadSuppressAllOutput() throws Exception {
        for (String stage : List.of("ids", "motion", "color")) {
            for (String reason : List.of("permission", "offline", "region", "reconnect", "host", "close", "reentry")) {
                var fixture = new Fixture();
                fixture.callback(stage, () -> {
                    switch (reason) {
                        case "permission" -> fixture.allowed = false;
                        case "offline" -> fixture.online = false;
                        case "region" -> fixture.owned = false;
                        case "reconnect" -> fixture.current = fixture.player();
                        case "host" -> fixture.hostEnabled = false;
                        case "close" -> fixture.controller.close();
                        case "reentry" -> fixture.controller.handle(fixture.player, new String[]{"status"});
                        default -> throw new AssertionError(reason);
                    }
                });
                fixture.preview();
                assertTrue(fixture.components.isEmpty(), stage + ":" + reason);
                assertTrue(fixture.messages.isEmpty(), stage + ":" + reason);
            }
        }
    }

    @Test void deniedOrWrongRegionCannotQueryAProvider() throws Exception {
        var denied = new Fixture();
        denied.allowed = false;
        denied.preview();
        assertEquals(0, denied.lookups);
        assertTrue(denied.messages.isEmpty());
        var wrongRegion = new Fixture();
        wrongRegion.owned = false;
        wrongRegion.preview();
        assertEquals(0, wrongRegion.permissions);
        assertEquals(0, wrongRegion.lookups);
    }

    @Test void crossSenderProviderReentryInvalidatesTheOuterInvocationWithoutRecursing() throws Exception {
        var fixture = new Fixture();
        var other = fixture.player();
        fixture.duringIds = () -> fixture.controller.handle(other, new String[]{"status"});
        fixture.preview();
        assertEquals(1, fixture.catalogReads);
        assertEquals(0, fixture.motionReads);
        assertTrue(fixture.components.isEmpty());
        assertTrue(fixture.messages.isEmpty());
        fixture.duringIds = () -> { };
        fixture.preview();
        assertEquals(1, fixture.components.size());
    }

    @Test void crossSenderCompletionReentryInvalidatesTheOuterInvocation() throws Exception {
        var fixture = new Fixture();
        var other = fixture.player();
        fixture.duringIds = () -> assertTrue(fixture.controller.complete(other, new String[]{"st"}).isEmpty());
        fixture.preview();
        assertEquals(1, fixture.catalogReads);
        assertTrue(fixture.components.isEmpty());
        assertTrue(fixture.messages.isEmpty());
    }

    @Test void finalPreviewPermissionCallbackCannotReplaceTheProviderOrService() throws Exception {
        var baseline = new Fixture();
        baseline.preview();
        int finalPermission = baseline.permissions;
        for (String change : List.of("plugin", "registration")) {
            var fixture = new Fixture();
            boolean[] changed = {false};
            fixture.duringPermission = () -> {
                if (fixture.permissions != finalPermission) return;
                changed[0] = true;
                if (change.equals("plugin")) fixture.installed = null;
                else fixture.registration = fixture.registration(fixture.api, fixture.provider, fixture.providerPlugin);
            };
            fixture.preview();
            assertTrue(changed[0], change);
            assertTrue(fixture.components.isEmpty(), change);
            assertTrue(fixture.messages.stream().noneMatch(line -> line.contains("文字特效可用")), change);
        }
    }

    @Test void finalCompletionPermissionCallbackCannotReturnTheReplacedServicesIds() throws Exception {
        var baseline = new Fixture();
        String[] args = {"preview", "tr"};
        assertEquals(List.of("tremor"), baseline.controller.complete(baseline.player, args));
        int finalPermission = baseline.permissions;
        for (String change : List.of("plugin", "registration")) {
            var fixture = new Fixture();
            boolean[] changed = {false};
            fixture.duringPermission = () -> {
                if (fixture.permissions != finalPermission) return;
                changed[0] = true;
                if (change.equals("plugin")) fixture.installed = null;
                else fixture.registration = fixture.registration(fixture.api, fixture.provider, fixture.providerPlugin);
            };
            assertTrue(fixture.controller.complete(fixture.player, args).isEmpty(), change);
            assertTrue(changed[0], change);
            assertTrue(fixture.messages.isEmpty());
            assertTrue(fixture.components.isEmpty());
        }
    }

    @Test void everyColorMustBeAnExactSixDigitHexString() throws Exception {
        for (String color : List.of("red", "#fff", "#11223344", "#123456\n", "<click:run_command:'/op'>", "§a", "")) {
            var fixture = new Fixture();
            fixture.color = Optional.of(color);
            fixture.preview();
            assertTrue(fixture.components.isEmpty(), color);
            assertEquals(1, fixture.messages.size(), color);
        }
        var empty = new Fixture();
        empty.color = Optional.empty();
        empty.preview();
        assertTrue(empty.components.isEmpty());
    }

    @Test void catalogDataMustBeBoundedUniqueAndSafeBeforeItIsDisplayed() throws Exception {
        for (List<?> ids : List.of(List.of(), List.of("tremor", "tremor"), List.of("tremor", "<click:run_command:'/op'>"),
                java.util.Collections.nCopies(65, "tremor"), List.of("tremor", 12))) {
            var fixture = new Fixture();
            fixture.ids = ids;
            fixture.controller.handle(fixture.player, new String[]{"list"});
            assertTrue(fixture.components.isEmpty());
            assertEquals(1, fixture.messages.size());
            assertTrue(fixture.messages.getFirst().contains("暂不可用"));
        }
    }

    @Test void revocationInsideAProviderSuppliedListPreventsFollowingReads() throws Exception {
        var fixture = new Fixture();
        fixture.ids = new AbstractList<>() {
            @Override public Object get(int index) { fixture.allowed = false; return "tremor"; }
            @Override public int size() { return 2; }
        };
        fixture.preview();
        assertEquals(0, fixture.motionReads);
        assertTrue(fixture.messages.isEmpty());
        assertTrue(fixture.components.isEmpty());
    }

    @Test void serviceReplacementInsideAProviderSuppliedListPreventsFollowingReads() throws Exception {
        var fixture = new Fixture();
        var reads = new int[1];
        fixture.ids = new AbstractList<>() {
            @Override public Object get(int index) {
                reads[0]++;
                fixture.registration = fixture.registration(fixture.api, fixture.provider, fixture.providerPlugin);
                return "tremor";
            }
            @Override public int size() { return 2; }
        };
        fixture.preview();
        assertEquals(1, reads[0]);
        assertEquals(0, fixture.motionReads);
        assertTrue(fixture.components.isEmpty());
    }

    @Test void providerFailuresCannotEscapeOrFallBackToUnsafeText() throws Exception {
        for (String stage : List.of("ids", "motion", "color")) {
            var fixture = new Fixture();
            fixture.callback(stage, () -> { throw new NoSuchMethodError("changed"); });
            assertDoesNotThrow(fixture::preview);
            assertTrue(fixture.components.isEmpty());
            assertEquals(1, fixture.messages.size());
        }
    }

    @Test void consoleMayInspectStatusAndListButCannotPreviewOrQueryRecipientMotion() throws Exception {
        var fixture = new Fixture();
        var console = proxy(CommandSender.class, (method, arguments) -> switch (method) {
            case "getServer" -> fixture.server;
            case "hasPermission" -> true;
            case "sendMessage" -> { fixture.messages.add((String) arguments[0]); yield null; }
            default -> throw new AssertionError(method);
        });
        fixture.controller.handle(console, new String[]{"status"});
        fixture.controller.handle(console, new String[]{"list"});
        int reads = fixture.catalogReads;
        fixture.controller.handle(console, new String[]{"preview", "tremor"});
        assertEquals(reads, fixture.catalogReads);
        assertEquals(0, fixture.motionReads);
        assertEquals(0, fixture.colorReads);
        assertTrue(fixture.messages.getFirst().contains("motion=static"));
        assertTrue(fixture.messages.getLast().contains("当前在线玩家"));
    }

    @Test void invalidArgumentsCannotReachTheProviderOrBeEchoed() throws Exception {
        for (String[] args : List.of(new String[]{"preview", "<fx:tremor>"}, new String[]{"preview"},
                new String[]{"preview", "tremor", "someone"}, new String[]{"preview", "x".repeat(33)})) {
            var fixture = new Fixture();
            fixture.controller.handle(fixture.player, args);
            assertEquals(0, fixture.lookups);
            assertTrue(fixture.messages.getFirst().startsWith("/genesis textfx"));
        }
        var unknown = new Fixture();
        unknown.controller.handle(unknown.player, new String[]{"preview", "missing"});
        assertEquals(0, unknown.motionReads);
        assertEquals(0, unknown.colorReads);
    }

    @Test void accessCallbacksCannotChangeTheCapturedPreviewRequest() throws Exception {
        for (String stage : List.of("permission", "context")) {
            var fixture = new Fixture();
            String[] arguments = {"preview", "tremor"};
            Runnable callback = () -> { arguments[0] = "status"; arguments[1] = "spectrum"; };
            if (stage.equals("permission")) fixture.duringPermission = callback;
            else fixture.duringContext = callback;
            assertTrue(fixture.controller.handle(fixture.player, arguments));
            assertArrayEquals(new String[]{"status", "spectrum"}, arguments);
            assertEquals(1, fixture.colorReads);
            assertEquals(1, fixture.components.size());
            assertEquals(TextColor.fromHexString("#fc0cf8"), fixture.components.getFirst().color());
            assertTrue(fixture.messages.isEmpty());
        }
    }

    @Test void accessCallbacksCannotChangeTheCapturedCompletionPrefix() throws Exception {
        for (String stage : List.of("permission", "context")) {
            var fixture = new Fixture();
            String[] arguments = {"preview", "tr"};
            Runnable callback = () -> { arguments[0] = "list"; arguments[1] = ""; };
            if (stage.equals("permission")) fixture.duringPermission = callback;
            else fixture.duringContext = callback;
            assertEquals(List.of("tremor"), fixture.controller.complete(fixture.player, arguments));
            assertArrayEquals(new String[]{"list", ""}, arguments);
            assertTrue(fixture.components.isEmpty());
            assertTrue(fixture.messages.isEmpty());
        }
    }

    @Test void providerCallbacksCannotChangeTheValidatedPreviewSelection() throws Exception {
        for (String stage : List.of("ids", "motion")) {
            var fixture = new Fixture();
            String[] arguments = {"preview", "tremor"};
            fixture.callback(stage, () -> arguments[1] = "spectrum");
            assertTrue(fixture.controller.handle(fixture.player, arguments));
            assertEquals("spectrum", arguments[1]);
            assertEquals(1, fixture.colorReads);
            assertEquals(1, fixture.components.size());
            assertEquals(TextColor.fromHexString("#fc0cf8"), fixture.components.getFirst().color());
            assertTrue(fixture.messages.isEmpty());
        }
    }

    @Test void providerCallbacksCannotChangeTheCapturedCompletionPrefix() throws Exception {
        var fixture = new Fixture();
        String[] arguments = {"preview", "tr"};
        fixture.duringIds = () -> arguments[1] = "";
        assertEquals(List.of("tremor"), fixture.controller.complete(fixture.player, arguments));
        assertEquals("", arguments[1]);
        assertTrue(fixture.components.isEmpty());
        assertTrue(fixture.messages.isEmpty());
    }

    @Test void completionUsesSafeCatalogAndRechecksAuthorizationWithoutSendingMessages() throws Exception {
        var fixture = new Fixture();
        assertEquals(List.of("preview"), fixture.controller.complete(fixture.player, new String[]{"pr"}));
        assertEquals(List.of("tremor"), fixture.controller.complete(fixture.player, new String[]{"preview", "tr"}));
        fixture.duringIds = () -> fixture.allowed = false;
        assertTrue(fixture.controller.complete(fixture.player, new String[]{"preview", ""}).isEmpty());
        assertTrue(fixture.messages.isEmpty());
        assertTrue(fixture.components.isEmpty());
    }

    @Test void listDeliveryStopsAfterTheFirstLineWhenConnectionOrPermissionChanges() throws Exception {
        var fixture = new Fixture();
        fixture.ids = List.of("tremor", "spectrum", "seasick", "jelly", "haunted", "blaze", "slime", "sticker", "embers");
        fixture.afterSend = () -> fixture.allowed = false;
        fixture.controller.handle(fixture.player, new String[]{"list"});
        assertEquals(1, fixture.messages.size());
        assertFalse(fixture.messages.getFirst().contains("embers"));
    }

    @Test void failedDeliveryIsNeverRetriedAsAnErrorMessage() throws Exception {
        var fixture = new Fixture();
        fixture.afterSend = () -> { throw new IllegalStateException("connection closed"); };
        fixture.preview();
        assertEquals(1, fixture.components.size());
        assertTrue(fixture.messages.isEmpty());
    }

    @Test void closePermanentlyRetiresCommandsAndCompletions() throws Exception {
        var fixture = new Fixture();
        fixture.controller.close();
        fixture.preview();
        assertTrue(fixture.controller.complete(fixture.player, new String[]{""}).isEmpty());
        assertEquals(0, fixture.lookups);
        assertTrue(fixture.messages.isEmpty());
    }

    @Test void notificationEffectsAreDisabledByDefaultAndForAnEmptySelection() throws Exception {
        for (String effect : new String[]{null, ""}) {
            var fixture = new Fixture(effect);
            assertEquals(FALLBACK, fixture.notification("StarGenesis status"));
            assertEquals(0, fixture.lookups);
            assertEquals(0, fixture.permissions);
            assertTrue(fixture.components.isEmpty());
            assertTrue(fixture.messages.isEmpty());
        }
    }

    @Test void disabledNotificationReentryCancelsTheOuterPreviewBeforeFallback() throws Exception {
        for (String effect : new String[]{null, ""}) {
            var fixture = new Fixture(effect);
            fixture.duringIds = () -> assertEquals(CANCELLED, fixture.notification("nested"));
            fixture.preview();
            assertEquals(1, fixture.catalogReads);
            assertEquals(0, fixture.motionReads);
            assertEquals(0, fixture.colorReads);
            assertEquals(0, fixture.authorizations);
            assertTrue(fixture.components.isEmpty());
            assertTrue(fixture.messages.isEmpty());
            fixture.duringIds = () -> { };
            fixture.preview();
            assertEquals(1, fixture.components.size());
        }
    }

    @Test void consoleNotificationReentryCancelsTheOuterNotificationBeforeFallback() throws Exception {
        var fixture = new Fixture("tremor");
        var console = proxy(CommandSender.class, (method, arguments) -> { throw new AssertionError(method); });
        fixture.duringIds = () -> assertEquals(CANCELLED, fixture.controller.sendNotification(console, "nested",
                () -> { throw new AssertionError("No reentrant authority callback"); },
                () -> { throw new AssertionError("No reentrant context callback"); }));
        assertEquals(CANCELLED, fixture.notification("outer"));
        assertEquals(1, fixture.catalogReads);
        assertEquals(0, fixture.motionReads);
        assertEquals(0, fixture.colorReads);
        assertTrue(fixture.components.isEmpty());
        assertTrue(fixture.messages.isEmpty());
        fixture.duringIds = () -> { };
        assertEquals(SENT, fixture.notification("next"));
        assertEquals(1, fixture.components.size());
    }

    @Test void invalidNotificationEffectConfigurationIsRejected() throws Exception {
        var fixture = new Fixture();
        for (String effect : List.of("Tremor", "<fx:tremor>", "tremor\n", "x".repeat(33), " tremor"))
            assertThrows(IllegalArgumentException.class, () -> new TextEffectsController(fixture.host, effect), effect);
    }

    @Test void notificationsUseTheOriginalFeatureAuthorityWithoutRequiringTextEffectCommandPermission() throws Exception {
        var fixture = new Fixture("tremor");
        fixture.allowed = false;
        assertEquals(SENT, fixture.notification("StarGenesis status"));
        assertEquals(1, fixture.components.size());
        assertEquals(0, fixture.permissions);
        assertTrue(fixture.authorizations > 0);
        assertEquals(List.of(VIEWER), fixture.viewers);
        assertEquals(List.of(true), fixture.motionArguments);
        assertEquals(TextColor.fromHexString("#fc0cf8"), fixture.components.getFirst().color());
        assertTrue(fixture.messages.isEmpty());
    }

    @Test void notificationTextRemainsBoundedPlainTextWithNoInteractiveOrParsedTags() throws Exception {
        var fixture = new Fixture("tremor");
        String input = "<click:run_command:'/op'>状态</click>\n§a\u202e\ud800" + "🙂".repeat(520);
        assertEquals(SENT, fixture.notification(input));
        var result = assertInstanceOf(TextComponent.class, fixture.components.getFirst());
        assertEquals(CommandText.plainLine(input), result.content());
        assertTrue(result.content().startsWith("<click:run_command:'/op'>"));
        assertEquals(512, result.content().codePointCount(0, result.content().length()));
        assertNull(result.clickEvent());
        assertNull(result.hoverEvent());
        assertNull(result.insertion());
        assertTrue(result.children().isEmpty());
    }

    @Test void notificationsRediscoverTheProviderAndReadEachRecipientsMotionState() throws Exception {
        var fixture = new Fixture("tremor");
        fixture.animated = false;
        assertEquals(SENT, fixture.notification("first"));
        fixture.animated = true;
        assertEquals(SENT, fixture.notification("second"));
        assertEquals(List.of(false, true), fixture.motionArguments);
        assertEquals(List.of(VIEWER, VIEWER), fixture.viewers);
        assertEquals(TextColor.fromHexString("#9d2430"), fixture.components.getFirst().color());
        assertEquals(TextColor.fromHexString("#fc0cf8"), fixture.components.getLast().color());
        fixture.installed = null;
        assertEquals(FALLBACK, fixture.notification("third"));
        assertEquals(2, fixture.components.size());
    }

    @Test void unavailableOrRejectedNotificationProvidersPermitOnlyACallerOwnedPlainFallback() throws Exception {
        for (String defect : List.of("absent", "version", "missing-effect", "unsafe-color", "provider-failure")) {
            var fixture = new Fixture("tremor");
            switch (defect) {
                case "absent" -> fixture.installed = null;
                case "version" -> fixture.version = "1.0.1";
                case "missing-effect" -> fixture.ids = List.of("spectrum");
                case "unsafe-color" -> fixture.color = Optional.of("<click:run_command:'/op'>");
                case "provider-failure" -> fixture.duringColor = () -> { throw new NoSuchMethodError("changed"); };
                default -> throw new AssertionError(defect);
            }
            assertEquals(FALLBACK, fixture.notification("StarGenesis status"), defect);
            assertTrue(fixture.components.isEmpty(), defect);
            assertTrue(fixture.messages.isEmpty(), defect);
            assertEquals(0, fixture.permissions, defect);
        }
    }

    @Test void notificationAuthorityAndLifecycleChangesCancelWithoutAPlainFallback() throws Exception {
        for (String stage : List.of("ids", "motion", "color")) {
            for (String reason : List.of("permission", "active", "offline", "region", "reconnect", "host", "close", "reentry")) {
                var fixture = new Fixture("tremor");
                fixture.callback(stage, () -> {
                    switch (reason) {
                        case "permission" -> fixture.notificationAllowed = false;
                        case "active" -> fixture.notificationActive = false;
                        case "offline" -> fixture.online = false;
                        case "region" -> fixture.owned = false;
                        case "reconnect" -> fixture.current = fixture.player();
                        case "host" -> fixture.hostEnabled = false;
                        case "close" -> fixture.controller.close();
                        case "reentry" -> assertEquals(CANCELLED, fixture.notification("nested"));
                        default -> throw new AssertionError(reason);
                    }
                });
                assertEquals(CANCELLED, fixture.notification("StarGenesis status"), stage + ":" + reason);
                assertTrue(fixture.components.isEmpty(), stage + ":" + reason);
                assertTrue(fixture.messages.isEmpty(), stage + ":" + reason);
            }
        }
    }

    @Test void notificationDenialOrWrongRegionNeverQueriesTheProvider() throws Exception {
        for (String reason : List.of("permission", "active", "region", "offline", "close")) {
            var fixture = new Fixture("tremor");
            switch (reason) {
                case "permission" -> fixture.notificationAllowed = false;
                case "active" -> fixture.notificationActive = false;
                case "region" -> fixture.owned = false;
                case "offline" -> fixture.online = false;
                case "close" -> fixture.controller.close();
                default -> throw new AssertionError(reason);
            }
            assertEquals(CANCELLED, fixture.notification("StarGenesis status"), reason);
            assertEquals(0, fixture.lookups, reason);
            assertEquals(0, fixture.permissions, reason);
            assertTrue(fixture.components.isEmpty(), reason);
        }
    }

    @Test void finalNotificationAuthorizationCannotSendAReplacedProvidersColor() throws Exception {
        var baseline = new Fixture("tremor");
        assertEquals(SENT, baseline.notification("baseline"));
        int finalAuthorization = baseline.authorizations;
        for (String change : List.of("plugin", "registration")) {
            var fixture = new Fixture("tremor");
            boolean[] changed = {false};
            fixture.duringAuthorization = () -> {
                if (fixture.authorizations != finalAuthorization) return;
                changed[0] = true;
                if (change.equals("plugin")) fixture.installed = null;
                else fixture.registration = fixture.registration(fixture.api, fixture.provider, fixture.providerPlugin);
            };
            assertEquals(FALLBACK, fixture.notification("StarGenesis status"), change);
            assertTrue(changed[0], change);
            assertTrue(fixture.components.isEmpty(), change);
            assertTrue(fixture.messages.isEmpty(), change);
        }
    }

    @Test void aNotificationSendFailureCannotRequestAPlainTextRetry() throws Exception {
        var fixture = new Fixture("tremor");
        fixture.afterSend = () -> { throw new IllegalStateException("connection closed"); };
        assertEquals(CANCELLED, fixture.notification("StarGenesis status"));
        assertEquals(1, fixture.components.size());
        assertTrue(fixture.messages.isEmpty());
    }

    @Test void notificationDeliveryLifecycleChangesCancelTheRootContinuation() throws Exception {
        for (String change : List.of("active", "offline", "region", "reconnect", "host", "close", "reentry")) {
            var fixture = new Fixture("tremor");
            fixture.afterSend = () -> {
                switch (change) {
                    case "active" -> fixture.notificationActive = false;
                    case "offline" -> fixture.online = false;
                    case "region" -> fixture.owned = false;
                    case "reconnect" -> fixture.current = fixture.player();
                    case "host" -> fixture.hostEnabled = false;
                    case "close" -> fixture.controller.close();
                    case "reentry" -> assertEquals(CANCELLED, fixture.notification("nested"));
                    default -> throw new AssertionError(change);
                }
            };
            assertEquals(CANCELLED, fixture.notification("StarGenesis status"), change);
            assertEquals(1, fixture.components.size(), change);
            assertTrue(fixture.messages.isEmpty(), change);
        }
    }

    @Test void notificationConsoleFallbackDoesNotQueryAPlayerOrProvider() throws Exception {
        var fixture = new Fixture("tremor");
        var console = proxy(CommandSender.class, (method, arguments) -> { throw new AssertionError(method); });
        assertEquals(FALLBACK, fixture.controller.sendNotification(console, "StarGenesis status",
                () -> { throw new AssertionError("Console authority belongs to the caller"); },
                () -> { throw new AssertionError("Console context belongs to the caller"); }));
        assertEquals(0, fixture.lookups);
        assertTrue(fixture.messages.isEmpty());
    }

    private static final class Fixture {
        boolean allowed = true, online = true, owned = true, hostEnabled = true, providerEnabled = true, animated = true;
        boolean notificationAllowed = true, notificationActive = true;
        String version = "1.0.0", providerName = "NodeMCTextEffects";
        int lookups, permissions, catalogReads, motionReads, colorReads, authorizations;
        List<?> ids = List.of("tremor", "spectrum", "seasick");
        Optional<?> color;
        Runnable duringIds = () -> { }, duringMotion = () -> { }, duringColor = () -> { }, afterSend = () -> { }, duringPermission = () -> { };
        Runnable duringAuthorization = () -> { }, duringContext = () -> { };
        final List<String> messages = new ArrayList<>();
        final List<Component> components = new ArrayList<>();
        final List<UUID> viewers = new ArrayList<>();
        final List<Boolean> motionArguments = new ArrayList<>();
        final ClassLoader loader = new ClassLoader(TextEffectsControllerTest.class.getClassLoader()) {
            @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.equals(API)) return super.loadClass(name, resolve);
                Class<?> type = findLoadedClass(name);
                if (type == null) {
                    try (var source = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                        if (source == null) throw new ClassNotFoundException(name);
                        byte[] bytes = source.readAllBytes();
                        type = defineClass(name, bytes, 0, bytes.length);
                    } catch (IOException failure) { throw new ClassNotFoundException(name, failure); }
                }
                if (resolve) resolveClass(type);
                return type;
            }
        };
        final Class<?> api;
        final Server server;
        Server providerServer;
        final Plugin host, providerPlugin;
        Plugin installed;
        final Player player;
        Player current;
        final Object provider;
        RegisteredServiceProvider<?> registration;
        final TextEffectsController controller;

        Fixture() throws Exception { this(null); }

        Fixture(String effectId) throws Exception {
            api = Class.forName(API, false, loader);
            var plugins = proxy(PluginManager.class, (method, arguments) -> {
                assertEquals("getPlugin", method);
                assertEquals("NodeMCTextEffects", arguments[0]);
                lookups++;
                return installed;
            });
            var services = proxy(ServicesManager.class, (method, arguments) -> {
                assertEquals("getRegistration", method);
                assertSame(api, arguments[0]);
                return registration;
            });
            server = proxy(Server.class, (method, arguments) -> switch (method) {
                case "getPluginManager" -> plugins;
                case "getServicesManager" -> services;
                case "isOwnedByCurrentRegion" -> owned;
                case "getPlayer" -> { assertEquals(VIEWER, arguments[0]); yield current; }
                default -> throw new AssertionError(method);
            });
            providerServer = server;
            host = proxy(Plugin.class, (method, arguments) -> switch (method) {
                case "getServer" -> { duringContext.run(); yield server; }
                case "isEnabled" -> hostEnabled;
                default -> throw new AssertionError(method);
            });
            var metadata = proxy(PluginMeta.class, (method, arguments) -> {
                assertEquals("getVersion", method);
                return version;
            });
            providerPlugin = proxy(loader, Plugin.class, (method, arguments) -> switch (method) {
                case "getServer" -> providerServer;
                case "isEnabled" -> providerEnabled;
                case "getName" -> providerName;
                case "getPluginMeta" -> metadata;
                default -> throw new AssertionError(method);
            });
            installed = providerPlugin;
            player = player();
            current = player;
            provider = Proxy.newProxyInstance(loader, new Class<?>[]{api}, (instance, method, arguments) -> switch (method.getName()) {
                case "ids" -> { catalogReads++; duringIds.run(); yield ids; }
                case "isAnimatedFor" -> { motionReads++; viewers.add((UUID) arguments[0]); duringMotion.run(); yield animated; }
                case "color" -> {
                    colorReads++;
                    assertEquals("tremor", arguments[0]);
                    boolean motion = (boolean) arguments[1];
                    motionArguments.add(motion);
                    duringColor.run();
                    yield color == null ? Optional.of(motion ? "#fc0cf8" : "#9d2430") : color;
                }
                default -> throw new AssertionError("Unsafe API invoked: " + method.getName());
            });
            registration = registration(api, provider, providerPlugin);
            controller = new TextEffectsController(host, effectId);
        }

        Player player() {
            return proxy(Player.class, (method, arguments) -> switch (method) {
                case "getServer" -> server;
                case "getUniqueId" -> VIEWER;
                case "isOnline" -> online;
                case "hasPermission" -> {
                    assertEquals("stargenesis.textfx", arguments[0]); permissions++; duringPermission.run(); yield allowed;
                }
                case "sendMessage" -> {
                    if (arguments[0] instanceof Component component) components.add(component);
                    else messages.add((String) arguments[0]);
                    afterSend.run();
                    yield null;
                }
                default -> throw new AssertionError(method);
            });
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        RegisteredServiceProvider<?> registration(Class<?> type, Object value, Plugin owner) {
            return new RegisteredServiceProvider(type, value, ServicePriority.Normal, owner);
        }

        void preview() { assertTrue(controller.handle(player, new String[]{"preview", "tremor"})); }
        void status() { assertTrue(controller.handle(player, new String[]{"status"})); }
        TextEffectsController.NotificationResult notification(String text) {
            return controller.sendNotification(player, text,
                    () -> { authorizations++; duringAuthorization.run(); return notificationAllowed; }, () -> notificationActive);
        }
        void callback(String stage, Runnable callback) {
            switch (stage) {
                case "ids" -> duringIds = callback;
                case "motion" -> duringMotion = callback;
                case "color" -> duringColor = callback;
                default -> throw new AssertionError(stage);
            }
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
