package dev.stargenesis.paper;

import dev.stargenesis.api.sim.SimulationBudget;
import dev.stargenesis.integrations.IntegrationStatus;
import dev.stargenesis.paper.textfx.TextEffectsController.NotificationResult;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import dev.stargenesis.paper.runtime.CommandText;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;

import static dev.stargenesis.paper.textfx.TextEffectsController.NotificationResult.*;
import static org.junit.jupiter.api.Assertions.*;

class GenesisCommandsTest {
    @Test void helpStopsWhenItsPermissionIsWithdrawnAfterFirstLine() {
        var f = new Fixture(); f.afterSend = () -> f.permissions.remove("stargenesis.help");
        f.run("help"); assertEquals(1, f.messages.size());
    }
    @Test void statusStopsWhenOriginalConnectionDisconnects() {
        var f = new Fixture(); f.afterSend = () -> f.online = false;
        f.run("status"); assertEquals(1, f.messages.size());
    }
    @Test void disabledPluginDoesNotInspectProvidersOrSendResponses() {
        var f = new Fixture(); f.enabled = false; f.run("debug", "capabilities");
        assertEquals(0, f.inspections); assertTrue(f.messages.isEmpty());
    }
    @Test void wrongRegionIsRejectedBeforeReadingPlayerPermissions() {
        var f = new Fixture(); f.region = false; f.run("help");
        assertEquals(0, f.permissionReads); assertTrue(f.messages.isEmpty());
    }
    @Test void failedMessageDeliveryIsContainedAndNotRetried() {
        var f = new Fixture(); f.sendFailure = true;
        assertDoesNotThrow(() -> f.run("help")); assertEquals(1, f.sends);
    }
    @Test void debugRevocationAfterHeaderPreventsProviderInspection() {
        var f = new Fixture(); f.afterSend = () -> f.permissions.remove("stargenesis.debug");
        f.run("debug", "capabilities"); assertEquals(0, f.inspections);
    }
    @Test void statusVersionIsBoundedPlainText() {
        var f = new Fixture(); f.version = "v\n§a\u202e\ud800" + "🙂".repeat(520); f.run("status");
        assertFalse(f.messages.isEmpty());
        for (String line : f.messages) {
            assertTrue(line.codePointCount(0, line.length()) <= 512);
            assertFalse(line.codePoints().anyMatch(c -> Character.isISOControl(c) || c == '§'
                    || Character.getType(c) == Character.FORMAT || Character.getType(c) == Character.SURROGATE));
        }
    }
    @Test void rootCompletionIncludesAuthorizedRecipeCommand() {
        var f = new Fixture(); assertTrue(f.complete("rec").contains("recipe"));
    }
    @Test void chipCompletionUsesTheSelectedRadioProfile() {
        var f = new Fixture(); assertEquals(f.protocols, f.complete("radio", "chip", ""));
    }
    @Test void rotationCompletionRequiresManagementPermission() {
        var f = new Fixture(); assertTrue(f.complete("radio", "").contains("rotate"));
        f.permissions.remove("stargenesis.radio.manage"); assertFalse(f.complete("radio", "").contains("rotate"));
    }
    @Test void rootCompletionReturnsNothingWithoutAnyCommandPermission() {
        var f = new Fixture(); f.permissions.clear(); assertTrue(f.complete("").isEmpty());
    }
    @Test void emptyCompletionInputCannotEscape() {
        var f = new Fixture(); assertEquals(List.of(), assertDoesNotThrow(() -> f.complete(new String[0])));
    }
    @Test void delegatedCompletionIsDiscardedAfterPermissionWithdrawal() {
        var f = new Fixture(); f.completion = (route, args) -> { f.permissions.clear(); return List.of("private-result"); };
        assertTrue(f.complete("design", "").isEmpty());
    }

