package dev.stargenesis.paper.farmersdelight;

import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class FarmersDelightControllerTest {
    private boolean allowed = true, enabled = true, primary = true, online = true, owned = true;
    private String platform = "Paper", minecraft = "1.21.11";
    private int lookups, reads, replies, contextReads;
    private Runnable onLookup = () -> {}, onRead = () -> {}, onReply = () -> {}, onPermission = () -> {}, onCurrent = () -> {};
    private Runnable onContext = () -> {};
    private boolean replyFails, providerCurrent = true;
    private Player connected;
    private final List<String> messages = new ArrayList<>();
    private final UUID owner = new UUID(0, 3);
    private final Server server = proxy(Server.class, (name, args) -> switch (name) {
        case "isPrimaryThread" -> primary;
        case "getName" -> platform;
        case "getMinecraftVersion" -> { contextReads++; onContext.run(); yield minecraft; }
        case "isOwnedByCurrentRegion" -> owned;
        case "getPlayer" -> { assertEquals(owner, args[0]); yield connected; }
        default -> throw new AssertionError(name);
    });
    private final Plugin plugin = proxy(Plugin.class, (name, args) -> switch (name) {
        case "getServer" -> server;
        case "isEnabled" -> enabled;
        default -> throw new AssertionError(name);
    });
    private final CommandSender sender = proxy(CommandSender.class, this::senderCall);
    private final Player player = player();
    { connected = player; }

    private Object senderCall(String name, Object[] args) {
        return switch (name) {
            case "getServer" -> server;
            case "hasPermission" -> { assertEquals(FarmersDelightController.PERMISSION, args[0]); onPermission.run(); yield allowed; }
            case "sendMessage" -> {
                replies++;
                if (replyFails) throw new IllegalStateException("closed");
                messages.add((String) args[0]); onReply.run(); yield null;
            }
            default -> throw new AssertionError(name);
        };
    }

    private Player player() {
        return proxy(Player.class, (name, args) -> switch (name) {
            case "getUniqueId" -> owner;
            case "isOnline" -> online;
            default -> senderCall(name, args);
        });
    }

    private FarmersDelightCatalog catalog(List<String> ids, Optional<FarmersDelightCatalog.Definition> definition) {
        return new FarmersDelightCatalog() {
            private void read() { reads++; onRead.run(); }
            public Summary summary() { read(); return new Summary(2, 3); }
            public List<String> ids(Family family) { read(); return ids; }
            public Optional<Definition> inspect(Family family, String id) { read(); return definition; }
            public void requireCurrent() {
                onCurrent.run();
                if (!providerCurrent) throw new IllegalStateException("Provider changed");
            }
        };
    }

    private FarmersDelightController controller(FarmersDelightCatalog catalog) {
        return new FarmersDelightController(plugin, () -> { lookups++; onLookup.run(); return catalog; });
    }

    @Test void deniedAndMalformedCommandsDoNotDiscoverTheProvider() {
        var controller = controller(null);
        allowed = false; controller.handle(sender, new String[]{"status"}); allowed = true;
        for (String[] args : List.of(new String[0], new String[]{"unknown"}, new String[]{"status", "extra"},
                new String[]{"list", "unknown"}, new String[]{"list", "cooking_pot", "0"},
                new String[]{"list", "cutting_board", "129"}, new String[]{"inspect", "cutting_board", "unsafe\nid"}))
            controller.handle(sender, args);
        assertEquals(0, lookups); assertTrue(messages.getFirst().contains("permission denied"));
    }

    @Test void statusNamesTheLimitedMetadataContract() {
        controller(catalog(List.of(), Optional.empty())).handle(sender, new String[]{"status"});
        assertEquals(1, reads); assertEquals(3, messages.size());
        assertTrue(messages.getFirst().contains("api=4"));
        assertTrue(messages.getLast().contains("无原子配方快照保证"));
    }

    @Test void listsAreSortedByProviderAndPagedWithoutMoreThanSixteenIds() {
        List<String> ids = IntStream.range(0, 2048).mapToObj(index -> "test:r" + index).toList();
        controller(catalog(ids, Optional.empty())).handle(sender, new String[]{"list", "cooking_pot", "2"});
        assertEquals(17, messages.size()); assertEquals("test:r16", messages.get(1)); assertEquals("test:r31", messages.getLast());
    }

    @Test void absentRecipeIsReportedWithoutItemCreation() {
        controller(catalog(List.of(), Optional.empty())).handle(sender, new String[]{"inspect", "cutting_board", "missing"});
        assertEquals(1, reads); assertEquals(1, messages.size()); assertTrue(messages.getFirst().contains("尚未加载"));
    }

    @Test void inspectOutputsOnlyBoundedPlainMetadata() {
        var definition = new FarmersDelightCatalog.Definition("test:one", FarmersDelightCatalog.Family.COOKING_POT,
                List.of("\n§\u202e\ud800" + "🚀".repeat(600)), List.of(), null,
                List.of(new FarmersDelightCatalog.Item("test:dish", "minecraft:bread", 2)), 80, 1.5, "meals");
        controller(catalog(List.of(), Optional.of(definition))).handle(sender, new String[]{"inspect", "cooking_pot", "test:one"});
        assertEquals(8, messages.size());
        for (String line : messages) {
            assertTrue(line.codePointCount(0, line.length()) <= 512);
            assertFalse(line.codePoints().anyMatch(point -> Character.isISOControl(point) || point == '§'
                    || Character.getType(point) == Character.FORMAT || Character.getType(point) == Character.SURROGATE));
        }
        assertTrue(messages.getLast().contains("不含完整"));
    }

    @Test void commandRetainsItsRequestWhenContextPermissionOrCatalogLookupRewritesTheOriginalArguments() {
        for (String callback : List.of("context", "permission", "catalog")) {
            String[] args = {"inspect", "cooking_pot", "test:one"};
            Runnable rewrite = () -> { args[0] = "list"; args[1] = "cutting_board"; args[2] = "2"; };
            onContext = callback.equals("context") ? rewrite : () -> {};
            onPermission = callback.equals("permission") ? rewrite : () -> {};
            onLookup = callback.equals("catalog") ? rewrite : () -> {};
            var inspected = new ArrayList<String>();
            var catalog = new FarmersDelightCatalog() {
                public Summary summary() { throw new AssertionError("Unexpected summary"); }
                public List<String> ids(Family family) { throw new AssertionError("Unexpected list"); }
                public Optional<Definition> inspect(Family family, String id) {
                    inspected.add(family.token() + "/" + id);
                    return Optional.empty();
                }
                public void requireCurrent() {}
            };
            messages.clear();
            assertTrue(controller(catalog).handle(sender, args));
            assertArrayEquals(new String[]{"list", "cutting_board", "2"}, args, callback);
            assertEquals(List.of("cooking_pot/test:one"), inspected, callback);
            assertEquals(List.of("配方尚未加载：test:one"), messages, callback);
        }
    }

    @Test void completionRetainsItsOriginalPrefixWhenContextOrPermissionRewritesTheArguments() {
        var controller = controller(null);
        for (String callback : List.of("context", "permission")) {
            String[] args = {"inspect", "co"};
            Runnable rewrite = () -> { args[0] = "status"; args[1] = "cu"; };
            onContext = callback.equals("context") ? rewrite : () -> {};
            onPermission = callback.equals("permission") ? rewrite : () -> {};
            assertEquals(List.of("cooking_pot"), controller.complete(sender, args), callback);
            assertArrayEquals(new String[]{"status", "cu"}, args, callback);
        }
        assertEquals(0, lookups);
    }

    @Test void permissionLossDuringLookupPreventsReading() {
        onLookup = () -> allowed = false;
        controller(catalog(List.of(), Optional.empty())).handle(sender, new String[]{"status"});
        assertEquals(0, reads); assertTrue(messages.isEmpty());
    }

    @Test void permissionLossDuringReadSuppressesEveryOutput() {
        onRead = () -> allowed = false;
        controller(catalog(List.of(), Optional.empty())).handle(sender, new String[]{"status"});
        assertEquals(1, reads); assertTrue(messages.isEmpty());
    }

    @Test void reconnectCannotReceiveThePriorConnectionsRead() {
        onRead = () -> connected = player();
        controller(catalog(List.of(), Optional.empty())).handle(player, new String[]{"status"});
        assertEquals(1, reads); assertTrue(messages.isEmpty());
    }

    @Test void revocationAfterHeaderSuppressesRemainingLines() {
        onReply = () -> allowed = false;
        controller(catalog(List.of("one", "two"), Optional.empty())).handle(sender, new String[]{"list", "cutting_board"});
        assertEquals(1, messages.size());
    }

    @Test void providerRevocationAfterHeaderSuppressesRemainingLines() {
        onReply = () -> providerCurrent = false;
        controller(catalog(List.of("one", "two"), Optional.empty())).handle(sender, new String[]{"list", "cutting_board"});
        assertEquals(1, messages.size());
    }

    @Test void finalPermissionCallbackCannotRevokeTheProviderAfterItsLastValidation() {
        var permissions = new AtomicInteger();
        var firstReplyPermission = new AtomicInteger();
        var controller = controller(catalog(List.of(), Optional.empty()));
        onPermission = () -> permissions.incrementAndGet();
        onReply = () -> firstReplyPermission.compareAndSet(0, permissions.get());
        controller.handle(sender, new String[]{"status"});
        assertEquals(3, messages.size());
        assertTrue(firstReplyPermission.get() > 0);
        messages.clear(); permissions.set(0); replies = 0;
        onReply = () -> { };
        onPermission = () -> {
            if (permissions.incrementAndGet() == firstReplyPermission.get()) providerCurrent = false;
        };
        controller.handle(sender, new String[]{"status"});
        assertFalse(providerCurrent);
        assertTrue(messages.isEmpty());
        assertEquals(0, replies);
    }

    @Test void finalContextCallbackCannotRevokeTheProviderBeforeDelivery() {
        var controller = controller(catalog(List.of(), Optional.empty()));
        int finalContext = firstReplyContext(controller);
        onContext = () -> {
            if (contextReads == finalContext) providerCurrent = false;
        };
        controller.handle(sender, new String[]{"status"});
        assertFalse(providerCurrent);
        assertEquals(0, replies);
        assertTrue(messages.isEmpty());
    }

    @Test void finalContextReentryCannotPublishAnInvalidatedInvocation() {
        var controller = controller(catalog(List.of(), Optional.empty()));
        int finalContext = firstReplyContext(controller);
        onContext = () -> {
            if (contextReads == finalContext) controller.handle(sender, new String[]{"status"});
        };
        controller.handle(sender, new String[]{"status"});
        assertEquals(0, replies);
        assertTrue(messages.isEmpty());
    }

    @Test void finalContextClosureCannotPublishThePriorRead() {
        var controller = controller(catalog(List.of(), Optional.empty()));
        int finalContext = firstReplyContext(controller);
        onContext = () -> {
            if (contextReads == finalContext) controller.close();
        };
        controller.handle(sender, new String[]{"status"});
        assertEquals(0, replies);
        assertTrue(messages.isEmpty());
    }

    private int firstReplyContext(FarmersDelightController controller) {
        var first = new AtomicInteger();
        onReply = () -> first.compareAndSet(0, contextReads);
        controller.handle(sender, new String[]{"status"});
        assertEquals(3, messages.size());
        assertTrue(first.get() > 0);
        messages.clear(); replies = 0; contextReads = 0;
        onReply = () -> {};
        return first.get();
    }

    @Test void reentrantLookupInvalidatesTheOuterInvocationAndFinallyAllowsAnotherCommand() {
        var controller = controller(catalog(List.of(), Optional.empty()));
        onLookup = () -> controller.handle(sender, new String[]{"status"});
        controller.handle(sender, new String[]{"status"});
        assertEquals(1, lookups); assertEquals(0, reads); assertTrue(messages.isEmpty());
        onLookup = () -> { };
        controller.handle(sender, new String[]{"status"});
        assertEquals(2, lookups); assertEquals(1, reads); assertEquals(3, messages.size());
    }

    @Test void reentrantReadAndProviderValidationCannotPublishOuterResults() {
        for (boolean validation : List.of(false, true)) {
            var controller = controller(catalog(List.of(), Optional.empty()));
            Runnable reenter = () -> controller.handle(sender, new String[]{"status"});
            if (validation) onCurrent = reenter; else onRead = reenter;
            controller.handle(sender, new String[]{"status"});
            assertTrue(messages.isEmpty());
            onCurrent = () -> { }; onRead = () -> { };
        }
        assertEquals(2, reads); assertEquals(2, lookups);
    }

    @Test void reentrantCompletionAndPermissionCallbacksInvalidateTheOuterCommand() {
        var controller = controller(catalog(List.of(), Optional.empty()));
        onRead = () -> assertTrue(controller.complete(sender, new String[]{""}).isEmpty());
        controller.handle(sender, new String[]{"status"});
        assertTrue(messages.isEmpty());
        onRead = () -> { };
        onPermission = () -> controller.handle(sender, new String[]{"status"});
        assertTrue(controller.complete(sender, new String[]{""}).isEmpty());
        assertEquals(1, reads); assertEquals(1, lookups);
    }

    @Test void reentryDuringDeliveryStopsTheOuterResponseAfterItsFirstLine() {
        var controller = controller(catalog(List.of("one", "two"), Optional.empty()));
        onReply = () -> controller.handle(sender, new String[]{"status"});
        controller.handle(sender, new String[]{"list", "cutting_board"});
        assertEquals(1, messages.size()); assertEquals(1, reads); assertEquals(1, lookups);
    }

    @Test void failedDeliveryIsContainedWithoutRetry() {
        replyFails = true;
        assertDoesNotThrow(() -> controller(catalog(List.of(), Optional.empty())).handle(sender, new String[]{"status"}));
        assertEquals(1, replies);
    }

    @Test void hostShutdownDuringReadSuppressesOutput() {
        onRead = () -> enabled = false;
        controller(catalog(List.of(), Optional.empty())).handle(sender, new String[]{"status"});
        assertEquals(1, reads); assertTrue(messages.isEmpty());
    }

    @Test void unsupportedPlatformWrongThreadAndWrongRegionNeverRead() {
        var controller = controller(catalog(List.of(), Optional.empty()));
        platform = "Folia"; controller.handle(sender, new String[]{"status"});
        platform = "Paper"; minecraft = "1.21.10"; controller.handle(sender, new String[]{"status"});
        minecraft = "1.21.11"; primary = false; controller.handle(sender, new String[]{"status"});
        primary = true; owned = false; controller.handle(player, new String[]{"status"});
        assertEquals(0, lookups); assertEquals(0, replies);
    }

    @Test void closePreventsFutureQueriesAndCompletion() {
        var controller = controller(null); controller.close();
        controller.handle(sender, new String[]{"status"});
        assertEquals(List.of(), controller.complete(sender, new String[]{""})); assertEquals(0, lookups);
    }

    @Test void completionIsStaticAuthorizedAndDoesNotDiscoverTheProvider() {
        var controller = controller(null);
        assertEquals(List.of("status"), controller.complete(sender, new String[]{"st"}));
        assertEquals(List.of("cooking_pot", "cutting_board"), controller.complete(sender, new String[]{"inspect", "c"}));
        assertEquals(List.of(), controller.complete(sender, new String[]{"inspect", "cooking_pot", ""}));
        allowed = false; assertEquals(List.of(), controller.complete(sender, new String[]{""}));
        assertEquals(0, lookups);
    }

    @Test void recipeIdsAcceptUpstreamBareIdsAndRejectUnboundedOrControlText() {
        assertEquals("rice_soup", FarmersDelightCatalog.requireId("rice_soup"));
        assertEquals("farmersdelight:rice", FarmersDelightCatalog.requireId("farmersdelight:rice"));
        assertThrows(IllegalArgumentException.class, () -> FarmersDelightCatalog.requireId("x".repeat(257)));
        assertThrows(IllegalArgumentException.class, () -> FarmersDelightCatalog.requireId("rice\ncommand"));
    }

    @Test void eachCommandFindsTheProviderAgainAfterAnUnavailableCall() {
        var attempts = new AtomicInteger();
        var controller = new FarmersDelightController(plugin, () -> {
            if (attempts.incrementAndGet() == 1) throw new NoSuchMethodError("old provider");
            return catalog(List.of(), Optional.empty());
        });
        controller.handle(sender, new String[]{"status"}); controller.handle(sender, new String[]{"status"});
        assertEquals(2, attempts.get()); assertEquals(1, reads); assertTrue(messages.getFirst().contains("NoSuchMethodError"));
    }

    private static <T> T proxy(Class<T> type, BiFunction<String, Object[], Object> operation) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (ignored, method, args) -> operation.apply(method.getName(), args)));
    }
}
