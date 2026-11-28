package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.*;
import dev.stargenesis.paper.runtime.PersistentWorker;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Opt-in migration host. No asset provider, asset operations or default migration trust policy. */
public final class PlayerSettlementMigrationService implements AutoCloseable {
    public static final String PERMISSION = "stargenesis.settlement.migrate";
    private static final long START_NANOS = Duration.ofSeconds(30).toNanos();
    private final Plugin plugin;
    private final Supplier<? extends SettlementBindingMigrationPolicy> policies;
    private final SettlementSagaRepository repository;
    private final PersistentWorker worker;
    private final long permissionNanos;
    private final Object admission = new Object();
    private final Set<Job> jobs = new HashSet<>();
    private boolean closed;
    private volatile Thread workerThread;

    /** Startup only. Migration uses its own directory lease and the shared root saga locks. */
    static PlayerSettlementMigrationService open(Plugin plugin, Path directory, String policy) throws IOException {
        return openWithPolicies(plugin, directory, () -> registeredPolicy(plugin, policy), 32, Duration.ofSeconds(5));
    }

    static PlayerSettlementMigrationService openWithPolicies(Plugin plugin, Path directory,
            Supplier<? extends SettlementBindingMigrationPolicy> policies, int queueCapacity, Duration permissionTimeout) throws IOException {
        Objects.requireNonNull(plugin); Objects.requireNonNull(policies);
        permissionNanos(permissionTimeout);
        if (queueCapacity < 1 || queueCapacity > 128) throw new IllegalArgumentException("Migration queue capacity must be 1..128");
        var repository = new FileSettlementSagaRepository(directory);
        var worker = PersistentWorker.commands("StarGenesis-settlement-migration", directory.resolve(".migration"), queueCapacity);
        try { return new PlayerSettlementMigrationService(plugin, policies, repository, worker, permissionTimeout); }
        catch (RuntimeException | Error failure) { worker.close(); throw failure; }
    }

    PlayerSettlementMigrationService(Plugin plugin, Supplier<? extends SettlementBindingMigrationPolicy> policies,
            SettlementSagaRepository repository, PersistentWorker worker, Duration permissionTimeout) {
        this.plugin = Objects.requireNonNull(plugin);
        this.policies = Objects.requireNonNull(policies);
        this.repository = Objects.requireNonNull(repository);
        this.worker = Objects.requireNonNull(worker);
        permissionNanos = permissionNanos(permissionTimeout);
    }

    static SettlementBindingMigrationPolicy registeredPolicy(Plugin plugin, String name) {
        var service = new RegisteredSettlementService<>(plugin, name, SettlementBindingMigrationPolicy.class);
        return new SettlementBindingMigrationPolicy() {
            @Override public long currentTick() { return service.call(SettlementBindingMigrationPolicy::currentTick); }
            @Override public Authorization authorize(SettlementBindingMigrationSource source, SettlementBindingMigrationRequest request, long tick) {
                return service.call(policy -> policy.authorize(source, request, tick));
            }
            @Override public boolean verify(SettlementBindingMigrationSource source, SettlementBindingMigrationRequest request,
                                            Authorization grant, long tick) {
                return service.call(policy -> policy.verify(source, request, grant, tick));
            }
        };
    }

    /**
     * Admit on the owning region; all file/provider/policy work runs on the bounded serial worker.
     * Never join from a region thread. Results have no Bukkit affinity and callbacks must be short.
     * The 30-second start deadline includes queue and saga-lock waits, not external migration time.
     */
    public Submission submit(Player player, SettlementBindingMigrationRequest request) {
        return submit(player, request, System::nanoTime);
    }