    @Test void optionalUpstreamCommandsKeepTheirArgumentsAndIndependentPermissions() {
        var f = new Fixture();
        var permissions = java.util.Map.of("cookery", "stargenesis.cookery", "farmers", "stargenesis.farmersdelight", "culinary", "stargenesis.culinary",
                "instrument", "stargenesis.instruments", "textfx", "stargenesis.textfx");
        f.permissions.clear(); f.permissions.add("stargenesis.help");
        for (var entry : permissions.entrySet()) {
            f.run(entry.getKey(), "status"); assertTrue(f.routes.isEmpty());
            assertFalse(f.complete(entry.getKey().substring(0, 3)).contains(entry.getKey()));
        }
        for (var entry : permissions.entrySet()) {
            f.permissions.add(entry.getValue());
            f.run(entry.getKey().toUpperCase(java.util.Locale.ROOT), "MiXeD", "42");
            assertEquals(entry.getKey() + ":MiXeD,42", f.routes.getLast());
            assertTrue(f.complete(entry.getKey().substring(0, 3)).contains(entry.getKey()));
            assertEquals(List.of("result", "status"), f.complete(entry.getKey(), ""));
            f.permissions.remove(entry.getValue());
        }
        assertEquals(permissions.size(), f.routes.size());
    }
    @Test void optionalUpstreamCompletionIsDiscardedOnRevocationOrClose() {
        for (String route : List.of("cookery", "farmers", "culinary", "instrument", "textfx")) {
            for (boolean close : List.of(false, true)) {
                var f = new Fixture(); f.permissions.addAll(List.of("stargenesis.cookery", "stargenesis.farmersdelight", "stargenesis.culinary",
                        "stargenesis.instruments", "stargenesis.textfx"));
                f.completion = (name, args) -> {
                    if (close) f.commands.close(); else f.permissions.clear();
                    return List.of("status");
                };
                assertTrue(f.complete(route, "").isEmpty());
            }
        }
    }

    @Test void permissionCallbacksCannotChangeTheAuthorizedCommandRequest() {
        for (String route : List.of("cookery", "farmers", "culinary", "instrument", "textfx")) {
            var f = new Fixture();
            f.permissions.clear();
            f.permissions.add(switch (route) {
                case "farmers" -> "stargenesis.farmersdelight";
                case "instrument" -> "stargenesis.instruments";
                default -> "stargenesis." + route;
            });
            String[] arguments = {route, "status"};
            f.afterPermission = () -> { arguments[0] = "lab"; arguments[1] = "start"; };
            f.run(arguments);
            assertEquals(List.of(route + ":status"), f.routes, route);
            assertEquals("lab", arguments[0]);
            assertTrue(f.messages.isEmpty());
        }
    }

    @Test void permissionCallbacksCannotChangeTheCompletionRouteOrPrefix() {
        var f = new Fixture();
        f.permissions.clear(); f.permissions.add("stargenesis.cookery");
        String[] arguments = {"cookery", "sta"};
        f.afterPermission = () -> { arguments[0] = "farmers"; arguments[1] = "res"; };
        var calls = new ArrayList<String>();
        f.completion = (route, request) -> {
            calls.add(route + ":" + String.join(",", request));
            return List.of("result", "status");
        };
        assertEquals(List.of("status"), f.complete(arguments));
        assertEquals(List.of("cookery:sta"), calls);
        assertEquals("farmers", arguments[0]);
        assertTrue(f.messages.isEmpty());
    }

    @Test void delegatedCompletionCannotChangeTheCapturedCallerPrefix() {
        var f = new Fixture();
        f.permissions.add("stargenesis.cookery");
        String[] arguments = {"cookery", "sta"};
        f.completion = (route, request) -> {
            arguments[1] = "res";
            request[0] = "res";
            return List.of("result", "status");
        };
        assertEquals(List.of("status"), f.complete(arguments));
        assertEquals("res", arguments[1]);
        assertTrue(f.messages.isEmpty());
    }

