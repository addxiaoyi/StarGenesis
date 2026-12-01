package dev.stargenesis.paper;

import dev.stargenesis.integrations.SettlementExecutionGateway;
import dev.stargenesis.integrations.SettlementGateway;
import dev.stargenesis.integrations.SettlementObserver;
import dev.stargenesis.integrations.SettlementTransfer;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

/** One outstanding request; disk work runs on the worker and provider calls run on the global scheduler. */
final class SettlementCommandExecutor implements AutoCloseable {
    static final String BUSY = "Settlement journal is busy; retry after the pending request.";
    static final String UNAVAILABLE = "Settlement request could not complete; inspect the journal before retrying.";
    private final Consumer<Runnable> global;
    private final Function<String, SettlementRecoveryCommands.Provider> providers;
    private final Function<String, SettlementAdvanceCommands.Provider> executionProviders;
    private final BooleanSupplier executionEnabled;
    private final BooleanSupplier executionAuthority;
    private final ExecutorService worker;
    private final long timeoutMillis;
    private final Object lifecycle = new Object();
    private Request active;
    private int runningCallbacks;
    private volatile boolean closed;

    SettlementCommandExecutor(Consumer<Runnable> global, Function<String, SettlementRecoveryCommands.Provider> providers) {
        this(global, providers, Duration.ofSeconds(5));
    }

    SettlementCommandExecutor(Consumer<Runnable> global, Function<String, SettlementRecoveryCommands.Provider> providers,
                              Duration timeout) {
        this(global, providers, id -> null, () -> false, () -> false, timeout);
    }

    SettlementCommandExecutor(Consumer<Runnable> global, Function<String, SettlementRecoveryCommands.Provider> providers,
                              Function<String, SettlementAdvanceCommands.Provider> executionProviders,
                              BooleanSupplier executionEnabled, BooleanSupplier executionAuthority) {
        this(global, providers, executionProviders, executionEnabled, executionAuthority, Duration.ofSeconds(5));
    }

