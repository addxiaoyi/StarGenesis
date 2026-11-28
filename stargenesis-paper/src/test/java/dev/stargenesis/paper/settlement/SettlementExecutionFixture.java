package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.*;
import dev.stargenesis.paper.runtime.PersistentWorker;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.*;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static dev.stargenesis.paper.settlement.SettlementReviewEntryFixture.proxy;
import static dev.stargenesis.paper.settlement.PlayerSettlementExecutionService.ExecutionRequest;
import static org.junit.jupiter.api.Assertions.*;

/** Real files/worker with strict region proxies, durable in-test effects and independent policy. */
final class SettlementExecutionFixture implements AutoCloseable {
    static final UUID ACTOR = new UUID(0, 801), SELLER = new UUID(0, 802), ID = new UUID(0, 803);
    static final SettlementRequest TRADE = new SettlementRequest(ID, ACTOR, ACTOR, SELLER, 20, "fixture:iron", 2, 1000);
    static final SettlementAuthorityBinding BINDING = SettlementDiagnosticFixtures.BINDING;
    final Path directory;
    final AtomicReference<Thread> regionThread = new AtomicReference<>();
    final ExecutorService region = Executors.newSingleThreadExecutor(task -> {
        var thread = new Thread(task, "execution-test-region"); thread.setDaemon(true); regionThread.set(thread); return thread;
    });
    final List<String> messages = new CopyOnWriteArrayList<>();
    final List<RegisteredServiceProvider<IdempotentSettlementPort>> ports = new CopyOnWriteArrayList<>();
    final List<RegisteredServiceProvider<SettlementExecutionPolicy>> policies = new CopyOnWriteArrayList<>();
    final List<RegisteredServiceProvider<SettlementBindingMigrationPolicy>> migrationPolicies = new CopyOnWriteArrayList<>();
    final ConcurrentMap<UUID, Player> onlinePlayers = new ConcurrentHashMap<>();
    final Map<String, SettlementOperation> applied = new ConcurrentHashMap<>();
    final BlockingQueue<Runnable> checks = new LinkedBlockingQueue<>();
    final AtomicInteger queries = new AtomicInteger(), applies = new AtomicInteger(), lookups = new AtomicInteger(),
            grants = new AtomicInteger(), verifies = new AtomicInteger(), commits = new AtomicInteger();
    final AtomicLong nanoClock = new AtomicLong(), tick = new AtomicLong(10);
    volatile boolean enabled = true, providerEnabled = true, policyEnabled = true, allowed = true, online = true,
            retireScheduler, manualScheduler, duplicateCallbacks, verify = true, inspectAllowed, failReplace, migrationAllowed;
    volatile Runnable onQuery = () -> { }, onApply = () -> { }, onDescriptor = () -> { }, onGrant = () -> { },
            onVerify = () -> { }, onTick = () -> { }, onCommit = () -> { }, onLock = () -> { },
            onPermission = () -> { }, onSend = () -> { };
    volatile IdempotentSettlementPort.Observation observation;
    volatile IdempotentSettlementPort.Outcome outcome = IdempotentSettlementPort.Outcome.APPLIED;
    volatile SettlementAuthorityBinding binding = BINDING;
    volatile SettlementPermit overridePermit;
    volatile Player player;
    final Plugin plugin, providerPlugin, policyPlugin;
    final Server server;
    final EntityScheduler scheduler;
    final FileSettlementSagaRepository store;
    final IdempotentSettlementPort port;
    final SettlementExecutionPolicy policy;
    final PlayerSettlementExecutionService service;
    final SettlementExecutionController controller;