    @Test void everyPlayerSubsystemReceivesItsOriginalArgumentsExactlyOnce() {
        var f = new Fixture();
        for (String route : List.of("model", "item", "recipe", "settlement", "lab", "blueprint", "program", "radio", "ecology", "factory", "arena", "design")) {
            f.run(route.toUpperCase(java.util.Locale.ROOT), "MiXeD", "42");
            assertEquals(route + ":MiXeD,42", f.routes.getLast());
        }
        f.run("design", "publishers", "list"); assertEquals("publishers:list", f.routes.getLast());
        assertEquals(13, f.routes.size()); assertTrue(f.messages.isEmpty());
    }
    @Test void deniedSubsystemDoesNotDelegateOrInspect() {
        var f = new Fixture(); f.permissions.clear();
        for (String route : List.of("model", "item", "recipe", "settlement", "lab", "blueprint", "program", "radio", "ecology", "factory", "arena", "design")) f.run(route, "status");
        assertTrue(f.routes.isEmpty()); assertEquals(0, f.inspections); assertEquals(12, f.messages.size());
    }
    @Test void replacedConnectionCannotDispatchOrComplete() {
        var f = new Fixture(); f.current = f.newPlayer(); f.run("lab", "start");
        assertTrue(f.routes.isEmpty()); assertTrue(f.messages.isEmpty()); assertTrue(f.complete("").isEmpty());
    }
    @Test void permissionExceptionDoesNotEscapeOrQueryHost() {
        var f = new Fixture(); f.permissionFailure = true;
        assertDoesNotThrow(() -> f.run("debug", "capabilities")); assertTrue(f.complete("").isEmpty());
        assertEquals(0, f.inspections); assertTrue(f.messages.isEmpty());
    }
    @Test void disconnectInsidePermissionCheckRejectsBeforeDispatch() {
        var f = new Fixture(); f.afterPermission = () -> f.online = false; f.run("lab", "start");
        assertTrue(f.routes.isEmpty()); assertTrue(f.messages.isEmpty());
    }
    @Test void disabledPluginAndWrongRegionCannotCompleteOrReadProtocols() {
        var f = new Fixture(); f.enabled = false; assertTrue(f.complete("radio", "chip", "").isEmpty());
        f.enabled = true; f.region = false; assertTrue(f.complete("radio", "chip", "").isEmpty());
        assertEquals(0, f.protocolReads); assertEquals(0, f.permissionReads);
    }
    @Test void plainHelpStatusAndBudgetsRemainAvailable() {
        var f = new Fixture(); f.run("help"); assertTrue(f.messages.stream().anyMatch(s -> s.contains("/genesis recipe")));
        f.messages.clear(); f.run("status"); assertEquals(11, f.messages.size()); assertTrue(f.messages.get(1).contains("real-settlement=disabled"));
        f.messages.clear(); f.run("debug", "budgets"); assertEquals(1, f.messages.size()); assertTrue(f.messages.getFirst().contains("stepMillis=100"));
    }
    @Test void theDefaultBrandHookPreservesTheOriginalPlainOutput() {
        var f = new Fixture();
        f.run("status");
        assertEquals(1, f.brandCalls);
        assertEquals(11, f.messages.size());
        assertTrue(f.messages.getFirst().startsWith("StarGenesis 4.0.0-test"));
        f.messages.clear();
        f.run("help");
        assertEquals(2, f.brandCalls);
        assertEquals("StarGenesis - 玩家发明规则，世界检验发明。", f.messages.getFirst());
    }
    @Test void onlyStatusAndHelpBrandLinesUseTheOptionalHostRenderer() {
        var f = new Fixture();
        var rendered = new ArrayList<String>();
        f.brandSender = (recipient, text, authorized, active) -> {
            assertSame(f.player, recipient);
            assertTrue(authorized.getAsBoolean());
            assertTrue(active.getAsBoolean());
            rendered.add(text);
            return SENT;
        };
        f.run("status");
        assertEquals(1, rendered.size());
        assertTrue(rendered.getFirst().startsWith("StarGenesis 4.0.0-test"));
        assertEquals(10, f.messages.size());
        assertFalse(f.permissions.contains("stargenesis.textfx"));
        f.messages.clear();
        f.run("help");
        assertEquals(2, rendered.size());
        assertEquals("StarGenesis - 玩家发明规则，世界检验发明。", rendered.getLast());
        assertTrue(f.messages.getFirst().startsWith("/genesis status"));
        f.run("debug", "capabilities");
        f.run("lab", "start");
        assertEquals(2, rendered.size());
    }
    @Test void brandingReceivesSanitizedTextBeforeAnyHostCallback() {
        var f = new Fixture();
        f.version = "v\n§a\u202e\ud800" + "🙂".repeat(520);
        f.brandSender = (recipient, text, authorized, active) -> {
            assertEquals(text, CommandText.plainLine(text));
            assertEquals(512, text.codePointCount(0, text.length()));
            assertTrue(text.contains("�"));
            return FALLBACK;
        };
        f.run("status");
        assertEquals(1, f.brandCalls);
        assertEquals(11, f.messages.size());
    }
    @Test void brandFallbackRechecksOriginalPermissionsAndConnection() {
        for (String change : List.of("permission", "offline", "region", "reconnect", "host", "close")) {
            var f = new Fixture();
            f.brandSender = (recipient, text, authorized, active) -> {
                assertTrue(authorized.getAsBoolean());
                assertTrue(active.getAsBoolean());
                switch (change) {
                    case "permission" -> f.permissions.remove("stargenesis.status");
                    case "offline" -> f.online = false;
                    case "region" -> f.region = false;
                    case "reconnect" -> f.current = f.newPlayer();
                    case "host" -> f.enabled = false;
                    case "close" -> f.commands.close();
                    default -> throw new AssertionError(change);
                }
                if (!change.equals("permission")) assertFalse(active.getAsBoolean(), change);
                return FALLBACK;
            };
            f.run("status");
            assertEquals(1, f.brandCalls, change);
            assertEquals(0, f.statusReads, change);
            assertTrue(f.messages.isEmpty(), change);
        }
    }
    @Test void brandingContextChecksDoNotInvokePermissionCallbacks() {
        var f = new Fixture();
        f.brandSender = (recipient, text, authorized, active) -> {
            int reads = f.permissionReads;
            assertTrue(active.getAsBoolean());
            assertTrue(active.getAsBoolean());
            assertEquals(reads, f.permissionReads);
            assertTrue(authorized.getAsBoolean());
            assertTrue(f.permissionReads > reads);
            return FALLBACK;
        };
        f.run("status");
        assertEquals(11, f.messages.size());
    }
    @Test void aSentBrandLineContinuesWithoutAPlainTextRetry() {
        var f = new Fixture();
        f.brandSender = (recipient, text, authorized, active) -> SENT;
        f.run("status");
        assertEquals(1, f.brandCalls);
        assertEquals(10, f.messages.size());
        assertTrue(f.messages.getFirst().startsWith("Design schema=1"));
    }
    @Test void cancelledThrowingOrInvalidBrandHooksStopTheEntireResponse() {
        for (String failure : List.of("cancelled", "runtime", "linkage", "null")) {
            for (String command : List.of("status", "help")) {
                var f = new Fixture();
                f.brandSender = (recipient, text, authorized, active) -> switch (failure) {
                    case "cancelled" -> CANCELLED;
                    case "runtime" -> throw new IllegalStateException("connection closed after attempted delivery");
                    case "linkage" -> throw new NoSuchMethodError("renderer replaced");
                    case "null" -> null;
                    default -> throw new AssertionError(failure);
                };
                f.run(command);
                assertEquals(1, f.brandCalls, command + ":" + failure);
                assertEquals(0, f.statusReads, command + ":" + failure);
                assertEquals(0, f.sends, command + ":" + failure);
                assertTrue(f.messages.isEmpty(), command + ":" + failure);
            }
        }
    }
    @Test void aFailedBrandDeliveryStopsBeforeReadingOrSendingTheStatusBody() {
        var f = new Fixture();
        f.sendFailure = true;
        f.brandSender = (recipient, text, authorized, active) -> {
            try { recipient.sendMessage(text); }
            catch (IllegalStateException failure) { return CANCELLED; }
            throw new AssertionError("Expected a failed brand delivery");
        };
        f.run("status");
        assertEquals(1, f.brandCalls);
        assertEquals(1, f.sends);
        assertEquals(0, f.statusReads);
        assertTrue(f.messages.isEmpty());
    }
    @Test void aFailedPlainBrandFallbackStopsBeforeReadingTheStatusBody() {
        var f = new Fixture();
        f.sendFailure = true;
        f.run("status");
        assertEquals(1, f.brandCalls);
        assertEquals(1, f.sends);
        assertEquals(0, f.statusReads);
        assertTrue(f.messages.isEmpty());
    }
    @Test void deniedStatusDoesNotReachTheBrandHook() {
        var f = new Fixture();
        f.permissions.remove("stargenesis.status");
        f.run("status");
        assertEquals(0, f.brandCalls);
        assertEquals(1, f.messages.size());
        assertTrue(f.messages.getFirst().contains("permission denied"));
    }
    @Test void unknownCommandAndUnexpectedStatusArgumentsUseHelp() {
        var f = new Fixture(); f.run("unknown"); assertTrue(f.messages.getFirst().contains("玩家发明规则"));
        f.messages.clear(); f.run("status", "extra"); assertTrue(f.messages.getFirst().contains("玩家发明规则"));
    }
    @Test void providerFailureIsLoggedAndUsesFixedReply() {
        var f = new Fixture(); f.inspectionFailure = true;
        assertDoesNotThrow(() -> f.run("debug", "capabilities")); assertEquals(1, f.inspections);
        assertEquals(2, f.messages.size()); assertFalse(String.join("", f.messages).contains("secret-provider-path"));
    }
    @Test void delegateFailureIsContainedWithoutRepeatingCommand() {
        var f = new Fixture(); f.delegateFailure = true;
        assertDoesNotThrow(() -> f.run("lab", "start")); assertEquals(1, f.routes.size()); assertEquals(1, f.messages.size());
    }
    @Test void changingServerDuringResponseStopsFurtherLines() {
        var f = new Fixture(); f.afterSend = () -> f.sameServer = false; f.run("help"); assertEquals(1, f.messages.size());
    }
    @Test void consoleHelpAndInspectionRoutesRetainTheirSender() {
        var f = new Fixture(); assertTrue(f.commands.onCommand(f.console, null, "genesis", new String[]{"help"}));
        assertFalse(f.messages.isEmpty()); f.messages.clear();
        f.commands.onCommand(f.console, null, "genesis", new String[]{"recipe", "status"}); assertEquals(List.of("recipe:status"), f.routes);
        f.commands.onCommand(f.console, null, "genesis", new String[]{"design", "publishers", "list"}); assertEquals("publishers:list", f.routes.getLast());
    }
    @Test void consoleCannotDispatchPlayerOnlyRoutes() {
        var f = new Fixture();
        for (String route : List.of("lab", "blueprint", "program", "radio", "ecology", "factory", "arena", "design"))
            assertTrue(f.commands.onCommand(f.console, null, "genesis", new String[]{route}));
        assertTrue(f.routes.isEmpty()); assertEquals(8, f.messages.size());
    }
    @Test void consoleCompletionDoesNotOfferPlayerOnlyRoutes() {
        var f = new Fixture(); var result = f.commands.onTabComplete(f.console, null, "genesis", new String[]{""});
        assertTrue(result.containsAll(List.of("help", "status", "debug", "model", "item", "recipe", "settlement", "design")));
        assertFalse(result.contains("lab")); assertTrue(f.commands.onTabComplete(f.console, null, "genesis", new String[]{"arena", "match", "invite", ""}).isEmpty());
    }
    @Test void publisherOnlyUserCanDiscoverAndCompletePublisherCommands() {
        var f = new Fixture(); f.permissions.clear(); f.permissions.add("stargenesis.publishers");
        assertEquals(List.of("design"), f.complete("")); assertEquals(List.of("publishers"), f.complete("design", ""));
        assertEquals(List.of("publishers"), f.complete("design", "pu"));
        assertEquals(List.of("result", "status"), f.complete("design", "publishers", ""));
        assertTrue(f.complete("design", "install", "").isEmpty());
    }
    @Test void executionPermissionAllowsSettlementRouteWithoutInspectionPermission() {
        var f = new Fixture(); f.permissions.clear(); f.permissions.add("stargenesis.settlement.execute");
        assertEquals(List.of("settlement"), f.complete("")); f.run("settlement", "execution-status");
        assertEquals(List.of("settlement:execution-status"), f.routes);
    }
    @Test void recipeCompletionOffersOnlyCompatibleFamilies() {
        var f = new Fixture(); assertEquals(List.of("status", "list", "inspect"), f.complete("recipe", ""));
        assertEquals(List.of("POT"), f.complete("recipe", "list", "po"));
        assertEquals(List.of("ACCURATE", "FLEX", "POT"), f.complete("recipe", "inspect", "POT", ""));
        assertTrue(f.complete("recipe", "inspect", "invalid", "").isEmpty());
    }
    @Test void customRadioFieldsAndAcknowledgementsUseCurrentProfile() {
        var f = new Fixture(); assertEquals(List.of("fields", "contract"), f.complete("radio", "send", ""));
        assertEquals(List.of("test:signal", "test:service", "contract"), f.complete("radio", "send", "fields", ""));
        assertEquals(List.of("test:signal", "test:service"), f.complete("radio", "ack", f.id.toString(), "0", "1", "test:"));
        assertTrue(f.complete("radio", "ack", "test:").isEmpty());
    }
    @Test void completionIsCaseInsensitiveDistinctAndBounded() {
        var f = new Fixture(); f.completion = (route, args) -> java.util.stream.IntStream.range(0, 300).mapToObj(i -> "Result" + i).toList();
        assertEquals(128, f.complete("design", "rEs").size());
        f.completion = (route, args) -> java.util.Arrays.asList("result", "result", null, "bad\nvalue", "x".repeat(257));
        assertEquals(List.of("result"), f.complete("design", "res"));
    }
    @Test void managementSuggestionsDoNotGrantManagementOperations() {
        var f = new Fixture(); f.permissions.remove("stargenesis.factory.manage"); f.permissions.remove("stargenesis.arena.manage");
        assertFalse(f.complete("factory", "").contains("prune")); assertFalse(f.complete("factory", "").contains("reset"));
        assertFalse(f.complete("arena", "match", "").contains("prune"));
        assertTrue(f.complete("factory", "").contains("matches"));
    }
    @Test void authorCanDiscoverReviewStatusWithoutReviewerOperations() {
        var f = new Fixture(); f.permissions.remove("stargenesis.arena.review");
        assertEquals(List.of("status"), f.complete("arena", "review", ""));
        f.permissions.add("stargenesis.arena.review");
        assertEquals(List.of("pending", "status", "show", "approve", "reject"), f.complete("arena", "review", ""));
    }
    @Test void malformedInputNeverDispatchesOrThrows() {
        var f = new Fixture();
        for (String[] args : new String[][]{null, {null}, {"help", null}, {"a".repeat(4097)}, new String[65]}) {
            assertDoesNotThrow(() -> f.commands.onCommand(f.player, null, "genesis", args));
            assertEquals(List.of(), f.commands.onTabComplete(f.player, null, "genesis", args));
        }
        assertTrue(f.routes.isEmpty()); assertTrue(f.messages.isEmpty());
    }
    @Test void invitationCompletionUsesCopiedHostNames() {
        var f = new Fixture(); assertEquals(List.of("Bob"), f.complete("arena", "match", "invite", "b"));
        assertEquals(List.of("cedar", "ember"), f.complete("arena", "match", "invite", "Bob", ""));
    }
    @Test void existingBlueprintProgramAndArenaCompletionStillWorks() {
        var f = new Fixture(); assertTrue(f.complete("blueprint", "add", "node", "").contains("genesis:core"));
        assertEquals(List.of("on", "off"), f.complete("blueprint", "access", "public", ""));
        assertFalse(f.complete("program", "add", "node", "").isEmpty());
        assertEquals(List.of("width", "height", "duration", "units", "version"), f.complete("arena", "set", ""));
        assertEquals(List.of("1", "5", "10", "20"), f.complete("ecology", "step", ""));
    }
    @Test void closedRootCannotDispatchEvenWhilePluginIsEnabled() {
        var f = new Fixture(); f.commands.close(); f.commands.close();
        f.run("lab", "start"); f.run("help"); assertTrue(f.complete("").isEmpty());
        assertEquals(0, f.permissionReads); assertTrue(f.routes.isEmpty()); assertTrue(f.messages.isEmpty());
    }
    @Test void closeDuringFirstReplyPreventsFurtherProviderReads() {
        var f = new Fixture(); f.afterSend = f.commands::close;
        f.run("debug", "capabilities"); assertEquals(1, f.messages.size()); assertEquals(0, f.inspections);
    }
    @Test void closeDuringDelegatedCompletionDiscardsResults() {
        var f = new Fixture(); f.completion = (route, args) -> { f.commands.close(); return List.of("status"); };
        assertTrue(f.complete("design", "").isEmpty());
    }
    @Test void localConsoleRequiresItsGlobalThread() {
        var f = new Fixture(); f.region = false;
        f.commands.onCommand(f.console, null, "genesis", new String[]{"help"});
        assertTrue(f.messages.isEmpty()); assertEquals(0, f.permissionReads);
    }
    @Test void remoteConsoleCanInspectWithoutRegionThread() {
        var f = new Fixture(); f.region = false;
        var remote = proxy(org.bukkit.command.RemoteConsoleCommandSender.class, f::senderCall);
        assertTrue(f.commands.onCommand(remote, null, "genesis", new String[]{"recipe", "status"}));
        assertEquals(List.of("recipe:status"), f.routes);
    }