    Submission submit(Player player, SettlementBindingMigrationRequest request, LongSupplier clock) {
        Objects.requireNonNull(request); Objects.requireNonNull(clock);
        var session = new PlayerSettlementExecutionSession(plugin, player, PERMISSION);
        Job job = null;
        try {
            if (!request.reviewer().equals(session.actor()))
                throw new SecurityException("Migration requester is not this player");
            job = new Job(session, Objects.requireNonNull(player.getScheduler()), request, clock);
            synchronized (admission) {
                if (closed) throw new RejectedExecutionException("Settlement migration service is closed");
                jobs.add(job);
                worker.execute(job);
            }
            return new Submission(job);
        } catch (RuntimeException | Error failure) {
            session.close();
            if (job != null) { synchronized (admission) { jobs.remove(job); } }
            throw failure;
        }
    }

    /**
     * Retire requests and wake permission waits before awaiting the worker. Running storage/provider
     * calls may outlive this bound; their results remain pending and the directory stays leased.
     * Call outside worker/result callbacks. Durations bound shutdown waits, not external operations.
     */
    public PersistentWorker.ShutdownResult shutdown(Duration grace, Duration interruptGrace) {
        requireShutdownDuration(grace);
        requireShutdownDuration(interruptGrace);
        if (Thread.currentThread() == workerThread) throw new IllegalStateException("Migration worker cannot await its own shutdown");
        List<Job> retiring;
        synchronized (admission) {
            closed = true;
            retiring = List.copyOf(jobs);
        }
        retiring.forEach(Job::cancel);
        return worker.shutdown(grace, interruptGrace);
    }

    @Override public void close() { shutdown(Duration.ofSeconds(5), Duration.ofSeconds(1)); }
    public boolean isStopped() { return worker.isStopped(); }

    public static final class Submission {
        private final Job job;
        private final CompletionStage<SettlementBindingMigration> result;
        private Submission(Job job) { this.job = job; result = job.result.minimalCompletionStage(); }
        public CompletionStage<SettlementBindingMigration> result() { return result; }

        /**
         * Requests cancellation without waiting for the worker. Queued work completes immediately; running work
         * completes when it actually exits. A commit already entered can still succeed. A false return
         * means this request was already cancelled or finished. Cancelling a result copy does not cancel work.
         */
        public boolean cancel() { return job.cancel(); }

        /**
         * True after the queued runnable has been consumed and any worker-side completion has returned,
         * or after the worker has fully stopped (including tasks discarded during shutdown).
         * A cancelled result alone does not prove queue capacity has been released.
         */
        public boolean isDrained() { return job.drained || job.workerStopped(); }
    }

    private final class Job implements Runnable {
        private final PlayerSettlementExecutionSession policy;
        private final EntityScheduler scheduler;
        private final SettlementBindingMigrationRequest request;
        private SettlementBindingMigrationPolicy trusted;
        private Optional<SettlementBindingMigration> saved;
        private SettlementBindingMigrationSource source;
        private long lastTick = -1;
        private final LongSupplier clock;
        private final long submittedAt;
        private final CompletableFuture<SettlementBindingMigration> result = new CompletableFuture<>();
        private final AtomicReference<PermissionCheck> pending = new AtomicReference<>();
        private volatile boolean active = true;
        private volatile boolean drained;
        private boolean started, finished;

        private Job(PlayerSettlementExecutionSession policy, EntityScheduler scheduler, SettlementBindingMigrationRequest request,
                    LongSupplier clock) {
            this.policy = policy; this.scheduler = scheduler; this.request = request;
            this.clock = clock; submittedAt = clock.getAsLong();
        }

        @Override public void run() {
            synchronized (this) {
                if (finished) { drained = true; return; }
                started = true;
            }
            workerThread = Thread.currentThread();
            SettlementBindingMigration migration = null;
            Throwable failure = null;
            try {
                requireStart();
                requireAccess();
                migration = repository.withExclusiveSaga(request.sagaId(), this::executeLocked);
            } catch (RuntimeException | Error unavailable) { failure = unavailable; }
            finally {
                synchronized (this) { active = false; finished = true; }
                retirePermission();
                forget();
            }
            // Preserve actual committed success even if cancellation arrived inside the repository commit.
            try {
                if (failure == null) result.complete(migration);
                else result.completeExceptionally(failure);
            } finally { drained = true; }
            if (failure instanceof Error fatal && !(fatal instanceof LinkageError)) throw fatal;
        }

