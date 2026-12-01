package dev.stargenesis.paper;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Serializes personal records; preparation and completion belong to the caller's player thread. */
final class PlayerStorageWorker {
    private final String name, busyMessage, expiredMessage, failedMessage;
    static final int MAX_CAPTURE_BYTES = 32 * 1024 * 1024;
    private final ThreadPoolExecutor worker;
    private final PlayerRequestGate requests;
    private final BiConsumer<String, Throwable> warning;
    private final Object lifecycle = new Object();
    private final Set<Job> pending = new HashSet<>();
    private volatile boolean closing, failed;
    private int capturedBytes, runningCallbacks;

    PlayerStorageWorker(String name, String feature, BiConsumer<String, Throwable> warning, LongSupplier clock) {
        this.name = Objects.requireNonNull(name);
        busyMessage = busy(feature);
        expiredMessage = expired(feature);
        failedMessage = feature + "存储服务已暂停，请检查存档并重启后重试。";
        this.warning = Objects.requireNonNull(warning);
        requests = new PlayerRequestGate(clock);
        worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(PlayerRequestGate.MAX_PENDING),
                Thread.ofPlatform().daemon().name("StarGenesis-" + name + "-storage").factory(),
                new ThreadPoolExecutor.AbortPolicy());
    }

    static String busy(String feature) { return feature + "存储请求过于频繁或队列繁忙，请稍后重试。"; }
    static String expired(String feature) { return feature + "存储请求排队已超过 30 秒，请查看最新状态后重试。"; }

    String rejectionMessage() { return failed ? failedMessage : busyMessage; }

    /** Reserves capture space before touching PDC. A false return leaves reporting to the caller. */
    <T> boolean submit(UUID actor, BooleanSupplier connected, int maximumCaptureBytes, Supplier<Prepared<T>> prepare,
                       BiPredicate<Runnable, Runnable> callbacks, Consumer<T> success,
                       Consumer<RuntimeException> failure, Runnable abandoned) {
        return submit(actor, connected, maximumCaptureBytes, prepare, callbacks, success, failure, abandoned, true);
    }

    /** Reports a transaction to its owner without depending on the player's completion scheduler.
     * Connection is still required before starting I/O; result handlers must not access Bukkit. */
    <T> boolean submitTransaction(UUID actor, BooleanSupplier connected, int maximumCaptureBytes, Supplier<Prepared<T>> prepare,
                                  Consumer<T> success, Consumer<RuntimeException> failure, Runnable abandoned) {
        return submit(actor, connected, maximumCaptureBytes, prepare, (work, retired) -> {
            work.run(); return true;
        }, success, failure, abandoned, false);
    }

    private <T> boolean submit(UUID actor, BooleanSupplier connected, int maximumCaptureBytes, Supplier<Prepared<T>> prepare,
                               BiPredicate<Runnable, Runnable> callbacks, Consumer<T> success,
                               Consumer<RuntimeException> failure, Runnable abandoned, boolean requireCompletionConnection) {
        Objects.requireNonNull(connected); Objects.requireNonNull(prepare); Objects.requireNonNull(callbacks);
        Objects.requireNonNull(success); Objects.requireNonNull(failure); Objects.requireNonNull(abandoned);
        if (maximumCaptureBytes < 0 || maximumCaptureBytes > MAX_CAPTURE_BYTES)
            throw new IllegalArgumentException("Invalid capture budget");
        PlayerRequestGate.Permit permit = requests.tryAcquire(actor);
        if (permit == null) return false;
        Job job = new Job(permit, connected, callbacks, abandoned, maximumCaptureBytes, requireCompletionConnection);
        synchronized (lifecycle) {
            if (closing || failed || maximumCaptureBytes > MAX_CAPTURE_BYTES - capturedBytes) {
                permit.close(); return false;
            }
            capturedBytes += maximumCaptureBytes;
            pending.add(job);
        }
        final Prepared<T> prepared;
        try {
            prepared = Objects.requireNonNull(prepare.get());
            if (prepared.bytes() > maximumCaptureBytes) throw new IllegalArgumentException("Capture exceeds reserved space");
        } catch (RuntimeException problem) {
            deliver(job, () -> failure.accept(problem));
            return true;
        } catch (Error problem) { finish(job, true); throw problem; }
        synchronized (lifecycle) {
            if (!pending.contains(job)) return true; // Close already settled the preparation.
            capturedBytes -= job.bytes - prepared.bytes();
            job.bytes = prepared.bytes();
        }
        try {
            worker.execute(() -> execute(job, prepared, success, failure));
            return true;
        } catch (RejectedExecutionException rejected) {
            // If shutdown won the race, it owns the single abandoned notification.
            return !finish(job, false);
        }
    }

    private <T> void execute(Job job, Prepared<T> prepared, Consumer<T> success, Consumer<RuntimeException> failure) {
        Runnable completion;
        try {
            if (!job.connected.getAsBoolean()) { finish(job, true); return; }
            synchronized (lifecycle) {
                if (closing || !pending.contains(job)) return;
                // Closing after this boundary allows the admitted transaction to finish.
            }
            if (!job.permit.current()) completion = () -> failure.accept(new IllegalStateException(expiredMessage));
            else if (failed) completion = () -> failure.accept(new IllegalStateException(failedMessage));
            else {
                T result = prepared.operation().get();
                completion = () -> success.accept(result);
            }
        } catch (IllegalArgumentException | IllegalStateException | SecurityException problem) {
            completion = () -> failure.accept(problem);
        } catch (RuntimeException | LinkageError problem) {
            failed = true;
            warn(name + " storage worker failed; restart and inspect checkpoints", problem);
            completion = () -> failure.accept(new IllegalStateException(failedMessage, problem));
        } catch (Error problem) { failed = true; finish(job, true); throw problem; }
        deliver(job, completion);
    }

    private void deliver(Job job, Runnable completion) {
        boolean scheduled = false;
        try {
            if (!closing) scheduled = job.callbacks.test(() -> {
                final boolean connected;
                try { connected = !job.requireCompletionConnection || job.connected.getAsBoolean(); }
                catch (RuntimeException failure) {
                    finish(job, true); warn("Could not check " + name + " connection", failure); return;
                }
                boolean abandoned;
                synchronized (lifecycle) {
                    if (!pending.contains(job) || job.callbackStarted) return;
                    abandoned = closing || !connected;
                    if (!abandoned) { job.callbackStarted = true; runningCallbacks++; }
                }
                if (abandoned) { finish(job, true); return; }
                try { completion.run(); }
                finally {
                    finish(job, false);
                    synchronized (lifecycle) { runningCallbacks--; lifecycle.notifyAll(); }
                }
            }, () -> abandonCallback(job));
        } catch (RejectedExecutionException | org.bukkit.plugin.IllegalPluginAccessException stopped) {
            // A committed checkpoint remains authoritative if its player callback is unavailable.
        } catch (RuntimeException failure) {
            warn("Could not schedule " + name + " storage completion", failure);
        } finally { if (!scheduled) abandonCallback(job); }
    }

    private void abandonCallback(Job job) {
        synchronized (lifecycle) {
            if (job.callbackStarted) return;
        }
        finish(job, true);
    }

    private boolean finish(Job job, boolean abandoned) {
        synchronized (lifecycle) {
            if (abandoned && job.callbackStarted) return false;
            if (!pending.remove(job)) return false;
            capturedBytes -= job.bytes;
        }
        job.permit.close();
        if (abandoned) {
            try { job.abandoned.run(); }
            catch (RuntimeException failure) { warn("Could not settle abandoned " + name + " storage request", failure); }
        }
        return true;
    }

    private void warn(String message, Throwable failure) {
        try { warning.accept(message, failure); }
        catch (RuntimeException ignored) { /* Diagnostics must not strand permits or shutdown. */ }
    }

    boolean close() {
        List<Job> abandoned;
        synchronized (lifecycle) {
            closing = true; requests.close(); worker.shutdown();
            abandoned = pending.stream().filter(job -> !job.callbackStarted).toList();
        }
        abandoned.forEach(job -> finish(job, true));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try {
            if (worker.awaitTermination(5, TimeUnit.SECONDS)) {
                synchronized (lifecycle) {
                    while (runningCallbacks != 0) {
                        long remaining = deadline - System.nanoTime();
                        if (remaining <= 0) break;
                        TimeUnit.NANOSECONDS.timedWait(lifecycle, remaining);
                    }
                    if (runningCallbacks == 0) return true;
                }
            }
            warn(name + " storage worker or callback exit was not confirmed; inspect checkpoints before restart", null);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt(); warn("Interrupted while waiting for " + name + " storage to stop", failure);
        }
        return false;
    }

    record Prepared<T>(int bytes, Supplier<T> operation) {
        Prepared {
            if (bytes < 0) throw new IllegalArgumentException("Invalid capture size");
            Objects.requireNonNull(operation);
        }
    }

    private static final class Job {
        final PlayerRequestGate.Permit permit;
        final BooleanSupplier connected;
        final BiPredicate<Runnable, Runnable> callbacks;
        final Runnable abandoned;
        final boolean requireCompletionConnection;
        int bytes;
        boolean callbackStarted;
        Job(PlayerRequestGate.Permit permit, BooleanSupplier connected, BiPredicate<Runnable, Runnable> callbacks,
            Runnable abandoned, int bytes, boolean requireCompletionConnection) {
            this.permit = permit; this.connected = connected; this.callbacks = callbacks;
            this.abandoned = abandoned; this.bytes = bytes;
            this.requireCompletionConnection = requireCompletionConnection;
        }
    }
}