    SettlementCommandExecutor(Consumer<Runnable> global, Function<String, SettlementRecoveryCommands.Provider> providers,
                              Function<String, SettlementAdvanceCommands.Provider> executionProviders,
                              BooleanSupplier executionEnabled, BooleanSupplier executionAuthority, Duration timeout) {
        this.global = Objects.requireNonNull(global);
        this.providers = Objects.requireNonNull(providers);
        this.executionProviders = Objects.requireNonNull(executionProviders);
        this.executionEnabled = Objects.requireNonNull(executionEnabled);
        this.executionAuthority = Objects.requireNonNull(executionAuthority);
        timeoutMillis = timeout.toMillis();
        if (timeoutMillis < 1 || timeoutMillis > 30_000) throw new IllegalArgumentException("Invalid settlement dispatch timeout");
        worker = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "StarGenesis-settlement-storage");
            thread.setDaemon(true);
            return thread;
        });
    }

    boolean submit(String permission, BooleanSupplier authorized, Function<Request, List<String>> operation,
                   Consumer<List<String>> reply) {
        Objects.requireNonNull(permission);
        Objects.requireNonNull(authorized);
        Objects.requireNonNull(operation);
        Objects.requireNonNull(reply);
        synchronized (lifecycle) {
            if (closed || active != null) return false;
            Request request = new Request(authorized);
            active = request;
            try {
                worker.execute(() -> {
                    try {
                        request.onGlobal(() -> { request.authorize(); return true; });
                        List<String> result = List.copyOf(operation.apply(request));
                        synchronized (lifecycle) { request.committing = false; }
                        request.onGlobal(() -> { request.authorize(); reply.accept(result); return true; });
                    } catch (RuntimeException | LinkageError failure) {
                        if (!closed && !Thread.currentThread().isInterrupted()) {
                            try {
                                request.dispatch(() -> {
                                    reply.accept(List.of(authorized.getAsBoolean() ? UNAVAILABLE
                                            : "StarGenesis: permission denied (" + permission + ")"));
                                    return true;
                                }, true);
                            } catch (RuntimeException | LinkageError unavailable) { /* No late result on an unavailable scheduler. */ }
                        }
                    } finally {
                        synchronized (lifecycle) {
                            request.committing = false;
                            if (active == request) active = null;
                        }
                        if (request.interruptedAfterAdmission) Thread.currentThread().interrupt();
                    }
                });
                return true;
            } catch (RuntimeException failure) {
                active = null;
                return false;
            }
        }
    }

    final class Request implements SettlementRecoveryCommands.CommitGuard {
        private final BooleanSupplier authorized;
        private volatile boolean abandoned;
        // These fields are guarded by lifecycle. Admission marks committing before close can cancel the request.
        private boolean committing;
        private FutureTask<?> pending;
        // Provider selection is confined to the storage worker.
        private SettlementRecoveryCommands.Provider selected;
        private SettlementRecoveryCommands.Provider wrapped;
        private SettlementAdvanceCommands.Provider selectedExecution;
        private SettlementAdvanceCommands.Provider wrappedExecution;
        private boolean executionAdmitted;
        private boolean interruptedAfterAdmission;

        private Request(BooleanSupplier authorized) { this.authorized = authorized; }

        boolean executionEnabled() {
            return onGlobal(() -> { authorize(); return SettlementCommandExecutor.this.executionEnabled.getAsBoolean(); });
        }

        boolean executionAuthority() {
            return onGlobal(() -> { authorize(); return SettlementCommandExecutor.this.executionAuthority.getAsBoolean(); });
        }

        SettlementAdvanceCommands.Provider executionProvider(String id) {
            selectedExecution = onGlobal(() -> { authorizeExecution(); return executionProviders.apply(id); });
            if (selectedExecution == null) return null;
            SettlementExecutionGateway gateway = selectedExecution.gateway();
            wrappedExecution = new SettlementAdvanceCommands.Provider(selectedExecution.grant(), new SettlementExecutionGateway() {
                @Override public String providerId() {
                    return onGlobal(() -> {
                        authorizeExecution();
                        String value = gateway.providerId();
                        authorizeExecution();
                        return value;
                    });
                }
                @Override public void validatePlan(dev.stargenesis.integrations.SettlementPlan plan) {
                    onGlobal(() -> {
                        authorizeExecution();
                        gateway.validatePlan(plan);
                        authorizeExecution();
                        return null;
                    });
                }
                @Override public Observation observe(String key, SettlementTransfer transfer, Operation operation) {
                    throw new IllegalStateException("Settlement execution requires the saved initiator");
                }
                @Override public Result transfer(String key, SettlementTransfer transfer) {
                    throw new IllegalStateException("Settlement execution requires the saved initiator");
                }
                @Override public Result compensate(String key, SettlementTransfer transfer) {
                    throw new IllegalStateException("Settlement execution requires the saved initiator");
                }
                @Override public Observation observe(UUID initiator, String key, SettlementTransfer transfer, Operation operation) {
                    return onGlobal(() -> {
                        authorizeExecution();
                        Observation observation = gateway.observe(initiator, key, transfer, operation);
                        authorizeExecution();
                        return observation;
                    });
                }
                @Override public Result transfer(UUID initiator, String key, SettlementTransfer transfer) {
                    return execute(() -> gateway.transfer(initiator, key, transfer));
                }
                @Override public Result compensate(UUID initiator, String key, SettlementTransfer transfer) {
                    return execute(() -> gateway.compensate(initiator, key, transfer));
                }
            });
            return wrappedExecution;
        }

        private SettlementGateway.Result execute(Callable<SettlementGateway.Result> action) {
            return dispatch(() -> {
                authorizeExecution();
                synchronized (lifecycle) {
                    requireRunning(false);
                    committing = true;
                    executionAdmitted = true;
                }
                return action.call();
            }, false, true);
        }

        void commitExecution(SettlementAdvanceCommands.Provider provider, String expectedProviderId,
                             SettlementRecoveryCommands.CommitAction action) throws IOException {
            if (provider != wrappedExecution || selectedExecution == null)
                throw new IllegalStateException("Unselected settlement execution provider");
            if (!executionAdmitted) {
                dispatch(() -> {
                    authorizeExecution();
                    if (!expectedProviderId.equals(selectedExecution.gateway().providerId()))
                        throw new IllegalStateException("Settlement execution provider identity changed");
                    authorizeExecution();
                    synchronized (lifecycle) {
                        requireRunning(false);
                        committing = true;
                        executionAdmitted = true;
                    }
                    return true;
                }, false, true);
            }
            action.run();
        }

        void commitCancellation(SettlementRecoveryCommands.CommitAction action) throws IOException {
            dispatch(() -> {
                authorize();
                if (!SettlementCommandExecutor.this.executionAuthority.getAsBoolean())
                    throw new IllegalStateException("Settlement cancellation authority changed");
                synchronized (lifecycle) {
                    requireRunning(false);
                    committing = true;
                    executionAdmitted = true;
                }
                return true;
            }, false, true);
            action.run();
        }

        SettlementRecoveryCommands.Provider provider(String id) {
            selected = onGlobal(() -> { authorize(); return providers.apply(id); });
            if (selected == null) return null;
            SettlementObserver observer = selected.observer();
            wrapped = new SettlementRecoveryCommands.Provider(selected.grant(), new SettlementObserver() {
                @Override public String providerId() {
                    return onGlobal(() -> {
                        authorize();
                        String value = observer.providerId();
                        authorize();
                        return value;
                    });
                }
                @Override public SettlementGateway.Observation observe(String key, SettlementTransfer transfer,
                                                                       SettlementGateway.Operation operation) {
                    return onGlobal(() -> {
                        authorize();
                        var observation = observer.observe(key, transfer, operation);
                        authorize();
                        return observation;
                    });
                }
                @Override public SettlementGateway.Observation observe(UUID initiator, String key,
                        SettlementTransfer transfer, SettlementGateway.Operation operation) {
                    return onGlobal(() -> {
                        authorize();
                        var observation = observer.observe(initiator, key, transfer, operation);
                        authorize();
                        return observation;
                    });
                }
            });
            return wrapped;
        }

        @Override public void commit(SettlementRecoveryCommands.Provider provider, String expectedProviderId,
                                     SettlementRecoveryCommands.CommitAction action) throws IOException {
            if (provider != wrapped || selected == null) throw new IllegalStateException("Unselected settlement observer");
            try {
                onGlobal(() -> {
                    authorize();
                    if (!expectedProviderId.equals(selected.observer().providerId()))
                        throw new IllegalStateException("Settlement observer identity changed");
                    authorize();
                    synchronized (lifecycle) {
                        requireRunning(false);
                        committing = true;
                    }
                    return true;
                });
                // An admitted decision/cursor pair may finish during shutdown. A dispatch that timed out never writes.
                if (abandoned) throw new IllegalStateException("Settlement commit dispatch ended");
                action.run();
            } finally {
                synchronized (lifecycle) { committing = false; }
            }
        }

        private void requireRunning(boolean errorReply) {
            if (closed || (!errorReply && abandoned)) throw new IllegalStateException("Settlement request ended");
        }

        private void authorize() {
            requireRunning(false);
            if (!authorized.getAsBoolean()) throw new IllegalStateException("Settlement request authorization ended");
        }

        private void authorizeExecution() {
            authorize();
            if (!SettlementCommandExecutor.this.executionEnabled.getAsBoolean())
                throw new IllegalStateException("Real settlement execution is disabled");
            if (!SettlementCommandExecutor.this.executionAuthority.getAsBoolean())
                throw new IllegalStateException("Settlement execution authority changed");
        }

        private <T> T onGlobal(Callable<T> action) { return dispatch(action, false); }

        private <T> T dispatch(Callable<T> action, boolean errorReply) {
            return dispatch(action, errorReply, false);
        }

        private <T> T dispatch(Callable<T> action, boolean errorReply, boolean preserveAdmission) {
            FutureTask<T> task = new FutureTask<>(() -> {
                synchronized (lifecycle) { requireRunning(errorReply); runningCallbacks++; }
                try { return action.call(); }
                finally { synchronized (lifecycle) { runningCallbacks--; } }
            });
            synchronized (lifecycle) { requireRunning(errorReply); pending = task; }
            try {
                try { global.accept(task); }
                catch (RuntimeException | LinkageError failure) { abandoned = true; throw failure; }
                try {
                    return task.get(timeoutMillis, TimeUnit.MILLISECONDS);
                } catch (InterruptedException failure) {
                    synchronized (lifecycle) {
                        if (!preserveAdmission || !executionAdmitted) {
                            abandoned = true;
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("Settlement dispatch interrupted", failure);
                        }
                    }
                    interruptedAfterAdmission = true;
                    return awaitAdmitted(task);
                } catch (TimeoutException failure) {
                    synchronized (lifecycle) {
                        if (!preserveAdmission || !executionAdmitted) {
                            abandoned = true;
                            throw new IllegalStateException("Settlement global dispatch timed out", failure);
                        }
                    }
                    return awaitAdmitted(task);
                }
            } catch (ExecutionException failure) {
                Throwable cause = failure.getCause();
                if (cause instanceof RuntimeException runtime) throw runtime;
                if (cause instanceof LinkageError linkage) throw linkage;
                throw new IllegalStateException("Settlement provider query failed", cause);
            } finally {
                task.cancel(false);
                synchronized (lifecycle) { if (pending == task) pending = null; }
            }
        }

        private <T> T awaitAdmitted(FutureTask<T> task) throws ExecutionException {
            for (;;) {
                try { return task.get(); }
                catch (InterruptedException failure) { interruptedAfterAdmission = true; }
            }
        }
    }

    @Override public void close() {
        synchronized (lifecycle) {
            closed = true;
            if (active != null && active.committing) {
                worker.shutdown();
            } else {
                if (active != null) {
                    active.abandoned = true;
                    if (active.pending != null) active.pending.cancel(false);
                }
                worker.shutdownNow();
            }
        }
        try {
            if (!worker.awaitTermination(5, TimeUnit.SECONDS))
                throw new IllegalStateException("Settlement storage worker did not stop within five seconds; inspect its journal before restart");
            synchronized (lifecycle) {
                if (runningCallbacks != 0)
                    throw new IllegalStateException("Settlement provider callback has not returned; shutdown is incomplete");
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while stopping settlement storage", failure);
        }
    }
}