        private boolean cancel() {
            boolean queued;
            synchronized (this) {
                if (!active) return false;
                active = false;
                queued = !started;
                if (queued) finished = true;
            }
            retirePermission();
            if (queued) {
                forget();
                result.completeExceptionally(new CancellationException("Settlement migration cancelled before migration"));
            }
            return true;
        }

        private void retirePermission() {
            policy.close();
            var check = pending.get();
            if (check != null) check.retire();
        }

        private void forget() { synchronized (admission) { jobs.remove(this); } }
        private boolean workerStopped() { return worker.isStopped(); }

        private void requireStart() {
            requireActive();
            if (clock.getAsLong() - submittedAt >= START_NANOS)
                throw new CancellationException("Settlement migration start deadline exceeded");
        }

        private void requireActive() {
            if (!active || Thread.currentThread().isInterrupted()) throw new SecurityException("Settlement migration is no longer active");
        }

        private SettlementBindingMigration executeLocked() {
            requireStart();
            requireAccess();
            saved = repository.bindingMigration(request.sagaId());
            if (saved.isPresent() && !saved.orElseThrow().request().equals(request))
                throw new IllegalStateException("Settlement binding migration already committed");
            source = saved.isPresent() ? saved.orElseThrow().source() : repository.bindingMigrationSource(request.sagaId())
                    .orElseThrow(() -> new IllegalArgumentException("Settlement saga does not exist"));
            requireAccess();
            // Reject stale bytes, mismatched revisions and participant self-review before discovering policy.
            request.requireMatches(source);
            trusted = Objects.requireNonNull(policies.get(), "migration policy");
            long tick = currentTick();
            if (saved.isPresent() && tick < saved.orElseThrow().logicalTick())
                throw new SecurityException("Migration clock predates the original audit");
            return new SettlementBindingMigrationCoordinator(new SettlementBindingMigrationAuthorizer() {
                @Override public Authorization authorize(SettlementBindingMigrationSource original,
                        SettlementBindingMigrationRequest input, long auditTick) {
                    requireAccess();
                    var grant = trusted.authorize(original, input, auditTick);
                    requireAccess();
                    return grant;
                }
                @Override public boolean verify(SettlementBindingMigrationSource original,
                        SettlementBindingMigrationRequest input, Authorization grant, long ignoredTick) {
                    return verifyGrant(original, input, grant);
                }
            }, guardedRepository()).migrate(request, tick);
        }

        private long currentTick() {
            requireAccess();
            long now = trusted.currentTick();
            requireAccess();
            if (now < 0 || now < lastTick) throw new SecurityException("Migration policy clock is invalid or regressed");
            lastTick = now;
            return now;
        }

        private boolean verifyGrant(SettlementBindingMigrationSource original, SettlementBindingMigrationRequest input,
                                    SettlementBindingMigrationAuthorizer.Authorization grant) {
            long now = currentTick();
            boolean verified = grant != null && trusted.verify(original, input, grant, now);
            requireAccess();
            currentTick();
            return verified;
        }

        private void requireAccess() {
            if (Thread.currentThread() != workerThread) throw new IllegalStateException("Permission waits require the migration worker");
            requireActive();
            var check = new PermissionCheck();
            if (!pending.compareAndSet(null, check)) throw new IllegalStateException("Overlapping migration permission waits");
            try {
                requireActive();
                var task = scheduler.run(plugin, ignored -> check.run(() -> { policy.requireAccess(); return true; }), check::retire);
                if (task == null) throw new SecurityException("Settlement player scheduler is retired");
                check.attach(task);
                check.result.get(check.remainingNanos(), TimeUnit.NANOSECONDS);
                check.requireCurrent();
                requireActive();
            } catch (InterruptedException interrupted) {
                active = false; policy.close();
                Thread.currentThread().interrupt();
                throw new SecurityException("Settlement migration permission wait interrupted", interrupted);
            } catch (ExecutionException | TimeoutException unavailable) {
                active = false; policy.close();
                throw new SecurityException("Settlement migration permission unavailable", unavailable);
            } catch (RuntimeException | Error failure) {
                active = false; policy.close();
                throw failure;
            } finally {
                check.retire();
                pending.compareAndSet(check, null);
            }
        }

