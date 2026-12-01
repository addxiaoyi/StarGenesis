package dev.stargenesis.paper;

import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/** Owns permits across recipient preparation and global commit; transport has a separate budget. */
final class ProtocolTaskQueues implements AutoCloseable {
    private final PlayerRequestGate submissions;
    private final PlayerRequestGate recipients;
    private final PlayerRequestGate forwarding;
    private final PlayerRequestGate notifications;

    ProtocolTaskQueues() { this(System::nanoTime); }

    ProtocolTaskQueues(LongSupplier clock) {
        submissions = new PlayerRequestGate(clock);
        recipients = new PlayerRequestGate(clock);
        forwarding = new PlayerRequestGate(clock, 16, 64, RelayIngressQueue.CARRIER_TOKEN_NANOS, 5_000_000_000L);
        notifications = new PlayerRequestGate(clock, 16, 64, RelayIngressQueue.CARRIER_TOKEN_NANOS, 5_000_000_000L);
    }

    boolean local(UUID sender, UUID recipient, BiPredicate<Runnable, Runnable> entityScheduler,
                  Supplier<Runnable> prepare, Consumer<Runnable> globalScheduler, Runnable unavailable) {
        return localAsync(sender, recipient, entityScheduler, ready -> ready.accept(prepare.get()), globalScheduler, unavailable);
    }

    boolean localAsync(UUID sender, UUID recipient, BiPredicate<Runnable, Runnable> entityScheduler,
                       Consumer<Consumer<Runnable>> prepare, Consumer<Runnable> globalScheduler, Runnable unavailable) {
        return localAsync(acquireSubmission(sender), recipient, entityScheduler, prepare, globalScheduler, unavailable);
    }

    PlayerRequestGate.Permit acquireSubmission(UUID sender) { return submissions.tryAcquire(sender); }

    boolean localAsync(PlayerRequestGate.Permit source, UUID recipient, BiPredicate<Runnable, Runnable> entityScheduler,
                       Consumer<Consumer<Runnable>> prepare, Consumer<Runnable> globalScheduler, Runnable unavailable) {
        if (source == null) return false;
        Runnable abandon = () -> { source.close(); unavailable.run(); };
        try {
            boolean accepted = recipients.scheduleAsync(recipient, entityScheduler, done -> {
                if (!source.current()) { try { source.run(() -> { }, unavailable); } finally { done.run(); } return; }
                var answered = new java.util.concurrent.atomic.AtomicBoolean();
                try {
                    prepare.accept(commit -> {
                        if (!answered.compareAndSet(false, true)) return;
                        try {
                            if (commit == null) { source.close(); return; }
                            globalScheduler.accept(() -> source.run(commit, unavailable));
                        } catch (java.util.concurrent.RejectedExecutionException stopped) { abandon.run(); }
                        catch (RuntimeException | Error failure) { source.close(); throw failure; }
                        finally { done.run(); }
                    });
                } catch (java.util.concurrent.RejectedExecutionException stopped) {
                    if (answered.compareAndSet(false, true)) { try { abandon.run(); } finally { done.run(); } }
                } catch (RuntimeException | Error failure) {
                    if (answered.compareAndSet(false, true)) { source.close(); done.run(); }
                    throw failure;
                }
            }, abandon, abandon);
            if (!accepted) source.close();
            return accepted;
        } catch (RuntimeException | Error failure) { source.close(); throw failure; }
    }

    boolean receive(UUID recipient, BiPredicate<Runnable, Runnable> scheduler, Runnable operation) {
        // Overload, expiry and retirement have no terminal ACK: retain the original source outbox.
        return recipients.schedule(recipient, scheduler, operation, () -> { }, () -> { });
    }

    boolean receiveAsync(UUID recipient, BiPredicate<Runnable, Runnable> scheduler, Consumer<Runnable> operation) {
        return recipients.scheduleAsync(recipient, scheduler, operation, () -> { }, () -> { });
    }

    boolean receiveAsyncChecked(UUID recipient, BiPredicate<Runnable, Runnable> scheduler,
                                BiConsumer<BooleanSupplier, Runnable> operation) {
        return recipients.scheduleAsyncChecked(recipient, scheduler, operation, () -> { }, () -> { });
    }

    boolean forward(UUID carrier, BiPredicate<Runnable, Runnable> scheduler, Runnable operation) {
        return forwarding.schedule(carrier, scheduler, operation, () -> { }, () -> { });
    }

    boolean notify(UUID player, BiPredicate<Runnable, Runnable> scheduler, Runnable operation) {
        return notifications.schedule(player, scheduler, operation, () -> { }, () -> { });
    }

    @Override public void close() {
        submissions.close();
        recipients.close();
        forwarding.close();
        notifications.close();
    }
}
