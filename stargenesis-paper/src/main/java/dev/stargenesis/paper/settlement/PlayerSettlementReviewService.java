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

/** Bounded region/worker handoff for explicit reconciliation; never applies external asset operations. */
public final class PlayerSettlementReviewService implements AutoCloseable {
    private static final long START_NANOS = Duration.ofSeconds(30).toNanos();
    private final Plugin plugin;
    private final Supplier<? extends IdempotentSettlementPort> ports;
    private final SettlementSagaRepository repository;
    private final PersistentWorker worker;
    private final long permissionNanos;
    private final Object admission = new Object();
    private final Set<Job> jobs = new HashSet<>();
    private boolean closed;
    private volatile Thread workerThread;

    /** Startup operation with filesystem access. The directory remains leased until the worker exits. */
    public static PlayerSettlementReviewService open(Plugin plugin, Path directory, IdempotentSettlementPort port,
                                                    int queueCapacity, Duration permissionTimeout) throws IOException {
        Objects.requireNonNull(port, "port");
        return openWithPorts(plugin, directory, () -> port, queueCapacity, permissionTimeout);
    }

    static PlayerSettlementReviewService openWithPorts(Plugin plugin, Path directory,
                                                      Supplier<? extends IdempotentSettlementPort> ports,
                                                      int queueCapacity, Duration permissionTimeout) throws IOException {
        Objects.requireNonNull(plugin, "plugin");
        Objects.requireNonNull(ports, "ports");
        permissionNanos(permissionTimeout);
        if (queueCapacity < 1 || queueCapacity > 128) throw new IllegalArgumentException("Review queue capacity must be 1..128");
        var repository = new FileSettlementSagaRepository(directory);
        var worker = PersistentWorker.commands("StarGenesis-settlement-review", directory, queueCapacity);
        try { return new PlayerSettlementReviewService(plugin, ports, repository, worker, permissionTimeout); }
        catch (RuntimeException | Error failure) { worker.close(); throw failure; }
    }

    PlayerSettlementReviewService(Plugin plugin, IdempotentSettlementPort port, SettlementSagaRepository repository,
                                  PersistentWorker worker, Duration permissionTimeout) {
        this(plugin, () -> Objects.requireNonNull(port, "port"), repository, worker, permissionTimeout);
        Objects.requireNonNull(port, "port");
    }

