package dev.stargenesis.paper.communication;

import dev.stargenesis.paper.runtime.PersistentWorker;
import dev.stargenesis.paper.runtime.PlayerCommandQueue;
import dev.stargenesis.paper.runtime.PlayerCommandQueue.Connection;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Serial radio transactions and checkpoints; admission and connection events never wait for disk IO. */
final class RadioRuntime implements AutoCloseable {
    private final PersistentWorker worker;
    private final PlayerCommandQueue commands;
    private final RadioService service;
    private final Logger logger;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean failed = new AtomicBoolean();
    private final AtomicBoolean tickQueued = new AtomicBoolean();
    private volatile boolean shutdownSaved;
    private boolean checkpointFailureReported;

    RadioRuntime(Path directory, int messagesPerTick, Logger logger) throws IOException {
        this.logger = logger;
        worker = PersistentWorker.commands("StarGenesis-Radio", directory.resolve("radio-runtime"), 128);
        try {
            var persistence = new RadioPersistence(directory.resolve("radio-state.json"), RadioProtocol.protocol(),
                    ServiceContractDefinition.protocol(), ServiceContractDefinition.contract());
            service = new RadioService(persistence, messagesPerTick);
            commands = new PlayerCommandQueue(worker, service::disconnected, service::retainOnline);
            logger.info("P4 radio state ready | tick=" + service.tick() + " | retained=" + service.retainedEvidenceCount()
                    + " | active contracts=" + service.activeContracts());
        } catch (IOException | RuntimeException | Error failure) { worker.close(); throw failure; }
    }

    PlayerCommandQueue.Connection connected(UUID player) { return commands.connected(player); }
    Connection connection(UUID player) { return commands.connection(player); }
    boolean isCurrent(Connection connection) { return !isClosed() && commands.isCurrent(connection); }
    void disconnected(UUID player) { commands.disconnected(player); }
    boolean isClosed() { return closed.get() || failed.get(); }
    boolean isStopped() { return closed.get() && worker.isStopped() && shutdownSaved; }

    void execute(Connection connection, Operation operation, Consumer<List<String>> response) {
        if (isClosed()) throw new RejectedExecutionException("Radio admission has stopped");
        commands.execute(connection, () -> {
            if (isClosed()) return;
            List<String> lines;
            try { lines = List.copyOf(operation.run(service)); }
            catch (IOException failure) {
                logger.log(Level.WARNING, "P4 operation was not saved; previous state retained", failure);
                lines = List.of("无线操作未保存，原状态已保留；可稍后重试。");
            } catch (IllegalArgumentException | SecurityException | IllegalStateException failure) {
                lines = List.of("无线操作未完成：" + failure.getMessage());
            }
            if (isCurrent(connection)) response.accept(lines);
        });
    }

    /** At most one tick is queued or executing. Busy hosts slow logical time instead of accumulating ticks. */
    void requestTick() {
        if (isClosed() || !tickQueued.compareAndSet(false, true)) return;
        try {
            worker.execute(() -> {
                try {
                    if (isClosed()) return;
                    service.advance();
                    if (checkpointFailureReported) logger.info("P4 radio checkpoint persistence recovered");
                    checkpointFailureReported = false;
                } catch (IOException failure) {
                    if (!checkpointFailureReported)
                        logger.log(Level.SEVERE, "P4 checkpoint was not saved; previous state retained for retry", failure);
                    checkpointFailureReported = true;
                } catch (RuntimeException failure) {
                    failed.set(true);
                    logger.log(Level.SEVERE, "Virtual radio tick failed; radio stopped", failure);
                } finally { tickQueued.set(false); }
            });
        } catch (RejectedExecutionException fullOrStopped) { tickQueued.set(false); }
    }

    private void finalCheckpoint() {
        try { service.close(); shutdownSaved = true; }
        catch (IOException | RuntimeException failure) {
            logger.log(Level.SEVERE, "Could not persist P4 radio state during shutdown", failure);
        }
    }

    @Override public void close() {
        closed.set(true);
        commands.close();
        worker.shutdown(logger, "Radio", this::finalCheckpoint);
    }

    PersistentWorker.ShutdownResult close(Duration grace, Duration interruptGrace) {
        closed.set(true);
        commands.close();
        return worker.shutdown(grace, interruptGrace, this::finalCheckpoint);
    }

    @FunctionalInterface interface Operation { List<String> run(RadioService service) throws IOException; }
}
