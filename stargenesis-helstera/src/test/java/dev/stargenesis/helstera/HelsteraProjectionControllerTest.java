package dev.stargenesis.helstera;

import dev.stargenesis.integrations.*;
import org.bukkit.*;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.*;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.*;
import java.util.function.BiFunction;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class HelsteraProjectionControllerTest {
    private final UUID owner = new UUID(0, 1), worldId = new UUID(0, 2);
    private boolean allowed = true, online = true, enabled = true, primary = true, paper = true, sourceEnabled = true;
    private boolean stopFails, statusFails, cancelFails, closeFails;
    private int starts, updates, stops, closes, cancels, reads, registrations;
    private Runnable duringSnapshot = () -> {}, duringStart = () -> {}, duringUpdate = () -> {};
    private Runnable duringProviderCheck = () -> {};
    private Optional<LabProjectionSource.Frame> frame = Optional.of(new LabProjectionSource.Frame("session", "lab", 0, 2, 2,
            List.of(new LabProjectionSource.Agent(new UUID(0, 3), 0, 0))));
    private final List<String> messages = new ArrayList<>();
    private final Map<UUID, EntityProjection.Status> statuses = new HashMap<>();
    private final Logger logger = Logger.getAnonymousLogger();
    private World currentWorld = world(worldId);
    private Player player = player();
    private final LabProjectionSource source = id -> { assertEquals(owner, id); reads++; duringSnapshot.run(); return frame; };
    private final Plugin providerPlugin = proxy(Plugin.class, (name, args) -> switch (name) {
        case "isEnabled" -> { duringProviderCheck.run(); yield sourceEnabled; }
        default -> throw new AssertionError(name);
    });
    private RegisteredServiceProvider<LabProjectionSource> registration = registration(source);
    private final ServicesManager services = proxy(ServicesManager.class, (name, args) -> {
        assertEquals("getRegistration", name); assertEquals(LabProjectionSource.class, args[0]);
        registrations++; return registration;
    });
    private final Server server = proxy(Server.class, (name, args) -> switch (name) {
        case "getServicesManager" -> services;
        case "getPlayer" -> args[0].equals(owner) ? player : null;
        case "isPrimaryThread" -> primary;
        case "getName" -> paper ? "Paper" : "Folia";
        case "getMinecraftVersion" -> "1.21.11";
        default -> throw new AssertionError(name);
    });
    private final Plugin plugin = proxy(Plugin.class, (name, args) -> switch (name) {
        case "getServer" -> server;
        case "isEnabled" -> enabled;
        case "getLogger" -> logger;
        default -> throw new AssertionError(name);
    });
    private final BukkitTask task = proxy(BukkitTask.class, (name, args) -> {
        assertEquals("cancel", name); cancels++; if (cancelFails) throw new IllegalStateException("cancel failed"); return null;
    });
    private final EntityProjection projection = new EntityProjection() {
        public String integrationId() { return "helstera"; }
        public AdapterVerification verify(InstalledPlugin plugin) { throw new AssertionError(); }
        public void start(UUID id, String model, Anchor at, LabProjectionSource.Frame value) {
            starts++; statuses.put(id, new Status(value.sessionId(), model, value.tick(), 1, 2, false)); duringStart.run();
        }
        public void update(UUID id, LabProjectionSource.Frame value) { updates++; duringUpdate.run(); }
        public void stop(UUID id) { stops++; if (stopFails) throw new IllegalStateException("cleanup failed"); statuses.remove(id); }
        public Optional<Status> status(UUID id) { if (statusFails) throw new IllegalStateException("status failed"); return Optional.ofNullable(statuses.get(id)); }
        public int reservedEntities() { return statuses.size() * 2; }
        public void close() { closes++; if (closeFails) throw new IllegalStateException("close failed"); statuses.clear(); }
    };
    private final HelsteraProjectionController controller = new HelsteraProjectionController(plugin, projection, task);

    private RegisteredServiceProvider<LabProjectionSource> registration(LabProjectionSource value) {
        return new RegisteredServiceProvider<>(LabProjectionSource.class, value, ServicePriority.Normal, providerPlugin);
    }
    private World world(UUID id) { return proxy(World.class, (name, args) -> {
        assertEquals("getUID", name); return id;
    }); }
    private Player player() { return proxy(Player.class, (name, args) -> switch (name) {
        case "getUniqueId" -> owner;
        case "hasPermission" -> { assertEquals("stargenesis.projection", args[0]); yield allowed; }
        case "isOnline" -> online;
        case "getWorld" -> currentWorld;
        case "getLocation" -> new Location(currentWorld, 4, 70, 8);
        case "sendMessage" -> { messages.add((String) args[0]); yield null; }
        default -> throw new AssertionError(name);
    }); }
    private void start() { assertTrue(controller.handle(player, new String[]{"start", "probe"})); }

    @Test void permissionRevokedDuringSnapshotPreventsCreation() {
        duringSnapshot = () -> allowed = false; start();
        assertEquals(0, starts); assertTrue(statuses.isEmpty()); assertTrue(messages.isEmpty());
    }
    @Test void permissionRevokedDuringSourceAdmissionPreventsSnapshotRead() {
        duringProviderCheck = () -> allowed = false; start();
        assertEquals(0, reads); assertEquals(0, starts); assertTrue(messages.isEmpty());
    }
    @Test void serviceReplacementDuringSnapshotPreventsCreation() {
        duringSnapshot = () -> registration = registration(source); start();
        assertEquals(0, starts); assertTrue(statuses.isEmpty());
    }
    @Test void disconnectDuringSnapshotPreventsCreationAndReplies() {
        duringSnapshot = () -> online = false; start();
        assertEquals(0, starts); assertTrue(messages.isEmpty());
    }
    @Test void reconnectWithTheSameUuidCannotInheritTheOldProjection() {
        start(); player = player(); controller.tick();
        assertEquals(0, updates); assertEquals(1, stops); assertTrue(statuses.isEmpty());
    }
    @Test void permissionRevokedDuringTickSnapshotStopsBeforeUpdating() {
        start(); duringSnapshot = () -> allowed = false; controller.tick();
        assertEquals(0, updates); assertTrue(statuses.isEmpty());
    }
    @Test void sourceReplacementBetweenTicksStopsEvenIfFrameIdentityMatches() {
        start(); registration = registration(source); controller.tick();
        assertEquals(0, updates); assertTrue(statuses.isEmpty());
    }
    @Test void taskCancellationFailureDoesNotSkipProjectionCleanup() {
        start(); cancelFails = true;
        assertThrows(IllegalStateException.class, controller::close);
        assertEquals(1, closes); assertTrue(statuses.isEmpty());
    }
    @Test void controllerClosedDuringSnapshotCannotCreateOrReportSuccess() {
        duringSnapshot = controller::close; start();
        assertEquals(0, starts); assertTrue(statuses.isEmpty()); assertTrue(messages.isEmpty());
    }
    @Test void permissionLostDuringCreationCleansAndSuppressesSuccess() {
        duringStart = () -> allowed = false; start();
        assertEquals(1, starts); assertEquals(1, stops); assertTrue(statuses.isEmpty()); assertTrue(messages.isEmpty());
    }
    @Test void replacementPlayerDuringCreationCleansAndReceivesNoOldReply() {
        duringStart = () -> player = player(); start();
        assertEquals(1, starts); assertTrue(statuses.isEmpty()); assertTrue(messages.isEmpty());
    }
    @Test void cleanupFailureRemainsTrackedUntilTheNextTick() {
        start(); stopFails = true; allowed = false; controller.tick();
        assertFalse(statuses.isEmpty()); stopFails = false; controller.tick();
        assertTrue(statuses.isEmpty()); int done = stops; controller.tick(); assertEquals(done, stops);
    }
    @Test void statusFailureCannotEscapeTheTimerOrDiscardCleanupTracking() {
        start(); statusFails = true; stopFails = true; frame = Optional.empty();
        assertDoesNotThrow(controller::tick); assertFalse(statuses.isEmpty());
        statusFails = false; stopFails = false; controller.tick(); assertTrue(statuses.isEmpty());
    }
    @Test void failedCleanupCancelsWorldUnloadAndLaterRetryReleasesIt() {
        start(); stopFails = true; var event = new WorldUnloadEvent(currentWorld);
        controller.onWorldUnload(event); assertTrue(event.isCancelled()); assertFalse(statuses.isEmpty());
        stopFails = false; var retry = new WorldUnloadEvent(currentWorld);
        controller.onWorldUnload(retry); assertFalse(retry.isCancelled()); assertTrue(statuses.isEmpty());
    }
    @Test void oldQuitEventCannotStopANewConnectionProjection() {
        var old = player; player = player(); start();
        controller.onQuit(new PlayerQuitEvent(old, (net.kyori.adventure.text.Component) null,
                PlayerQuitEvent.QuitReason.DISCONNECTED));
        assertEquals(0, stops); assertFalse(statuses.isEmpty());
    }
    @Test void permissionAndUsageRejectBeforeSourceReads() {
        allowed = false; start(); allowed = true; controller.handle(player, new String[]{"start"});
        assertEquals(0, reads); assertEquals(0, starts); assertEquals(0, registrations);
    }
    @Test void sourceFailureReturnsBoundedGenericMessage() {
        duringSnapshot = () -> { throw new IllegalStateException("secret\n".repeat(10000)); }; start();
        assertEquals(0, starts); assertEquals(1, messages.size()); assertTrue(messages.getFirst().length() < 200);
        assertFalse(messages.getFirst().contains("secret"));
    }
    @Test void disabledOffThreadAndUnsupportedHostsDoNotReachTheSource() {
        enabled = false; start(); enabled = true; primary = false; start(); primary = true; paper = false; start();
        assertEquals(0, reads); assertEquals(0, starts);
    }
    @Test void normalStartTickStatusStopAndDuplicateStartHaveStableOwnership() {
        start(); assertEquals(1, starts); controller.tick(); assertEquals(1, updates);
        start(); assertEquals(1, starts); assertEquals(0, stops);
        controller.handle(player, new String[]{"status"}); assertTrue(messages.getLast().contains("probe"));
        controller.handle(player, new String[]{"stop"}); assertTrue(statuses.isEmpty());
        controller.tick(); assertEquals(1, updates);
    }
    @Test void closeFailureRetainsRetryAndRejectsCommandsAndTicks() {
        start(); closeFails = true; assertThrows(IllegalStateException.class, controller::close);
        int before = messages.size(); start(); controller.tick(); assertEquals(1, starts); assertEquals(0, updates);
        assertEquals(before, messages.size()); closeFails = false; controller.close(); assertTrue(statuses.isEmpty());
    }
    @Test void sourceReentrantStartCannotCreateAnotherProjection() {
        duringSnapshot = () -> { duringSnapshot = () -> {}; start(); }; start();
        assertEquals(1, starts); assertEquals(1, reads);
    }

    private static <T> T proxy(Class<T> type, BiFunction<String,Object[],Object> call) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (ignored, method, args) -> call.apply(method.getName(), args)));
    }
}