    private PlayerSettlementReviewService(Plugin plugin, Supplier<? extends IdempotentSettlementPort> ports,
                                          SettlementSagaRepository repository, PersistentWorker worker,
                                          Duration permissionTimeout) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.ports = Objects.requireNonNull(ports, "ports");
        this.repository = Objects.requireNonNull(repository, "repository");
        this.worker = Objects.requireNonNull(worker, "worker");
        permissionNanos = permissionNanos(permissionTimeout);
    }

    /**
     * Call on the player's owning region. Checks live permission and captures this connection without
     * provider or filesystem access; queued work revalidates permission at every coordinator boundary.
     * The result has no Bukkit thread affinity: schedule any player feedback on the owning region.
     * Completion continuations can run inline, including during cancellation/shutdown; keep them short.
     * Full/closed queues reject synchronously. Never join the result from a tick/region thread.
     * A request must enter its saga action within 30 seconds of admission, including queue/lock waits.
     * This is a start deadline, not an execution timeout or a rollback guarantee.
     */
    public Submission submit(Player player, SettlementReviewRequest request, long logicalTick) {
        return submit(player, request, logicalTick, System::nanoTime);
    }

    Submission submit(Player player, SettlementReviewRequest request, long logicalTick, LongSupplier clock) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(clock, "clock");
        if (logicalTick < 0) throw new IllegalArgumentException("Negative settlement review tick");
        var policy = new PlayerSettlementReviewAuthorizer(plugin, player);
        Job job = null;
        try {
            if (!request.reviewer().equals(player.getUniqueId())) throw new SecurityException("Review requester is not this player");
            job = new Job(policy, Objects.requireNonNull(player.getScheduler(), "player scheduler"), request, logicalTick, clock);
            synchronized (admission) {
                if (closed) throw new RejectedExecutionException("Settlement review service is closed");
                jobs.add(job);
                worker.execute(job);
            }
            return new Submission(job);
        } catch (RuntimeException | Error failure) {
            policy.close();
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
        if (Thread.currentThread() == workerThread) throw new IllegalStateException("Review worker cannot await its own shutdown");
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
        private final CompletionStage<SettlementReview> result;
        private Submission(Job job) { this.job = job; result = job.result.minimalCompletionStage(); }
        public CompletionStage<SettlementReview> result() { return result; }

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

    private final class Job implements Runnable, SettlementReviewAuthorizer {
        private final PlayerSettlementReviewAuthorizer policy;
        private final EntityScheduler scheduler;
        private final SettlementReviewRequest request;
        private final long tick;
        private final LongSupplier clock;
        private final long submittedAt;
        private final CompletableFuture<SettlementReview> result = new CompletableFuture<>();
        private final AtomicReference<PermissionCheck> pending = new AtomicReference<>();
        private volatile boolean active = true;
        private volatile boolean drained;
        private boolean started, finished;

        private Job(PlayerSettlementReviewAuthorizer policy, EntityScheduler scheduler, SettlementReviewRequest request, long tick,
                    LongSupplier clock) {
            this.policy = policy; this.scheduler = scheduler; this.request = request; this.tick = tick;
            this.clock = clock; submittedAt = clock.getAsLong();
        }

        @Override public void run() {
            synchronized (this) {
                if (finished) { drained = true; return; }
                started = true;
            }
            workerThread = Thread.currentThread();
            SettlementReview review = null;
            Throwable failure = null;
            try {
                requireStart();
                var port = Objects.requireNonNull(ports.get(), "review provider");
                review = new SettlementReviewCoordinator(this, port, guardedRepository()).reconcile(request, tick);
            } catch (RuntimeException | Error unavailable) { failure = unavailable; }
            finally {
                synchronized (this) { active = false; finished = true; }
                retirePermission();
                forget();
            }
            // Report actual committed success even if cancellation arrived inside commitReview.
            try {
                if (failure == null) result.complete(review);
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
                result.completeExceptionally(new CancellationException("Settlement review cancelled before execution"));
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
                throw new CancellationException("Settlement review start deadline exceeded");
        }

        private void requireActive() {
            if (!active || Thread.currentThread().isInterrupted()) throw new SecurityException("Settlement review is no longer active");
        }

        @Override public Authorization authorize(SettlementSaga saga, SettlementReviewRequest request, long logicalTick) {
            if (Thread.currentThread() != workerThread) throw new IllegalStateException("Permission waits require the review worker");
            requireActive();
            var check = new PermissionCheck();
            if (!pending.compareAndSet(null, check)) throw new IllegalStateException("Overlapping review permission waits");
            try {
                requireActive();
                var task = scheduler.run(plugin, ignored -> check.run(() -> policy.authorize(saga, request, logicalTick)), check::retire);
                if (task == null) throw new SecurityException("Settlement reviewer scheduler is retired");
                check.attach(task);
                var grant = check.result.get(check.remainingNanos(), TimeUnit.NANOSECONDS);
                check.requireCurrent();
                requireActive();
                return grant;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new SecurityException("Settlement review permission wait interrupted", interrupted);
            } catch (ExecutionException | TimeoutException unavailable) {
                throw new SecurityException("Settlement review permission unavailable", unavailable);
            } finally {
                check.retire();
                pending.compareAndSet(check, null);
            }
        }

        private SettlementSagaRepository guardedRepository() {
            return new SettlementSagaRepository() {
                @Override public <T> T withExclusiveSaga(UUID id, Supplier<T> action) {
                    requireStart();
                    return repository.withExclusiveSaga(id, () -> { requireStart(); return action.get(); });
                }
                @Override public Optional<SettlementSaga> load(UUID id) { requireActive(); return repository.load(id); }
                @Override public List<SettlementReview> reviews(UUID id) { requireActive(); return repository.reviews(id); }
                @Override public Optional<SettlementAuthorityBinding> authorityBinding(UUID id) {
                    requireActive(); return repository.authorityBinding(id);
                }
                @Override public SettlementReview commitReview(SettlementReview review) {
                    requireActive(); return repository.commitReview(review);
                }
                @Override public SettlementSaga create(SettlementSaga saga) { throw new UnsupportedOperationException("Review only"); }
                @Override public SettlementSaga replace(SettlementSaga saga, long revision) { throw new UnsupportedOperationException("Review only"); }
            };
        }

        private final class PermissionCheck {
            private final long began = System.nanoTime();
            private final CompletableFuture<Authorization> result = new CompletableFuture<>();
            private final AtomicBoolean invoked = new AtomicBoolean();
            private final AtomicBoolean retired = new AtomicBoolean();
            private final AtomicReference<ScheduledTask> task = new AtomicReference<>();

            private long remainingNanos() throws TimeoutException {
                long remaining = permissionNanos - (System.nanoTime() - began);
                if (remaining <= 0) throw new TimeoutException("Settlement review permission deadline exceeded");
                return remaining;
            }

            private void run(Supplier<Authorization> authorize) {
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
                if (retired.get()) throw new SecurityException("Settlement review permission check retired");
            }

            private void attach(ScheduledTask scheduled) {
                task.set(scheduled);
                if (retired.get()) cancelTask(scheduled);
            }

            private void retire() {
                retired.set(true);
                result.completeExceptionally(new SecurityException("Settlement review permission check retired"));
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
            throw new IllegalArgumentException("Review permission timeout must be greater than zero and at most five seconds");
        return timeout.toNanos();
    }

    private static void requireShutdownDuration(Duration duration) {
        if (Objects.requireNonNull(duration, "shutdown duration").isNegative()) throw new IllegalArgumentException("Negative shutdown duration");
        duration.toNanos();
    }
}
