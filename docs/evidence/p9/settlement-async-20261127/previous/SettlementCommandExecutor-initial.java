package dev.stargenesis.paper;

import dev.stargenesis.integrations.SettlementGateway;
import dev.stargenesis.integrations.SettlementObserver;
import dev.stargenesis.integrations.SettlementTransfer;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

/** One outstanding settlement request; disk work stays off tick threads and providers stay on the global scheduler. */
final class SettlementCommandExecutor implements AutoCloseable {
    static final String BUSY = "Settlement journal is busy; retry after the pending request.";
    static final String UNAVAILABLE = "Settlement request could not complete; inspect the journal before retrying.";
    private final Consumer<Runnable> global;
    private final Function<String, SettlementRecoveryCommands.Provider> providers;
    private final ExecutorService worker;
    private final long timeoutMillis;
    private final AtomicBoolean busy = new AtomicBoolean();
    private volatile boolean closed;

    SettlementCommandExecutor(Consumer<Runnable> global, Function<String, SettlementRecoveryCommands.Provider> providers) {
        this(global, providers, Duration.ofSeconds(5));
    }

    SettlementCommandExecutor(Consumer<Runnable> global, Function<String, SettlementRecoveryCommands.Provider> providers,
                              Duration timeout) {
        this.global = Objects.requireNonNull(global);
        this.providers = Objects.requireNonNull(providers);
        timeoutMillis = timeout.toMillis();
        if (timeoutMillis < 1 || timeoutMillis > 30_000) throw new IllegalArgumentException("Invalid settlement dispatch timeout");
        worker = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "StarGenesis-settlement-storage");
            thread.setDaemon(true);
            return thread;
        });
    }

    boolean submit(String permission, BooleanSupplier authorized,
                   Function<Function<String, SettlementRecoveryCommands.Provider>, List<String>> operation,
                   Consumer<List<String>> reply) {
        if (closed || !busy.compareAndSet(false, true)) return false;
        try {
            worker.execute(() -> {
                try {
                    onGlobal(() -> { authorize(authorized); return true; });
                    List<String> result = List.copyOf(operation.apply(id -> provider(id, authorized)));
                    onGlobal(() -> { authorize(authorized); reply.accept(result); return true; });
                } catch (RuntimeException | LinkageError failure) {
                    if (!closed) {
                        try {
                            onGlobal(() -> {
                                reply.accept(List.of(authorized.getAsBoolean() ? UNAVAILABLE
                                        : "StarGenesis: permission denied (" + permission + ")"));
                                return true;
                            });
                        } catch (RuntimeException | LinkageError unavailable) { /* Disabled or unresponsive scheduler: no late work. */ }
                    }
                } finally { busy.set(false); }
            });
            return true;
        } catch (RejectedExecutionException stopped) {
            busy.set(false);
            return false;
        }
    }

    private SettlementRecoveryCommands.Provider provider(String id, BooleanSupplier authorized) {
        var selected = onGlobal(() -> { authorize(authorized); return providers.apply(id); });
        if (selected == null) return null;
        SettlementObserver observer = selected.observer();
        return new SettlementRecoveryCommands.Provider(selected.grant(), new SettlementObserver() {
            @Override public String providerId() {
                return onGlobal(() -> { authorize(authorized); return observer.providerId(); });
            }
            @Override public SettlementGateway.Observation observe(String key, SettlementTransfer transfer,
                                                                   SettlementGateway.Operation operation) {
                return onGlobal(() -> {
                    authorize(authorized);
                    var observation = observer.observe(key, transfer, operation);
                    authorize(authorized);
                    return observation;
                });
            }
        });
    }

    private void authorize(BooleanSupplier authorized) {
        if (closed || !authorized.getAsBoolean()) throw new IllegalStateException("Settlement request authorization ended");
    }

    private <T> T onGlobal(Callable<T> action) {
        if (closed) throw new IllegalStateException("Settlement executor is closed");
        FutureTask<T> task = new FutureTask<>(() -> {
            if (closed) throw new IllegalStateException("Settlement executor is closed");
            return action.call();
        });
        try {
            global.accept(task);
            return task.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Settlement dispatch interrupted", failure);
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof LinkageError linkage) throw linkage;
            throw new IllegalStateException("Settlement provider query failed", cause);
        } catch (TimeoutException failure) {
            throw new IllegalStateException("Settlement global dispatch timed out", failure);
        } finally { task.cancel(false); }
    }

    @Override public void close() {
        closed = true;
        worker.shutdownNow();
        try {
            if (!worker.awaitTermination(5, TimeUnit.SECONDS))
                throw new IllegalStateException("Settlement storage worker did not stop within five seconds");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while stopping settlement storage", failure);
        }
    }
}
