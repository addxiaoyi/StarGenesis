package dev.stargenesis.paper.integration;

import dev.stargenesis.integrations.*;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.function.BiFunction;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class CatalogCommandAuthorizationTest {
    enum Kind { MODEL, ITEM, RECIPE }
    private final UUID owner = new UUID(0, 1);
    private boolean allowed = true, online = true, owned = true, enabled = true;
    private boolean permissionFails, replyFails;
    private int lookups, reads, replies, statusReads, inventories, stacks, captures;
    private String providerName = "provider";
    private Runnable duringLookup = () -> {}, duringRead = () -> {}, afterReply = () -> {}, duringStatus = () -> {};
    private Runnable duringInventory = () -> {}, duringStack = () -> {}, duringCapture = () -> {};
    private final List<String> messages = new ArrayList<>();
    private Player current;
    private final Server server = proxy(Server.class, (name, args) -> switch (name) {
        case "isOwnedByCurrentRegion" -> owned;
        case "getPlayer" -> { assertEquals(owner, args[0]); yield current; }
        case "getServicesManager" -> this.services;
        default -> throw new AssertionError(name);
    });
    private final Plugin plugin = proxy(Plugin.class, (name, args) -> switch (name) {
        case "isEnabled" -> enabled;
        case "getServer" -> server;
        default -> throw new AssertionError(name);
    });
    private final PlayerInventory inventory = proxy(PlayerInventory.class, (name, args) -> {
        assertEquals("getItemInMainHand", name); stacks++; duringStack.run(); return null;
    });
    private final Player player = player();
    private final ItemStackBridge bridge = proxy(ItemStackBridge.class, (name, args) -> {
        assertEquals("capture", name); captures++; duringCapture.run(); return payload();
    });
    private RegisteredServiceProvider<ItemStackBridge> registration = registration();
    private final ServicesManager services = proxy(ServicesManager.class, (name, args) -> {
        assertEquals("getRegistration", name); assertEquals(ItemStackBridge.class, args[0]);
        lookups++; duringLookup.run(); return registration;
    });
    { current = player; }

    private Player player() {
        return proxy(Player.class, (name, args) -> switch (name) {
            case "getServer" -> server;
            case "getUniqueId" -> owner;
            case "isOnline" -> online;
            case "hasPermission" -> {
                if (permissionFails) throw new IllegalStateException("permissions unavailable");
                yield allowed;
            }
            case "sendMessage" -> {
                replies++; if (replyFails) throw new IllegalStateException("connection closed");
                messages.add((String) args[0]); afterReply.run(); yield null;
            }
            case "getInventory" -> { inventories++; duringInventory.run(); yield inventory; }
            default -> throw new AssertionError(name);
        });
    }

    private RegisteredServiceProvider<ItemStackBridge> registration() {
        return new RegisteredServiceProvider<>(ItemStackBridge.class, bridge, ServicePriority.Normal, plugin);
    }

    private <T> T catalog(Class<T> type) {
        return proxy(type, (name, args) -> switch (name) {
            case "integrationId" -> { statusReads++; duringStatus.run(); yield providerName; }
            case "loadedModels", "loadedItems" -> { statusReads++; duringStatus.run(); yield 1; }
            case "summary" -> {
                statusReads++; duringStatus.run();
                var counts = new EnumMap<RecipeCatalog.Appliance, Integer>(RecipeCatalog.Appliance.class);
                for (var appliance : RecipeCatalog.Appliance.values()) counts.put(appliance, appliance == RecipeCatalog.Appliance.POT ? 1 : 0);
                yield new RecipeCatalog.Summary(1, counts);
            }
            case "inspect" -> {
                reads++; duringRead.run();
                if (type == ModelCatalog.class) yield Optional.of(new ModelCatalog.ModelInfo("cube", 1, 1, 1, 1, List.of("idle")));
                if (type == ItemCatalog.class) yield Optional.of(new ItemCatalog.Definition("test:item", "minecraft:stone", false, List.of("test:tag")));
                yield Optional.of(new RecipeCatalog.Definition((RecipeCatalog.Key) args[0], Map.of("input", "test:item")));
            }
            default -> throw new AssertionError(name);
        });
    }

    private <T> T lookup(Class<T> type) { lookups++; duringLookup.run(); return catalog(type); }

    private void query(Kind kind, boolean status) {
        boolean handled = switch (kind) {
            case MODEL -> new ModelCatalogController(plugin, () -> lookup(ModelCatalog.class))
                    .handle(player, status ? new String[]{"status"} : new String[]{"inspect", "cube"});
            case ITEM -> new ItemCatalogController(plugin, () -> lookup(ItemCatalog.class))
                    .handle(player, status ? new String[]{"status"} : new String[]{"inspect", "test:item"});
            case RECIPE -> new RecipeCatalogController(plugin, () -> lookup(RecipeCatalog.class))
                    .handle(player, status ? new String[]{"status"} : new String[]{"inspect", "POT", "FLEX", "test:item"});
        };
        assertTrue(handled);
    }
    private void query(Kind kind) { query(kind, false); }
    private void held() { assertTrue(new ItemCatalogController(plugin, () -> { throw new AssertionError(); }).handle(player, new String[]{"held"})); }

    @ParameterizedTest @EnumSource(Kind.class) void authorizedOriginalConnectionReceivesMetadata(Kind kind) {
        query(kind); assertEquals(1, lookups); assertEquals(1, reads); assertEquals(2, messages.size());
    }
    @ParameterizedTest @EnumSource(Kind.class) void revocationDuringReadSuppressesTheSnapshot(Kind kind) {
        duringRead = () -> allowed = false; query(kind); assertEquals(1, reads); assertTrue(messages.isEmpty());
    }
    @ParameterizedTest @EnumSource(Kind.class) void revocationAndReadFailureCannotProduceAnErrorReply(Kind kind) {
        duringRead = () -> { allowed = false; throw new NoSuchMethodError("provider changed"); };
        query(kind); assertEquals(1, reads); assertTrue(messages.isEmpty());
    }
    @ParameterizedTest @EnumSource(Kind.class) void disconnectDuringLookupPreventsProviderRead(Kind kind) {
        duringLookup = () -> online = false; query(kind); assertEquals(0, reads); assertTrue(messages.isEmpty());
    }
    @ParameterizedTest @EnumSource(Kind.class) void sameUuidReconnectCannotReceiveTheOldSnapshot(Kind kind) {
        duringRead = () -> current = player(); query(kind); assertEquals(1, reads); assertTrue(messages.isEmpty());
    }
    @ParameterizedTest @EnumSource(Kind.class) void wrongRegionDoesNotReachPermissionsOrServices(Kind kind) {
        owned = false; permissionFails = true; query(kind); assertEquals(0, lookups); assertEquals(0, replies);
    }
    @ParameterizedTest @EnumSource(Kind.class) void disconnectAfterFirstReplyStopsTheRemainingLines(Kind kind) {
        afterReply = () -> online = false; query(kind); assertEquals(1, messages.size());
    }
    @ParameterizedTest @EnumSource(Kind.class) void failedDeliveryIsNotRetriedAsAProviderError(Kind kind) {
        replyFails = true; query(kind); assertEquals(1, replies); assertEquals(1, reads);
    }
    @ParameterizedTest @EnumSource(Kind.class) void hostDisableDuringReadSuppressesResults(Kind kind) {
        duringRead = () -> enabled = false; query(kind); assertEquals(1, reads); assertTrue(messages.isEmpty());
    }
    @ParameterizedTest @EnumSource(Kind.class) void permissionFailureDoesNotEscapeOrReadTheProvider(Kind kind) {
        permissionFails = true; assertDoesNotThrow(() -> query(kind)); assertEquals(0, lookups); assertEquals(0, reads);
    }
    @ParameterizedTest @EnumSource(Kind.class) void statusCallbacksCannotReadAgainAfterRevocation(Kind kind) {
        duringStatus = () -> allowed = false; query(kind, true); assertEquals(1, statusReads); assertTrue(messages.isEmpty());
    }
    @ParameterizedTest @EnumSource(Kind.class) void providerTextIsPlainAndBoundedWithoutSplittingCodePoints(Kind kind) {
        providerName = "\n\r\u202e\u2028§" + "🚀".repeat(1024); query(kind, true);
        String first = messages.getFirst(); assertEquals(512, first.codePointCount(0, first.length()));
        assertTrue(first.endsWith("…"));
        assertFalse(first.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                || Character.getType(c) == Character.LINE_SEPARATOR || c == '§' || Character.getType(c) == Character.SURROGATE));
    }

    @ParameterizedTest @EnumSource(Kind.class) void aCompleteLineAtTheLimitKeepsItsFinalCharacter(Kind kind) {
        String prefix = switch (kind) {
            case MODEL -> "模型查询可用 · provider=";
            case ITEM -> "物品桥接可用 · provider=";
            case RECIPE -> "配方桥接可用 · provider=";
        };
        String suffix = " · loaded=1";
        providerName = "a".repeat(512 - prefix.length() - suffix.length() - 1) + "🚀";
        query(kind, true);
        assertEquals(prefix + providerName + suffix, messages.getFirst());
        assertEquals(512, messages.getFirst().codePointCount(0, messages.getFirst().length()));
    }

    @ParameterizedTest @EnumSource(Kind.class) void malformedProviderTextIsReplacedWithoutDamagingValidPairs(Kind kind) {
        providerName = "before\uD800middle\uDC00after🚀";
        query(kind, true);
        assertTrue(messages.getFirst().contains("before\uFFFDmiddle\uFFFDafter🚀"));
        assertFalse(messages.getFirst().codePoints().anyMatch(c -> Character.getType(c) == Character.SURROGATE));
    }

    @Test void heldSnapshotUsesTheOriginalRegistrationWithoutInventoryWrites() {
        held(); assertEquals(1, inventories); assertEquals(1, stacks); assertEquals(1, captures);
        assertEquals(1, messages.size()); assertTrue(messages.getFirst().contains("sha256="));
    }
    @Test void permissionLostWhileFindingHeldBridgePreventsInventoryAccess() {
        duringLookup = () -> allowed = false; held();
        assertEquals(0, inventories); assertEquals(0, captures); assertTrue(messages.isEmpty());
    }
    @Test void permissionLostWhileGettingInventoryPreventsReadingTheStack() {
        duringInventory = () -> allowed = false; held();
        assertEquals(1, inventories); assertEquals(0, stacks); assertEquals(0, captures); assertTrue(messages.isEmpty());
    }
    @Test void replacingHeldBridgeWhileReadingStackPreventsCapture() {
        duringStack = () -> registration = registration(); held();
        assertEquals(1, stacks); assertEquals(0, captures); assertEquals(1, messages.size());
        assertFalse(messages.getFirst().contains("sha256="));
    }
    @Test void permissionLostDuringCaptureSuppressesTheHeldSnapshot() {
        duringCapture = () -> allowed = false; held();
        assertEquals(1, captures); assertTrue(messages.isEmpty());
    }
    @Test void replacingHeldBridgeDuringCaptureRejectsItsReturnedSnapshot() {
        duringCapture = () -> registration = registration(); held();
        assertEquals(1, captures); assertEquals(1, messages.size()); assertFalse(messages.getFirst().contains("sha256="));
    }

    private static ItemPayload payload() {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new GZIPOutputStream(bytes))) {
            out.writeByte(10); out.writeUTF("");
            out.writeByte(3); out.writeUTF("DataVersion"); out.writeInt(4671);
            out.writeByte(8); out.writeUTF("id"); out.writeUTF("minecraft:stone"); out.writeByte(0);
        } catch (java.io.IOException failure) { throw new AssertionError(failure); }
        return new ItemPayload("minecraft:stone", false, 1, bytes.toByteArray());
    }
    private static <T> T proxy(Class<T> type, BiFunction<String,Object[],Object> call) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (ignored, method, args) -> call.apply(method.getName(), args)));
    }
}