        private SettlementSagaRepository guardedRepository() {
            return new SettlementSagaRepository() {
                @Override public <T> T withExclusiveSaga(UUID id, Supplier<T> action) {
                    requireActive();
                    return repository.withExclusiveSaga(id, () -> { requireActive(); return action.get(); });
                }
                @Override public Optional<SettlementBindingMigration> bindingMigration(UUID id) { requireActive(); return saved; }
                @Override public Optional<SettlementBindingMigrationSource> bindingMigrationSource(UUID id) {
                    requireActive(); return Optional.of(source);
                }
                @Override public SettlementBindingMigration commitBindingMigration(SettlementBindingMigration migration) {
                    requireAccess();
                    if (!verifyGrant(migration.source(), migration.request(), migration.authorization()))
                        throw new SecurityException("Migration authorization withdrawn before save");
                    // The durable repository compares the original raw hash and complete history again.
                    return repository.commitBindingMigration(migration);
                }
                @Override public Optional<SettlementSaga> load(UUID id) { throw new UnsupportedOperationException("Migration only"); }
                @Override public SettlementSaga create(SettlementSaga saga) { throw new UnsupportedOperationException("Migration only"); }
                @Override public SettlementSaga replace(SettlementSaga saga, long revision) { throw new UnsupportedOperationException("Migration only"); }
            };
        }

        private final class PermissionCheck {
            private final long began = System.nanoTime();
            private final CompletableFuture<Boolean> result = new CompletableFuture<>();
            private final AtomicBoolean invoked = new AtomicBoolean();
            private final AtomicBoolean retired = new AtomicBoolean();
            private final AtomicReference<ScheduledTask> task = new AtomicReference<>();

            private long remainingNanos() throws TimeoutException {
                long remaining = permissionNanos - (System.nanoTime() - began);
                if (remaining <= 0) throw new TimeoutException("Settlement migration permission deadline exceeded");
                return remaining;
            }

            private void run(Supplier<Boolean> authorize) {
                if (!invoked.compareAndSet(false, true) || retired.get()) return;
                try {
                    requireCurrent();
                    requireActive();
                    var grant = authorize.get();
                    requireCurrent();
                    requireActive();
                    result.complete(grant);
                } catch (TimeoutException | RuntimeException | Error failure) {
                    result.completeExceptionally(failure);
                    if (failure instanceof Error fatal && !(fatal instanceof LinkageError)) throw fatal;
                }
            }

            private void requireCurrent() throws TimeoutException {
                remainingNanos();
                if (retired.get()) throw new SecurityException("Settlement migration permission check retired");
            }

            private void attach(ScheduledTask scheduled) {
                task.set(scheduled);
                if (retired.get()) cancelTask(scheduled);
            }

            private void retire() {
                retired.set(true);
                result.completeExceptionally(new SecurityException("Settlement migration permission check retired"));
                var scheduled = task.get();
                if (scheduled != null) cancelTask(scheduled);
            }

            private void cancelTask(ScheduledTask scheduled) {
                try { scheduled.cancel(); }
                catch (RuntimeException | LinkageError ignored) { /* Retired checks cannot publish usable grants. */ }
            }
        }
    }

    private static long permissionNanos(Duration timeout) {
        Objects.requireNonNull(timeout, "permissionTimeout");
        if (timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofSeconds(5)) > 0)
            throw new IllegalArgumentException("Migration permission timeout must be greater than zero and at most five seconds");
        return timeout.toNanos();
    }

    private static void requireShutdownDuration(Duration duration) {
        if (Objects.requireNonNull(duration, "shutdown duration").isNegative()) throw new IllegalArgumentException("Negative shutdown duration");
        duration.toNanos();
    }
}
