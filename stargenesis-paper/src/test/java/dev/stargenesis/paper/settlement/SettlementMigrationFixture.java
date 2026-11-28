package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.*;
import dev.stargenesis.paper.runtime.PersistentWorker;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicePriority;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static dev.stargenesis.paper.settlement.SettlementDiagnosticFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/** Existing strict Bukkit proxy plus real legacy files and separately registered migration policy. */
final class SettlementMigrationFixture implements AutoCloseable {
    final SettlementExecutionFixture base;
    final FileSettlementSagaRepository store;
    final SettlementBindingMigrationRequest request;
    final PlayerSettlementMigrationService service;
    final SettlementMigrationController controller;
    final SettlementBindingMigrationPolicy policy;
    final AtomicInteger grants = new AtomicInteger(), verifies = new AtomicInteger(), commits = new AtomicInteger();
    final List<Long> verifyTicks = new CopyOnWriteArrayList<>();
    volatile Runnable onGrant = () -> { }, onVerify = () -> { }, onTick = () -> { }, onCommit = () -> { }, onLock = () -> { };
    volatile boolean verified = true, failBeforeCommit, failAfterCommit;
    volatile SettlementBindingMigrationAuthorizer.Authorization grant = new SettlementBindingMigrationAuthorizer.Authorization("fixture:migration", "fixture:original-history-proof");

    SettlementMigrationFixture(Path directory) throws IOException { this(directory, 0, 32, Duration.ofSeconds(2)); }

    SettlementMigrationFixture(Path directory, int reviews, int capacity, Duration timeout) throws IOException {
        base = new SettlementExecutionFixture(directory); store = base.store;
        base.allowed = false; base.migrationAllowed = true; base.tick.set(300);
        base.player = base.newPlayer(REVIEWER); base.onlinePlayers.put(REVIEWER, base.player);
        seed(store, false, reviews);
        var source = store.bindingMigrationSource(ID).orElseThrow();
        request = new SettlementBindingMigrationRequest(new UUID(0, 8701), ID, REVIEWER, source.saga().revision(),
                source.sha256(), BINDING, "case-original-authority");
        policy = new SettlementBindingMigrationPolicy() {
            @Override public long currentTick() { base.offRegion(); onTick.run(); return base.tick.get(); }
            @Override public Authorization authorize(SettlementBindingMigrationSource original, SettlementBindingMigrationRequest input, long tick) {
                base.offRegion(); grants.incrementAndGet(); input.requireMatches(original);
                if (!BINDING.equals(input.authorityBinding())) throw new SecurityException("No original history evidence for this authority");
                var selected = grant; onGrant.run(); return selected;
            }
            @Override public boolean verify(SettlementBindingMigrationSource original, SettlementBindingMigrationRequest input,
                                            Authorization authorization, long tick) {
                base.offRegion(); verifies.incrementAndGet(); verifyTicks.add(tick); onVerify.run();
                return verified && authorization != null && authorization.equals(grant) && BINDING.equals(input.authorityBinding());
            }
        };
        base.migrationPolicies.add(registration(policy));
        var repository = new SettlementSagaRepository() {
            @Override public <T> T withExclusiveSaga(UUID id, Supplier<T> action) {
                base.offRegion(); onLock.run(); return store.withExclusiveSaga(id, action);
            }
            @Override public Optional<SettlementBindingMigration> bindingMigration(UUID id) { base.offRegion(); return store.bindingMigration(id); }
            @Override public Optional<SettlementBindingMigrationSource> bindingMigrationSource(UUID id) { base.offRegion(); return store.bindingMigrationSource(id); }
            @Override public SettlementBindingMigration commitBindingMigration(SettlementBindingMigration migration) {
                base.offRegion(); onCommit.run();
                if (failBeforeCommit) throw new IllegalStateException("injected precommit failure");
                var saved = store.commitBindingMigration(migration); commits.incrementAndGet();
                if (failAfterCommit) throw new IllegalStateException("injected lost commit response");
                return saved;
            }
            @Override public Optional<SettlementSaga> load(UUID id) { throw new AssertionError("Migration-only repository"); }
            @Override public SettlementSaga create(SettlementSaga saga) { throw new AssertionError("Cannot create trades"); }
            @Override public SettlementSaga replace(SettlementSaga saga, long revision) { throw new AssertionError("Cannot advance trades"); }
        };
        service = new PlayerSettlementMigrationService(base.plugin,
                () -> PlayerSettlementMigrationService.registeredPolicy(base.plugin, "FixturePolicy"), repository,
                PersistentWorker.commands("test-migration", directory.resolve(".migration"), capacity), timeout);
        controller = new SettlementMigrationController(base.plugin, service, base.nanoClock::get);
    }

    RegisteredServiceProvider<SettlementBindingMigrationPolicy> registration(SettlementBindingMigrationPolicy value) {
        return new RegisteredServiceProvider<>(SettlementBindingMigrationPolicy.class, value, ServicePriority.Normal, base.policyPlugin);
    }
    PlayerSettlementMigrationService.Submission submit() { return submit(request); }
    PlayerSettlementMigrationService.Submission submit(SettlementBindingMigrationRequest input) {
        return base.onRegion(() -> service.submit(base.player, input, base.nanoClock::get));
    }
    static SettlementBindingMigration success(PlayerSettlementMigrationService.Submission submitted) throws Exception {
        return submitted.result().toCompletableFuture().get(8, TimeUnit.SECONDS);
    }
    static Throwable failure(PlayerSettlementMigrationService.Submission submitted) {
        try { success(submitted); fail("Migration should fail"); return null; }
        catch (ExecutionException failed) { return failed.getCause(); }
        catch (CancellationException cancelled) { return cancelled; }
        catch (Exception failed) { throw new AssertionError(failed); }
    }
    byte[] bytes() throws IOException { return Files.readAllBytes(base.directory.resolve(ID + ".settlement.json")); }
    void unchanged(byte[] original) throws IOException {
        assertArrayEquals(original, bytes()); assertEquals(0, commits.get()); noAssets();
    }
    void noAssets() { assertEquals(0, base.applies.get()); assertEquals(0, base.queries.get()); assertEquals(0, base.grants.get()); }
    String[] args() { return args(request); }
    static String[] args(SettlementBindingMigrationRequest input) {
        var binding = input.authorityBinding();
        return new String[]{"migrate", input.sagaId().toString(), input.migrationId().toString(), Long.toString(input.expectedRevision()),
                input.sourceSha256(), binding.credits().assetAuthorityId(), binding.credits().idempotencyHistoryId(),
                binding.item().assetAuthorityId(), binding.item().idempotencyHistoryId(), input.caseReference()};
    }
    @Override public void close() {
        try { controller.close(); assertTrue(controller.isStopped()); noAssets(); }
        finally { base.close(); }
    }
}