    @SuppressWarnings("unchecked")
    SettlementExecutionFixture(Path directory, int capacity, Duration timeout) throws IOException {
        this.directory = directory;
        scheduler = proxy(EntityScheduler.class, (method, args) -> {
            assertEquals("run", method); offRegion();
            var task = proxy(ScheduledTask.class, (name, params) -> {
                assertEquals("cancel", name); return ScheduledTask.CancelledState.CANCELLED_BY_CALLER;
            });
            if (retireScheduler) { ((Runnable) args[2]).run(); return null; }
            Runnable check = () -> {
                ((Consumer<ScheduledTask>) args[1]).accept(task);
                if (duplicateCallbacks) ((Consumer<ScheduledTask>) args[1]).accept(task);
            };
            if (manualScheduler) checks.add(check); else region.execute(check);
            return task;
        });
        var services = proxy(ServicesManager.class, (method, args) -> {
            assertEquals("getRegistrations", method); offRegion(); lookups.incrementAndGet();
            if (args[0] == SettlementBindingMigrationPolicy.class) return List.copyOf(migrationPolicies);
            if (args[0] == IdempotentSettlementPort.class) return List.copyOf(ports);
            assertEquals(SettlementExecutionPolicy.class, args[0]); return List.copyOf(policies);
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
            case "getName" -> "FixtureAssets";
            case "isEnabled" -> providerEnabled;
            default -> throw new AssertionError(method);
        });
        policyPlugin = proxy(Plugin.class, (method, args) -> switch (method) {
            case "getName" -> "FixturePolicy";
            case "isEnabled" -> policyEnabled;
            default -> throw new AssertionError(method);
        });
        player = newPlayer(ACTOR); onlinePlayers.put(ACTOR, player);
        port = new IdempotentSettlementPort() {
            @Override public Capability capability() { throw new AssertionError("Coherent descriptor required"); }
            @Override public RecoveryDescriptor recoveryDescriptor() {
                offRegion(); onDescriptor.run(); return new RecoveryDescriptor(new Capability(true, true, "test-assets-v1"), binding);
            }
            @Override public Observation inspect(SettlementOperation operation) {
                offRegion(); queries.incrementAndGet(); onQuery.run();
                if (observation != null) return observation;
                var saved = applied.get(operation.idempotencyKey());
                if (saved == null) return Observation.NOT_APPLIED;
                assertEquals(operation, saved); return Observation.APPLIED;
            }
            @Override public Outcome apply(SettlementOperation operation) {
                offRegion(); applies.incrementAndGet();
                if (outcome == Outcome.APPLIED) {
                    var saved = applied.putIfAbsent(operation.idempotencyKey(), operation);
                    if (saved != null) assertEquals(operation, saved);
                }
                onApply.run(); return outcome;
            }
        };
        policy = new SettlementExecutionPolicy() {
            @Override public long currentTick() { offRegion(); onTick.run(); return tick.get(); }
            @Override public SettlementPermit authorize(SettlementRequest request, long now) {
                offRegion(); grants.incrementAndGet(); onGrant.run();
                return overridePermit == null ? permit(request, now) : overridePermit;
            }
            @Override public boolean verify(SettlementRequest request, SettlementPermit permit, long now) {
                offRegion(); verifies.incrementAndGet(); onVerify.run(); return verify;
            }
        };
        ports.add(portRegistration(port)); policies.add(policyRegistration(policy));
        store = new FileSettlementSagaRepository(directory);
        var repository = new SettlementSagaRepository() {
            @Override public <T> T withExclusiveSaga(UUID id, Supplier<T> action) {
                offRegion(); onLock.run(); return store.withExclusiveSaga(id, action);
            }
            @Override public Optional<SettlementSaga> load(UUID id) { offRegion(); return store.load(id); }
            @Override public Optional<SettlementAuthorityBinding> authorityBinding(UUID id) { offRegion(); return store.authorityBinding(id); }
            @Override public SettlementSaga create(SettlementSaga saga) { throw new AssertionError("Bound create required"); }
            @Override public SettlementSaga createBound(SettlementSaga saga, SettlementAuthorityBinding authority) {
                offRegion(); onCommit.run(); commits.incrementAndGet(); return store.createBound(saga, authority);
            }
            @Override public SettlementSaga replace(SettlementSaga saga, long revision) {
                offRegion(); onCommit.run();
                if (failReplace) throw new IllegalStateException("injected disk failure");
                commits.incrementAndGet(); return store.replace(saga, revision);
            }
        };
        service = new PlayerSettlementExecutionService(plugin,
                () -> PlayerSettlementExecutionService.registeredPort(plugin, "FixtureAssets"),
                () -> PlayerSettlementExecutionService.registeredPolicy(plugin, "FixturePolicy"), repository,
                PersistentWorker.commands("test-execution", directory.resolve(".execution"), capacity), timeout);
        controller = new SettlementExecutionController(plugin, service, nanoClock::get);
    }

