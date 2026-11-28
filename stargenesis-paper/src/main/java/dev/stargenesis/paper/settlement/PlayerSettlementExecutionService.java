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

/** Opt-in, bounded execution host. Does not supply an asset provider or a trusted transaction policy. */
public final class PlayerSettlementExecutionService implements AutoCloseable {
    private static final long START_NANOS = Duration.ofSeconds(30).toNanos();
    private final Plugin plugin;
    private final Supplier<? extends IdempotentSettlementPort> ports;
    private final Supplier<? extends SettlementExecutionPolicy> policies;
    private final SettlementSagaRepository repository;
    private final PersistentWorker worker;
    private final long permissionNanos;
    private final Object admission = new Object();
    private final Set<Job> jobs = new HashSet<>();
    private boolean closed;
    private volatile Thread workerThread;

    /** Startup only. A separate execution lease coexists with review/diagnostic workers. */
    static PlayerSettlementExecutionService open(Plugin plugin, Path directory, String provider, String policy) throws IOException {
        return openWithServices(plugin, directory, () -> registeredPort(plugin, provider),
                () -> registeredPolicy(plugin, policy), 32, Duration.ofSeconds(5));
    }

    static PlayerSettlementExecutionService openWithServices(Plugin plugin, Path directory,
            Supplier<? extends IdempotentSettlementPort> ports, Supplier<? extends SettlementExecutionPolicy> policies,
            int queueCapacity, Duration permissionTimeout) throws IOException {
        Objects.requireNonNull(plugin); Objects.requireNonNull(ports); Objects.requireNonNull(policies);
        permissionNanos(permissionTimeout);
        if (queueCapacity < 1 || queueCapacity > 128) throw new IllegalArgumentException("Execution queue capacity must be 1..128");
        var repository = new FileSettlementSagaRepository(directory);
        var worker = PersistentWorker.commands("StarGenesis-settlement-execution", directory.resolve(".execution"), queueCapacity);
        try { return new PlayerSettlementExecutionService(plugin, ports, policies, repository, worker, permissionTimeout); }
        catch (RuntimeException | Error failure) { worker.close(); throw failure; }
    }

    PlayerSettlementExecutionService(Plugin plugin, Supplier<? extends IdempotentSettlementPort> ports,
            Supplier<? extends SettlementExecutionPolicy> policies, SettlementSagaRepository repository,
            PersistentWorker worker, Duration permissionTimeout) {
        this.plugin = Objects.requireNonNull(plugin);
        this.ports = Objects.requireNonNull(ports);
        this.policies = Objects.requireNonNull(policies);
        this.repository = Objects.requireNonNull(repository);
        this.worker = Objects.requireNonNull(worker);
        permissionNanos = permissionNanos(permissionTimeout);
    }

    static IdempotentSettlementPort registeredPort(Plugin plugin, String name) {
        var service = new RegisteredSettlementService<>(plugin, name, IdempotentSettlementPort.class);
        return new IdempotentSettlementPort() {
            @Override public Capability capability() { return recoveryDescriptor().capability(); }
            @Override public RecoveryDescriptor recoveryDescriptor() { return service.call(IdempotentSettlementPort::recoveryDescriptor); }
            @Override public Observation inspect(SettlementOperation operation) { return service.call(port -> port.inspect(operation)); }
            @Override public Outcome apply(SettlementOperation operation) { return service.call(port -> port.apply(operation)); }
        };
    }

    static SettlementExecutionPolicy registeredPolicy(Plugin plugin, String name) {
        var service = new RegisteredSettlementService<>(plugin, name, SettlementExecutionPolicy.class);
        return new SettlementExecutionPolicy() {
            @Override public long currentTick() { return service.call(SettlementExecutionPolicy::currentTick); }
            @Override public SettlementPermit authorize(SettlementRequest request, long tick) {
                return service.call(policy -> policy.authorize(request, tick));
            }
            @Override public boolean verify(SettlementRequest request, SettlementPermit permit, long tick) {
                return service.call(policy -> policy.verify(request, permit, tick));
            }
        };
    }

    /** A begin records the explicit trade only; advance performs at most one phase. */
    public record ExecutionRequest(UUID sagaId, Optional<SettlementRequest> begin, long expectedRevision) {
        public ExecutionRequest {
            Objects.requireNonNull(sagaId); Objects.requireNonNull(begin);
            if (expectedRevision < 0 || (begin.isPresent()
                    && (expectedRevision != 0 || !sagaId.equals(begin.orElseThrow().sagaId()))))
                throw new IllegalArgumentException("Execution saga identity mismatch");
        }
        public static ExecutionRequest begin(SettlementRequest request) {
            return new ExecutionRequest(request.sagaId(), Optional.of(request), 0);
        }
        public static ExecutionRequest advance(UUID sagaId, long revision) { return new ExecutionRequest(sagaId, Optional.empty(), revision); }
    }