    static final class Fixture implements GenesisCommands.Host {
        final UUID id = new UUID(0, 1);
        final List<String> messages = new ArrayList<>(), routes = new ArrayList<>();
        final Set<String> permissions = new HashSet<>(List.of("stargenesis.help", "stargenesis.status", "stargenesis.debug",
                "stargenesis.lab", "stargenesis.blueprint", "stargenesis.program", "stargenesis.radio", "stargenesis.radio.manage",
                "stargenesis.ecology", "stargenesis.factory", "stargenesis.factory.manage", "stargenesis.arena", "stargenesis.arena.manage",
                "stargenesis.arena.review", "stargenesis.import", "stargenesis.publishers", "stargenesis.models", "stargenesis.items",
                "stargenesis.recipes", "stargenesis.settlement.inspect", "stargenesis.settlement.review", "stargenesis.settlement.execute",
                "stargenesis.settlement.migrate"));
        boolean enabled = true, online = true, region = true, sameServer = true, sendFailure, permissionFailure, inspectionFailure, delegateFailure;
        int permissionReads, sends, inspections, protocolReads, brandCalls, statusReads;
        String version = "4.0.0-test";
        Runnable afterSend = () -> { }, afterPermission = () -> { };
        final List<String> protocols = List.of("test:signal", "test:service");
        BiFunction<String, String[], List<String>> completion = (route, args) -> List.of("result", "status");
        BrandSender brandSender;
        final Server server;
        final Plugin plugin;
        Player player, current;
        ConsoleCommandSender console;
        final GenesisCommands commands;
        Fixture() {
            var logger = Logger.getAnonymousLogger(); logger.setUseParentHandlers(false);
            server = proxy(Server.class, (method, args) -> switch (method) {
                case "isOwnedByCurrentRegion" -> region && args[0] == player;
                case "getPlayer" -> online && id.equals(args[0]) ? current : null;
                case "isPrimaryThread", "isGlobalTickThread" -> region;
                case "getConsoleSender" -> console;
                default -> throw new AssertionError(method);
            });
            plugin = proxy(Plugin.class, (method, args) -> switch (method) {
                case "getServer" -> sameServer ? server : null;
                case "isEnabled" -> enabled;
                case "getLogger" -> logger;
                default -> throw new AssertionError(method);
            });
            player = newPlayer(); current = player;
            console = proxy(ConsoleCommandSender.class, this::senderCall);
            commands = new GenesisCommands(this);
        }
        Player newPlayer() { return proxy(Player.class, this::senderCall); }
        Object senderCall(String method, Object[] args) {
            return switch (method) {
                case "getUniqueId" -> id;
                case "getServer" -> server;
                case "isOnline" -> online;
                case "getName" -> "Alice";
                case "hasPermission" -> { permissionReads++; if (permissionFailure) throw new IllegalStateException("private permission");
                    boolean allowed = permissions.contains(args[0]); afterPermission.run(); yield allowed; }
                case "sendMessage" -> { sends++; if (sendFailure) throw new IllegalStateException("private send");
                    assertEquals(1, args.length); messages.add((String) args[0]); afterSend.run(); yield null; }
                default -> throw new AssertionError("Unexpected sender access: " + method);
            };
        }
        void run(String... args) { assertTrue(commands.onCommand(player, null, "genesis", args)); }
        List<String> complete(String... args) { return commands.onTabComplete(player, null, "genesis", args); }
        public Plugin plugin() { return plugin; }
        public boolean handle(String route, CommandSender sender, String[] args) {
            routes.add(route + ":" + String.join(",", args)); if (delegateFailure) throw new IllegalStateException("private dispatch"); return true;
        }
        public List<String> complete(String route, CommandSender sender, String[] args) { return completion.apply(route, args); }
        public String version() { return version; }
        public SimulationBudget budget() { return new SimulationBudget(64, 4, 8, 20, 9, 16); }
        public long stepDuration() { return 100; }
        public boolean labAvailable() { statusReads++; return true; }
        public String labAvailabilityReason() { statusReads++; return "PAPER_VIRTUAL_INVENTORY_LAB"; }
        public boolean settlementEnabled() { statusReads++; return false; }
        public List<IntegrationStatus> statuses() { statusReads++; return List.of(); }
        public List<IntegrationStatus> inspectCapabilities() { inspections++; if (inspectionFailure) throw new IllegalStateException("secret-provider-path"); return List.of(); }
        public List<String> radioProtocols() { protocolReads++; return protocols; }
        public List<String> playerNames(Player viewer) { return List.of("Alice", "Bob"); }
        public NotificationResult sendBrandLine(CommandSender sender, String text, BooleanSupplier authorized, BooleanSupplier active) {
            brandCalls++;
            return brandSender == null ? GenesisCommands.Host.super.sendBrandLine(sender, text, authorized, active)
                    : brandSender.send(sender, text, authorized, active);
        }
    }
    interface BrandSender { NotificationResult send(CommandSender sender, String text, BooleanSupplier authorized, BooleanSupplier active); }
    interface Call { Object invoke(String method, Object[] args) throws Throwable; }
    @SuppressWarnings("unchecked") static <T> T proxy(Class<T> type, Call call) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) return switch (method.getName()) {
                case "toString" -> type.getSimpleName() + " proxy";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> throw new AssertionError(method);
            };
            return call.invoke(method.getName(), args == null ? new Object[0] : args);
        });
    }
}
