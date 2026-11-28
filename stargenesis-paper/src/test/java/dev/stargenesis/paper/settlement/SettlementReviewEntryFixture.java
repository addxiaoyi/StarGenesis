package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.*;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.ServicesManager;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static dev.stargenesis.paper.settlement.SettlementDiagnosticFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real repository/worker with a strict region-thread proxy and inspect-only provider. */
final class SettlementReviewEntryFixture implements AutoCloseable {
    final Path directory;
    final AtomicReference<Thread> regionThread = new AtomicReference<>();
    final ExecutorService region = Executors.newSingleThreadExecutor(task -> {
        var thread = new Thread(task, "review-entry-region"); thread.setDaemon(true); regionThread.set(thread); return thread;
    });
    final List<String> messages = new CopyOnWriteArrayList<>();
    final List<RegisteredServiceProvider<IdempotentSettlementPort>> registrations = new CopyOnWriteArrayList<>();
    final ConcurrentMap<UUID, Player> onlinePlayers = new ConcurrentHashMap<>();
    final AtomicInteger queries = new AtomicInteger(), descriptors = new AtomicInteger(), lookups = new AtomicInteger();
    final AtomicLong clock = new AtomicLong();
    volatile boolean enabled = true, providerEnabled = true, allowed = true, online = true, retireScheduler, inspectAllowed;
    volatile Runnable onQuery = () -> { }, onDescriptor = () -> { }, onSend = () -> { }, onPermission = () -> { };
    volatile IdempotentSettlementPort.Observation observation = IdempotentSettlementPort.Observation.NOT_APPLIED;
    volatile Player player;
    final Plugin plugin, providerPlugin;
    final Server server;
    final EntityScheduler scheduler;
    final FileSettlementSagaRepository store;
    final IdempotentSettlementPort port;
    final SettlementReviewController controller;
    final PlayerSettlementReviewService service;

    @SuppressWarnings("unchecked")
    SettlementReviewEntryFixture(Path directory, boolean active) throws IOException {
        this.directory = directory;
        scheduler = proxy(EntityScheduler.class, (method, args) -> {
            assertEquals("run", method);
            assertNotSame(regionThread.get(), Thread.currentThread(), "Permission scheduler must be called from worker");
            var task = proxy(ScheduledTask.class, (name, params) -> {
                assertEquals("cancel", name); return ScheduledTask.CancelledState.CANCELLED_BY_CALLER;
            });
            if (retireScheduler) { ((Runnable) args[2]).run(); return null; }
            region.execute(() -> ((Consumer<ScheduledTask>) args[1]).accept(task));
            return task;
        });
        var services = proxy(ServicesManager.class, (method, args) -> {
            assertEquals("getRegistrations", method); assertEquals(IdempotentSettlementPort.class, args[0]);
            assertNotSame(regionThread.get(), Thread.currentThread(), "Provider discovery on player region");
            lookups.incrementAndGet(); return List.copyOf(registrations);
        });
        server = proxy(Server.class, (method, args) -> switch (method) {
            case "getServicesManager" -> services;
            case "isOwnedByCurrentRegion" -> Thread.currentThread() == regionThread.get();
            case "getPlayer" -> { ownsRegion(); yield onlinePlayers.get((UUID) args[0]); }
            default -> throw new AssertionError(method);
        });
        plugin = proxy(Plugin.class, (method, args) -> switch (method) {
            case "getServer" -> server;
            case "isEnabled" -> enabled;
            case "getName" -> "StarGenesis";
            default -> throw new AssertionError(method);
        });
        providerPlugin = proxy(Plugin.class, (method, args) -> switch (method) {
            case "getName" -> "FixtureEconomy";
            case "isEnabled" -> providerEnabled;
            default -> throw new AssertionError(method);
        });
        player = newPlayer(REVIEWER);
        onlinePlayers.put(REVIEWER, player);
        port = new IdempotentSettlementPort() {
            @Override public Capability capability() { throw new AssertionError("Use coherent descriptor"); }
            @Override public RecoveryDescriptor recoveryDescriptor() {
                offRegion(); descriptors.incrementAndGet(); onDescriptor.run();
                return new RecoveryDescriptor(new Capability(true, true, "fixture-review-entry"), BINDING);
            }
            @Override public Observation inspect(SettlementOperation operation) {
                offRegion(); queries.incrementAndGet(); onQuery.run(); return observation;
            }
            @Override public Outcome apply(SettlementOperation operation) { throw new AssertionError("Review applied assets"); }
        };
        registrations.add(registration(port));
        store = new FileSettlementSagaRepository(directory);
        seed(store, true, 0);
        var initial = initial();
        store.replace(new SettlementSaga(1, initial.request(), initial.permit(), SettlementSaga.State.MANUAL_REVIEW,
                1, "EXTERNAL_OUTCOME_UNKNOWN"), 0);
        service = active ? PlayerSettlementReviewService.openWithPorts(plugin, directory,
                () -> new RegisteredSettlementReviewPort(plugin, "FixtureEconomy"), 32, Duration.ofSeconds(2)) : null;
        controller = new SettlementReviewController(plugin, service, clock::get);
    }