    /**
     * Admit on the owning region; all file/provider/policy work runs on the bounded serial worker.
     * Never join from a region thread. Results have no Bukkit affinity and callbacks must be short.
     * The 30-second start deadline includes queue and saga-lock waits, not external execution time.
     */
    public Submission submit(Player player, ExecutionRequest request) {
        return submit(player, request, System::nanoTime);
    }

    Submission submit(Player player, ExecutionRequest request, LongSupplier clock) {
        Objects.requireNonNull(request); Objects.requireNonNull(clock);
        var session = new PlayerSettlementExecutionSession(plugin, player);
        Job job = null;
        try {
            if (request.begin().isPresent() && !request.begin().orElseThrow().actor().equals(session.actor()))
                throw new SecurityException("Execution requester is not this player");
            job = new Job(session, Objects.requireNonNull(player.getScheduler()), request, clock);
            synchronized (admission) {
                if (closed) throw new RejectedExecutionException("Settlement execution service is closed");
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
        if (Thread.currentThread() == workerThread) throw new IllegalStateException("Execution worker cannot await its own shutdown");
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
        private final CompletionStage<SettlementSaga> result;
        private Submission(Job job) { this.job = job; result = job.result.minimalCompletionStage(); }
        public CompletionStage<SettlementSaga> result() { return result; }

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
        private final ExecutionRequest request;
        private SettlementExecutionPolicy trusted;
        private IdempotentSettlementPort executionPort;
        private SettlementSaga snapshot;
        private long lastTick = -1;
        private final LongSupplier clock;
        private final long submittedAt;
        private final CompletableFuture<SettlementSaga> result = new CompletableFuture<>();
        private final AtomicReference<PermissionCheck> pending = new AtomicReference<>();
        private volatile boolean active = true;
        private volatile boolean drained;
        private boolean started, finished;

        private Job(PlayerSettlementExecutionSession policy, EntityScheduler scheduler, ExecutionRequest request,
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
            SettlementSaga execution = null;
            Throwable failure = null;
            try {
                requireStart();
                requireAccess();
                execution = repository.withExclusiveSaga(request.sagaId(), this::executeLocked);
            } catch (RuntimeException | Error unavailable) { failure = unavailable; }
            finally {
                synchronized (this) { active = false; finished = true; }
                retirePermission();
                forget();
            }
            // Preserve actual committed success even if cancellation arrived inside the repository commit.
            try {
                if (failure == null) result.complete(execution);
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
                result.completeExceptionally(new CancellationException("Settlement execution cancelled before execution"));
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
                throw new CancellationException("Settlement execution start deadline exceeded");
        }

        private void requireActive() {
            if (!active || Thread.currentThread().isInterrupted()) throw new SecurityException("Settlement execution is no longer active");
        }

        private SettlementSaga executeLocked() {
            requireStart();
            requireAccess();
            var existing = repository.load(request.sagaId());
            requireAccess();
            if (existing.isPresent()) {
                snapshot = existing.orElseThrow();
                if (!snapshot.request().actor().equals(policy.actor()))
                    throw new SecurityException("Only the original actor may execute this settlement");
                if (request.begin().isPresent()) {
                    if (!snapshot.request().equals(request.begin().orElseThrow()))
                        throw new IllegalArgumentException("Saga ID reused with a different request");
                    return snapshot;
                }
                // Repeating an old advance can only return the saved snapshot, never execute the next phase.
                if (request.expectedRevision() > snapshot.revision())
                    throw new IllegalArgumentException("Settlement revision is ahead of the saved snapshot");
                if (request.expectedRevision() < snapshot.revision() || snapshot.terminal()) return snapshot;
            } else if (request.begin().isEmpty()) throw new IllegalArgumentException("Settlement saga does not exist");
            var port = Objects.requireNonNull(ports.get(), "execution provider");
            trusted = Objects.requireNonNull(policies.get(), "execution policy");
            // Existing history and compensation do not require a new policy grant/clock. The verify
            // adapter obtains trusted current time only when the coordinator considers a new trade effect.
            long tick = request.begin().isPresent() ? currentTick() : 0;
            executionPort = guardedPort(port);
            var coordinator = new SettlementSagaCoordinator(new SettlementAuthorizer() {
                @Override public SettlementPermit authorize(SettlementRequest trade, long ignoredTick) {
                    long now = currentTick();
                    if (now >= trade.expiresAtTick()) throw new SecurityException("Settlement request expired");
                    var permit = trusted.authorize(trade, now);
                    requireAccess();
                    return permit;
                }
                @Override public boolean verify(SettlementRequest trade, SettlementPermit permit, long ignoredTick) {
                    return verifyPermit(trade, permit);
                }
            }, executionPort, guardedRepository());
            return request.begin().isPresent() ? coordinator.begin(request.begin().orElseThrow(), tick)
                    : coordinator.advance(request.sagaId(), tick);
        }

        private long currentTick() {
            requireAccess();
            long now = trusted.currentTick();
            requireAccess();
            if (now < 0 || now < lastTick) throw new SecurityException("Settlement policy clock is invalid or regressed");
            lastTick = now;
            return now;
        }

        private boolean verifyPermit(SettlementRequest trade, SettlementPermit permit) {
            long now = currentTick();
            if (permit == null || !permit.actor().equals(trade.actor()) || !permit.buyer().equals(trade.buyer())
                    || !permit.seller().equals(trade.seller()) || !permit.requestHash().equals(SettlementRequestCodec.hash(trade))
                    || permit.issuedAtTick() > now || permit.expiresAtTick() > trade.expiresAtTick()
                    || now >= permit.expiresAtTick() || now >= trade.expiresAtTick()) return false;
            boolean verified = trusted.verify(trade, permit, now);
            requireAccess();
            // The callback may take time. Fresh clock and registration checks precede every new effect.
            long after = currentTick();
            return verified && after < permit.expiresAtTick() && after < trade.expiresAtTick();
        }

        private void requireUnexpired(SettlementRequest trade, SettlementPermit permit) {
            long now = currentTick();
            if (now >= trade.expiresAtTick() || now >= permit.expiresAtTick())
                throw new SecurityException("Settlement permit expired at the operation boundary");
        }

        private IdempotentSettlementPort guardedPort(IdempotentSettlementPort delegate) {
            return new IdempotentSettlementPort() {
                private RecoveryDescriptor expected;
                @Override public Capability capability() { return recoveryDescriptor().capability(); }
                @Override public RecoveryDescriptor recoveryDescriptor() {
                    requireAccess();
                    var descriptor = Objects.requireNonNull(delegate.recoveryDescriptor(), "recovery descriptor");
                    requireAccess();
                    if (expected == null) expected = descriptor;
                    if (!expected.equals(descriptor)) throw new IllegalStateException("Settlement recovery descriptor changed");
                    return descriptor;
                }
                @Override public Observation inspect(SettlementOperation operation) {
                    requireAccess();
                    var observed = delegate.inspect(operation);
                    requireAccess();
                    return observed;
                }
                @Override public Outcome apply(SettlementOperation operation) {
                    requireAccess();
                    // Refunds use the immutable saga and bound provider, not a fresh trade grant.
                    boolean refund = operation.equals(SettlementOperation.forPhase(snapshot.request(), SettlementOperation.Phase.COMPENSATION));
                    if (!refund && !verifyPermit(snapshot.request(), snapshot.permit()))
                        throw new SecurityException("Settlement authorization no longer permits a new effect");
                    requireAccess();
                    recoveryDescriptor();
                    if (!refund) requireUnexpired(snapshot.request(), snapshot.permit());
                    var outcome = delegate.apply(operation);
                    requireAccess();
                    return outcome;
                }
            };
        }

        private void requireAccess() {
            if (Thread.currentThread() != workerThread) throw new IllegalStateException("Permission waits require the execution worker");
            requireActive();
            var check = new PermissionCheck();
            if (!pending.compareAndSet(null, check)) throw new IllegalStateException("Overlapping execution permission waits");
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
                throw new SecurityException("Settlement execution permission wait interrupted", interrupted);
            } catch (ExecutionException | TimeoutException unavailable) {
                active = false; policy.close();
                throw new SecurityException("Settlement execution permission unavailable", unavailable);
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
                @Override public Optional<SettlementSaga> load(UUID id) { requireActive(); return repository.load(id); }
                @Override public Optional<SettlementAuthorityBinding> authorityBinding(UUID id) {
                    requireActive(); return repository.authorityBinding(id);
                }
                @Override public SettlementSaga createBound(SettlementSaga saga, SettlementAuthorityBinding binding) {
                    requireAccess();
                    if (!verifyPermit(saga.request(), saga.permit())) throw new SecurityException("Settlement permit expired before save");
                    executionPort.recoveryDescriptor();
                    requireUnexpired(saga.request(), saga.permit());
                    return repository.createBound(saga, binding);
                }
                @Override public SettlementSaga create(SettlementSaga saga) { throw new UnsupportedOperationException("Bound creation required"); }
                @Override public SettlementSaga replace(SettlementSaga saga, long revision) {
                    requireAccess();
                    return repository.replace(saga, revision);
                }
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
                if (remaining <= 0) throw new TimeoutException("Settlement execution permission deadline exceeded");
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
                if (retired.get()) throw new SecurityException("Settlement execution permission check retired");
            }

            private void attach(ScheduledTask scheduled) {
                task.set(scheduled);
                if (retired.get()) cancelTask(scheduled);
            }

            private void retire() {
                retired.set(true);
                result.completeExceptionally(new SecurityException("Settlement execution permission check retired"));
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
            throw new IllegalArgumentException("Execution permission timeout must be greater than zero and at most five seconds");
        return timeout.toNanos();
    }

    private static void requireShutdownDuration(Duration duration) {
        if (Objects.requireNonNull(duration, "shutdown duration").isNegative()) throw new IllegalArgumentException("Negative shutdown duration");
        duration.toNanos();
    }
}