    SettlementExecutionFixture(Path directory) throws IOException { this(directory, 32, Duration.ofSeconds(2)); }
    static SettlementPermit permit(SettlementRequest request, long now) {
        return new SettlementPermit("fixture:policy", "fixture:consent", request.actor(), request.buyer(), request.seller(),
                SettlementRequestCodec.hash(request), now, request.expiresAtTick());
    }
    RegisteredServiceProvider<IdempotentSettlementPort> portRegistration(IdempotentSettlementPort value) {
        return new RegisteredServiceProvider<>(IdempotentSettlementPort.class, value, ServicePriority.Normal, providerPlugin);
    }
    RegisteredServiceProvider<SettlementExecutionPolicy> policyRegistration(SettlementExecutionPolicy value) {
        return new RegisteredServiceProvider<>(SettlementExecutionPolicy.class, value, ServicePriority.Normal, policyPlugin);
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
                    if (SettlementReviewController.PERMISSION.equals(args[0])) yield false;
                    if (SettlementMigrationController.PERMISSION.equals(args[0])) {
                        boolean before = migrationAllowed; onPermission.run(); yield before;
                    }
                    assertEquals(SettlementExecutionController.PERMISSION, args[0]);
                    boolean before = allowed; onPermission.run(); yield before;
                }
                case "sendMessage" -> { messages.add((String) args[0]); onSend.run(); yield null; }
                default -> throw new AssertionError(method);
            };
        });
    }
    PlayerSettlementExecutionService.Submission begin() { return submit(ExecutionRequest.begin(TRADE)); }
    PlayerSettlementExecutionService.Submission advance(long revision) { return submit(ExecutionRequest.advance(ID, revision)); }
    PlayerSettlementExecutionService.Submission submit(ExecutionRequest request) {
        return onRegion(() -> service.submit(player, request, nanoClock::get));
    }
    void seed(SettlementSaga.State state) {
        var initial = new SettlementSaga(1, TRADE, permit(TRADE, 1), SettlementSaga.State.PREPARED, 0, "");
        store.createBound(initial, binding);
        if (state == SettlementSaga.State.PREPARED) return;
        var paid = new SettlementSaga(1, TRADE, initial.permit(), SettlementSaga.State.PAYMENT_APPLIED, 1, "");
        store.replace(paid, 0);
        if (state != paid.state()) store.replace(new SettlementSaga(1, TRADE, initial.permit(), state, 2, ""), 1);
    }
    static SettlementSaga success(PlayerSettlementExecutionService.Submission submitted) throws Exception {
        return submitted.result().toCompletableFuture().get(8, TimeUnit.SECONDS);
    }
    static Throwable failure(PlayerSettlementExecutionService.Submission submitted) {
        try { success(submitted); fail("Execution should fail"); return null; }
        catch (ExecutionException failed) { return failed.getCause(); }
        catch (CancellationException cancelled) { return cancelled; }
        catch (Exception failed) { throw new AssertionError(failed); }
    }
    <T> T onRegion(Callable<T> call) {
        try { return region.submit(call).get(8, TimeUnit.SECONDS); }
        catch (ExecutionException failure) {
            if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
            if (failure.getCause() instanceof Error error) throw error;
            throw new AssertionError(failure.getCause());
        } catch (Exception failure) { throw new AssertionError(failure); }
    }
    void onRegion(Runnable call) { onRegion(() -> { call.run(); return null; }); }
    void ownsRegion() { assertSame(regionThread.get(), Thread.currentThread()); }
    void offRegion() { assertNotSame(regionThread.get(), Thread.currentThread()); }
    static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(8, TimeUnit.SECONDS)); }
        catch (InterruptedException failure) { throw new AssertionError(failure); }
    }
    static void uninterruptible(CountDownLatch latch) {
        boolean interrupted = false;
        try {
            while (true) try { await(latch); return; }
            catch (AssertionError error) { if (!(error.getCause() instanceof InterruptedException)) throw error; interrupted = true; }
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }
    @Override public void close() {
        try { controller.close(); assertTrue(controller.isStopped()); }
        finally {
            region.shutdownNow();
            try { assertTrue(region.awaitTermination(5, TimeUnit.SECONDS)); }
            catch (InterruptedException failure) { throw new AssertionError(failure); }
        }
    }
}