    RegisteredServiceProvider<IdempotentSettlementPort> registration(IdempotentSettlementPort value) {
        return new RegisteredServiceProvider<>(IdempotentSettlementPort.class, value, ServicePriority.Normal, providerPlugin);
    }

    Player newPlayer(UUID id) {
        return proxy(Player.class, (method, args) -> {
            ownsRegion();
            return switch (method) {
                case "getUniqueId" -> id;
                case "getScheduler" -> scheduler;
                case "isOnline" -> online;
                case "hasPermission" -> {
                    if (SettlementDiagnosticsController.PERMISSION.equals(args[0])) yield inspectAllowed;
                    if (SettlementExecutionController.PERMISSION.equals(args[0])) yield false;
                    if (SettlementMigrationController.PERMISSION.equals(args[0])) yield false;
                    assertEquals(SettlementReviewController.PERMISSION, args[0]);
                    boolean before = allowed; onPermission.run(); yield before;
                }
                case "sendMessage" -> { messages.add((String) args[0]); onSend.run(); yield null; }
                default -> throw new AssertionError(method);
            };
        });
    }

    String[] request(UUID review, String revision, String tick, String... caseWords) {
        var args = new java.util.ArrayList<>(List.of("reconcile", ID.toString(), review.toString(), revision, tick));
        args.addAll(List.of(caseWords)); return args.toArray(String[]::new);
    }
    UUID submit(UUID review) { return submit(player, request(review, "1", "200", "case-entry")); }
    UUID submit(Player actor, String[] args) {
        command(actor, args);
        String message = messages.getLast();
        assertTrue(message.contains("reconcile-result "), messages.toString());
        return UUID.fromString(message.substring(message.lastIndexOf(' ') + 1));
    }
    void command(Player actor, String... args) { onRegion(() -> { controller.handle(actor, args); return null; }); }
    List<String> result(UUID receipt) {
        return result(player, receipt);
    }
    List<String> result(Player actor, UUID receipt) {
        int start = messages.size(); command(actor, "reconcile-result", receipt.toString());
        return List.copyOf(messages.subList(start, messages.size()));
    }
    List<String> awaitResult(UUID receipt) throws Exception {
        return awaitResult(player, receipt);
    }
    List<String> awaitResult(Player actor, UUID receipt) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            List<String> lines = result(actor, receipt);
            if (!lines.isEmpty() && !lines.getFirst().contains("处理中")) return lines;
            Thread.sleep(10);
        }
        fail("Review result did not finish"); return List.of();
    }
    byte[] bytes() throws IOException { return Files.readAllBytes(directory.resolve(ID + ".settlement.json")); }
    <T> T onRegion(Callable<T> call) {
        try { return region.submit(call).get(5, TimeUnit.SECONDS); }
        catch (ExecutionException failure) {
            if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
            if (failure.getCause() instanceof Error error) throw error;
            throw new AssertionError(failure.getCause());
        } catch (Exception failure) { throw new AssertionError(failure); }
    }
    void ownsRegion() { assertSame(regionThread.get(), Thread.currentThread()); }
    void offRegion() { assertNotSame(regionThread.get(), Thread.currentThread()); }
    @Override public void close() {
        try { controller.close(); assertTrue(controller.isStopped()); }
        finally {
            region.shutdownNow();
            try { assertTrue(region.awaitTermination(5, TimeUnit.SECONDS)); }
            catch (InterruptedException failure) { throw new AssertionError(failure); }
        }
    }
    @FunctionalInterface interface Call { Object invoke(String name, Object[] args); }
    static <T> T proxy(Class<T> type, Call call) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (instance, method, args) -> call.invoke(method.getName(), args)));
    }
}
