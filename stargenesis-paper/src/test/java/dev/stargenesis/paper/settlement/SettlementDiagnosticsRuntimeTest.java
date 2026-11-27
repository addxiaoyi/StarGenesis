package dev.stargenesis.paper.settlement;

import dev.stargenesis.paper.runtime.PersistentWorker;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import static dev.stargenesis.paper.settlement.SettlementDiagnosticFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class SettlementDiagnosticsRuntimeTest {
    private static final String[] INSPECT = {"inspect", ID.toString()};
    @TempDir Path directory;

    @Test void slowActualFileReadLeavesPlayerRegionResponsiveAndReturnsOneSnapshot() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] original = f.bytes();
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            f.onRead = () -> { entered.countDown(); uninterruptible(release); };
            try {
                f.playerCommand(INSPECT);
                await(entered);
                f.onRegion(() -> assertTrue(f.messages.isEmpty()));
                assertEquals(1, f.reads.get());
            } finally { release.countDown(); }
            until(() -> f.messages.size() == 8);
            assertTrue(f.messages.getFirst().contains("revision=2"));
            assertTrue(f.messages.stream().anyMatch(line -> line.contains("fixture:credits-history")));
            assertArrayEquals(original, f.bytes());
            assertEquals(2, f.callbacks.size());
        }
    }

    @Test void localConsoleUsesGlobalRegionAndPreservesReadOnlyOutput() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] before = f.bytes();
            f.globalCommand(f.console, INSPECT);
            until(() -> f.messages.size() == 8);
            assertTrue(f.callbacks.stream().noneMatch(call -> call.player));
            assertArrayEquals(before, f.bytes());
            assertEquals(1, f.reads.get());
        }
    }

    @Test void boundedOutstandingRequestsIncludeQueuedWorkAndPendingResponses() throws Exception {
        try (var f = new Fixture(directory, 2)) {
            f.manual = true;
            f.playerCommand(INSPECT);
            var first = f.next();
            f.playerCommand(INSPECT);
            f.playerCommand(INSPECT);
            assertEquals(List.of("结算诊断繁忙或已停止，请稍后重试。"), f.messages);
            f.fire(first);
            var response = f.next();
            var second = f.next();
            assertEquals(1, f.reads.get());
            f.playerCommand(INSPECT); // Read completed, but response still owns its slot.
            assertEquals(2, f.messages.size());
            f.fire(response);
            f.fire(second);
            f.fire(f.next());
            f.idle();
            assertEquals(18, f.messages.size());
            assertEquals(2, f.reads.get());
        }
    }

    @Test void permissionRevokedBeforeWorkerCheckPreventsFileAccess() throws Exception {
        try (var f = new Fixture(directory)) {
            f.manual = true;
            f.playerCommand(INSPECT);
            var check = f.next();
            f.onRegion(() -> f.allowed = false);
            f.fire(check);
            f.idle();
            assertEquals(0, f.reads.get());
            assertTrue(f.messages.isEmpty());
        }
    }

    @Test void permissionRevokedDuringReadOrResponseStopsPrivateFields() throws Exception {
        try (var f = new Fixture(directory)) {
            f.manual = true;
            f.playerCommand(INSPECT);
            f.fire(f.next());
            var response = f.next();
            f.onRegion(() -> f.allowed = false);
            f.fire(response);
            assertTrue(f.messages.isEmpty());
            f.onRegion(() -> f.allowed = true);
            f.playerCommand(INSPECT);
            f.fire(f.next());
            f.onSend = () -> f.allowed = false;
            f.fire(f.next());
            assertEquals(1, f.messages.size());
            assertTrue(f.messages.getFirst().startsWith("结算 "));
        }
    }

    @Test void disconnectReplacementDisableAndServerChangeSuppressCompletedResponse() throws Exception {
        for (String mode : List.of("offline", "replacement", "disabled", "server")) {
            try (var f = new Fixture(directory.resolve(mode))) {
                f.manual = true;
                f.playerCommand(INSPECT);
                f.fire(f.next());
                var response = f.next();
                f.onRegion(() -> {
                    switch (mode) {
                        case "offline" -> f.online = false;
                        case "replacement" -> f.player = f.newPlayer();
                        case "disabled" -> f.enabled = false;
                        default -> f.sameServer = false;
                    }
                });
                f.fire(response);
                f.fire(response);
                assertEquals(1, f.reads.get());
                assertTrue(f.messages.isEmpty());
            }
        }
    }

    @Test void duplicateOrRetiredCallbacksCannotRepeatReadsOrResponses() throws Exception {
        try (var f = new Fixture(directory)) {
            f.manual = true;
            f.playerCommand(INSPECT);
            var check = f.next();
            f.fire(check);
            f.fire(check);
            var response = f.next();
            f.fire(response);
            f.fire(response);
            check.retire(); response.retire();
            f.idle();
            assertEquals(1, f.reads.get());
            assertEquals(8, f.messages.size());
        }
    }

    @Test void schedulerRejectionRetirementNullLinkageAndWrongThreadReleaseCapacity() throws Exception {
        try (var f = new Fixture(directory, 1)) {
            for (String mode : List.of("exception", "linkage", "null", "retired", "wrong-thread", "callback-then-retired")) {
                f.scheduleMode = mode;
                f.playerCommand(INSPECT);
                f.idle();
                assertEquals(0, f.reads.get(), mode);
                assertTrue(f.messages.isEmpty(), mode);
            }
            f.scheduleMode = "normal";
            f.playerCommand(INSPECT);
            until(() -> f.messages.size() == 8);
        }
    }

    @Test void permissionWaitHasWallClockTimeoutAndLateCallbackCannotRead() throws Exception {
        try (var f = new Fixture(directory, 1, Duration.ofMillis(250), System::nanoTime)) {
            f.manual = true;
            f.playerCommand(INSPECT);
            var check = f.next();
            f.idle(); // Worker proceeds after bounded permission wait, without callback execution.
            f.fire(check);
            assertTrue(check.cancels.get() > 0);
            assertEquals(0, f.reads.get());
            assertTrue(f.messages.isEmpty());
        }
    }

    @Test void expiredQueuedRequestNeverReadsAndExpiredResponseNeverSends() throws Exception {
        var time = new AtomicLong();
        try (var f = new Fixture(directory, 2, Duration.ofSeconds(1), time::get)) {
            f.manual = true;
            f.playerCommand(INSPECT);
            var check = f.next();
            time.addAndGet(TimeUnit.SECONDS.toNanos(2));
            f.fire(check);
            f.idle();
            assertEquals(0, f.reads.get());
            f.playerCommand(INSPECT);
            f.fire(f.next());
            var response = f.next();
            time.addAndGet(TimeUnit.SECONDS.toNanos(2));
            f.fire(response);
            assertEquals(1, f.reads.get());
            assertTrue(f.messages.isEmpty());
        }
    }

    @Test void readThatFinishesAfterDeadlineDiscardsOutput() throws Exception {
        var time = new AtomicLong();
        try (var f = new Fixture(directory, 2, Duration.ofSeconds(1), time::get)) {
            f.onRead = () -> time.addAndGet(TimeUnit.SECONDS.toNanos(2));
            f.playerCommand(INSPECT);
            f.idle();
            assertEquals(1, f.reads.get());
            assertTrue(f.messages.isEmpty());
            assertEquals(1, f.callbacks.size());
        }
    }

    @Test void shutdownWakesWaitAndCancelsQueuedAndLateResponses() throws Exception {
        try (var f = new Fixture(directory)) {
            f.manual = true;
            f.playerCommand(INSPECT);
            var check = f.next();
            f.playerCommand(INSPECT);
            var stopped = f.runtime.shutdown(Duration.ofSeconds(2), Duration.ZERO);
            assertTrue(stopped.complete(), stopped.toString());
            assertFalse(stopped.forced());
            f.fire(check);
            f.playerCommand(INSPECT);
            assertTrue(f.controller.isStopped());
            assertEquals(0, f.reads.get());
            assertTrue(f.messages.isEmpty());
        }
    }

    @Test void uncooperativeFileReadKeepsLeaseAcrossShutdownAndCannotReplyLater() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] before = f.bytes();
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            f.onRead = () -> { entered.countDown(); uninterruptible(release); };
            try {
                f.playerCommand(INSPECT);
                await(entered);
                var stopped = f.runtime.shutdown(Duration.ZERO, Duration.ofMillis(20));
                assertFalse(stopped.complete());
                assertFalse(stopped.directoryReleased());
                assertThrows(IOException.class, () -> SettlementDiagnosticsController.open(f.plugin, directory));
            } finally { release.countDown(); }
            assertTrue(f.runtime.shutdown(Duration.ofSeconds(2), Duration.ZERO).complete());
            assertTrue(f.messages.isEmpty());
            assertArrayEquals(before, f.bytes());
            try (var replacement = SettlementDiagnosticsController.open(f.plugin, directory)) {
                f.onRegion(() -> replacement.handle(f.player, INSPECT));
                until(() -> f.messages.size() == 8);
            }
        }
    }

    @Test void shutdownAfterReadSuppressesPendingResponseAndCompletesCleanly() throws Exception {
        try (var f = new Fixture(directory)) {
            f.manual = true;
            f.playerCommand(INSPECT);
            f.fire(f.next());
            var response = f.next();
            assertTrue(f.runtime.shutdown(Duration.ofSeconds(2), Duration.ZERO).complete());
            f.fire(response);
            assertTrue(f.messages.isEmpty());
            assertEquals(1, f.reads.get());
        }
    }

    @Test void storageFailureIsSanitizedOnTheOwningRegion() throws Exception {
        try (var f = new Fixture(directory)) {
            f.onRead = () -> { throw new IllegalStateException("C:/private/customers/secret"); };
            f.playerCommand(INSPECT);
            until(() -> !f.messages.isEmpty());
            assertEquals(List.of("结算记录暂不可读或完整性校验失败；本次未更改记录。"), f.messages);
        }
    }

    @Test void remoteConsolePollsSameQueryWithoutBackgroundSenderAccessOrLostResponse() throws Exception {
        try (var f = new Fixture(directory)) {
            f.globalCommand(f.remote, INSPECT);
            assertEquals(List.of("查询处理中，请稍后重试同一命令获取结果。"), f.messages);
            f.idle();
            f.messages.clear();
            f.globalCommand(f.remote, INSPECT);
            assertEquals(8, f.messages.size());
            assertEquals(1, f.reads.get());
            assertTrue(f.callbacks.isEmpty());
            f.messages.clear();
            f.globalCommand(f.remote, INSPECT);
            assertEquals(1, f.messages.size());
            f.idle();
            assertEquals(2, f.reads.get());
        }
    }

    @Test void pollingChecksCurrentPermissionAndExactQueryBeforeConsumingResults() throws Exception {
        try (var f = new Fixture(directory)) {
            f.globalCommand(f.remote, INSPECT);
            f.idle();
            f.allowed = false;
            f.messages.clear();
            f.globalCommand(f.remote, INSPECT);
            assertTrue(f.messages.getFirst().contains("permission denied"));
            f.allowed = true;
            f.messages.clear();
            f.globalCommand(f.remote, new String[]{"review", ID.toString(), new UUID(1, 0).toString()});
            assertEquals(List.of("查询处理中，请稍后重试同一命令获取结果。"), f.messages);
            f.idle();
            f.messages.clear();
            // Every current holder of this permission can inspect every saga; no original sender is retained.
            f.globalCommand(f.otherRemote, INSPECT);
            assertEquals(8, f.messages.size());
            f.messages.clear();
            f.globalCommand(f.remote, new String[]{"review", ID.toString(), new UUID(1, 0).toString()});
            assertEquals(9, f.messages.size());
            assertTrue(f.messages.stream().anyMatch(line -> line.contains("case=case-0")));
            assertEquals(2, f.reads.get());
        }
    }

    @Test void pollingResultsConsumeCapacityUntilCollectedOrExpired() throws Exception {
        var time = new AtomicLong();
        try (var f = new Fixture(directory, 1, Duration.ofSeconds(1), time::get)) {
            f.globalCommand(f.remote, INSPECT);
            f.idle();
            f.messages.clear();
            f.globalCommand(f.remote, new String[]{"reviews", ID.toString()});
            assertEquals(List.of("结算诊断繁忙或已停止，请稍后重试。"), f.messages);
            time.addAndGet(TimeUnit.SECONDS.toNanos(2));
            f.messages.clear();
            f.globalCommand(f.remote, INSPECT);
            assertEquals(List.of("查询处理中，请稍后重试同一命令获取结果。"), f.messages);
            f.idle();
            assertEquals(2, f.reads.get());
        }
    }

    @Test void pollingDuplicateRequestsAndChangedArgumentArraysDoNotChangeQueuedQuery() throws Exception {
        try (var f = new Fixture(directory)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            f.onRead = () -> { entered.countDown(); uninterruptible(release); };
            String[] args = INSPECT.clone();
            try {
                f.globalCommand(f.remote, args);
                args[1] = new UUID(0, 33).toString();
                await(entered);
                f.globalCommand(f.remote, INSPECT);
                assertEquals(1, f.reads.get());
            } finally { release.countDown(); }
            f.idle();
            f.messages.clear();
            f.globalCommand(f.remote, INSPECT);
            assertTrue(f.messages.getFirst().contains(ID.toString()));
            assertEquals(1, f.reads.get());
        }
    }

    @Test void wrongThreadDeniedInvalidStatusAndTabRequestsNeverReachWorker() throws Exception {
        try (var f = new Fixture(directory)) {
            f.controller.handle(f.player, INSPECT);
            assertTrue(f.controller.complete(f.player, new String[]{""}).isEmpty());
            assertTrue(f.messages.isEmpty());
            f.onRegion(() -> f.allowed = false);
            f.playerCommand(INSPECT);
            f.onRegion(() -> f.allowed = true);
            f.playerCommand(new String[]{"status"});
            f.playerCommand(new String[]{"inspect", "../private"});
            f.onRegion(() -> assertEquals(List.of("reviews", "review"), f.controller.complete(f.player, new String[]{"re"})));
            assertEquals(0, f.reads.get());
            assertTrue(f.callbacks.isEmpty());
        }
    }

    @Test void responseFailureDoesNotRetainCapacityOrRedirectRecordToConsole() throws Exception {
        try (var f = new Fixture(directory, 1)) {
            f.onSend = () -> { throw new IllegalStateException("Client disconnected during send"); };
            f.playerCommand(INSPECT);
            until(() -> f.messages.size() == 1);
            f.onRegion(() -> { });
            f.onSend = () -> { };
            f.messages.clear();
            f.playerCommand(INSPECT);
            until(() -> f.messages.size() == 8);
            assertTrue(f.callbacks.stream().allMatch(call -> call.player));
        }
    }

    private static void until(BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(2);
        assertTrue(condition.getAsBoolean(), "Timed out awaiting asynchronous diagnostic outcome");
    }

    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
    }

    private static void uninterruptible(CountDownLatch latch) {
        boolean interrupted = false;
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try {
            while (true) {
                try { assertTrue(latch.await(Math.max(0, end - System.nanoTime()), TimeUnit.NANOSECONDS)); return; }
                catch (InterruptedException ignored) { interrupted = true; }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }

    private static final class Fixture implements AutoCloseable {
        private final AtomicReference<Thread> regionThread = new AtomicReference<>(), globalThread = new AtomicReference<>();
        private final ExecutorService region = executor("diagnostic-player-region", regionThread), global = executor("diagnostic-global-region", globalThread);
        private final List<String> messages = new CopyOnWriteArrayList<>();
        private final List<Callback> callbacks = new CopyOnWriteArrayList<>();
        private final BlockingQueue<Callback> pending = new LinkedBlockingQueue<>();
        private final AtomicInteger reads = new AtomicInteger();
        private volatile boolean enabled = true, online = true, allowed = true, sameServer = true, manual;
        private volatile String scheduleMode = "normal";
        private volatile Runnable onRead = () -> { }, onSend = () -> { };
        private volatile Player player;
        private final ConsoleCommandSender console;
        private final RemoteConsoleCommandSender remote, otherRemote;
        private final Plugin plugin;
        private final EntityScheduler entityScheduler;
        private final FileSettlementSagaRepository store;
        private final Path directory;
        private final PersistentWorker worker;
        private final SettlementDiagnosticsRuntime runtime;
        private final SettlementDiagnosticsController controller;

        private Fixture(Path directory) throws IOException { this(directory, 4); }
        private Fixture(Path directory, int capacity) throws IOException { this(directory, capacity, Duration.ofSeconds(10), System::nanoTime); }
        @SuppressWarnings("unchecked")
        private Fixture(Path directory, int capacity, Duration lifetime, LongSupplier time) throws IOException {
            this.directory = directory;
            entityScheduler = proxy(EntityScheduler.class, (method, args) -> {
                assertEquals("run", method);
                return schedule(true, (Consumer<ScheduledTask>) args[1], (Runnable) args[2]);
            });
            var globalScheduler = proxy(GlobalRegionScheduler.class, (method, args) -> {
                assertEquals("run", method);
                return schedule(false, (Consumer<ScheduledTask>) args[1], () -> { });
            });
            player = newPlayer();
            console = sender(ConsoleCommandSender.class);
            remote = sender(RemoteConsoleCommandSender.class);
            otherRemote = sender(RemoteConsoleCommandSender.class);
            var server = proxy(Server.class, (method, args) -> switch (method) {
                case "isOwnedByCurrentRegion" -> Thread.currentThread() == regionThread.get();
                case "isGlobalTickThread" -> Thread.currentThread() == globalThread.get();
                case "getPlayer" -> { assertSame(regionThread.get(), Thread.currentThread()); assertEquals(REVIEWER, args[0]); yield player; }
                case "getConsoleSender" -> console;
                case "getGlobalRegionScheduler" -> globalScheduler;
                default -> throw new AssertionError(method);
            });
            plugin = proxy(Plugin.class, (method, args) -> switch (method) {
                case "getServer" -> sameServer ? server : null;
                case "isEnabled" -> enabled;
                default -> throw new AssertionError(method);
            });
            store = new FileSettlementSagaRepository(directory);
            seed(store, true, 1);
            worker = PersistentWorker.commands("test-diagnostic-worker", directory.resolve(".diagnostics"), capacity);
            runtime = new SettlementDiagnosticsRuntime(plugin, worker, capacity, lifetime, time);
            controller = new SettlementDiagnosticsController(id -> {
                assertNotSame(regionThread.get(), Thread.currentThread());
                assertNotSame(globalThread.get(), Thread.currentThread());
                reads.incrementAndGet(); onRead.run(); return store.inspect(id);
            }, runtime);
        }

        private ScheduledTask schedule(boolean player, Consumer<ScheduledTask> action, Runnable retired) {
            assertNotSame(regionThread.get(), Thread.currentThread());
            assertNotSame(globalThread.get(), Thread.currentThread());
            if (scheduleMode.equals("exception")) throw new RejectedExecutionException("Test scheduling rejected");
            if (scheduleMode.equals("linkage")) throw new NoClassDefFoundError("Test scheduler missing");
            if (scheduleMode.equals("null")) return null;
            var call = new Callback(player, action, retired);
            callbacks.add(call);
            if (scheduleMode.equals("retired")) call.retire();
            else if (scheduleMode.equals("wrong-thread")) call.run();
            else if (scheduleMode.equals("callback-then-retired")) { fire(call); call.retire(); }
            else if (manual) pending.add(call);
            else (player ? region : global).execute(call::run);
            return call.task;
        }

        private Player newPlayer() {
            return proxy(Player.class, (method, args) -> {
                assertSame(regionThread.get(), Thread.currentThread(), "Player access on wrong thread");
                return switch (method) {
                    case "getUniqueId" -> REVIEWER;
                    case "getScheduler" -> entityScheduler;
                    case "isOnline" -> online;
                    default -> senderCall(method, args);
                };
            });
        }
        private <T extends CommandSender> T sender(Class<T> type) {
            return proxy(type, (method, args) -> {
                assertSame(globalThread.get(), Thread.currentThread(), "Console access on wrong thread");
                return senderCall(method, args);
            });
        }
        private Object senderCall(String method, Object[] args) {
            return switch (method) {
                case "hasPermission" -> { assertEquals(SettlementDiagnosticsController.PERMISSION, args[0]); yield allowed; }
                case "sendMessage" -> { messages.add((String) args[0]); onSend.run(); yield null; }
                default -> throw new AssertionError(method);
            };
        }
        private void playerCommand(String[] args) { onRegion(() -> assertTrue(controller.handle(player, args))); }
        private void globalCommand(CommandSender sender, String[] args) { onGlobal(() -> assertTrue(controller.handle(sender, args))); }
        private void onRegion(Runnable task) { run(region, task); }
        private void onGlobal(Runnable task) { run(global, task); }
        private void fire(Callback callback) { run(callback.player ? region : global, callback::run); }
        private Callback next() throws InterruptedException { var call = pending.poll(5, TimeUnit.SECONDS); assertNotNull(call); return call; }
        private void idle() {
            var marker = new CountDownLatch(1);
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (true) {
                try { worker.execute(marker::countDown); break; }
                catch (RejectedExecutionException full) {
                    if (worker.isShutdown() || System.nanoTime() >= end) throw full;
                    try { Thread.sleep(2); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError(interrupted); }
                }
            }
            await(marker);
        }
        private byte[] bytes() throws IOException { return Files.readAllBytes(directory.resolve(ID + ".settlement.json")); }
        @Override public void close() {
            try { assertTrue(runtime.shutdown(Duration.ofSeconds(2), Duration.ofSeconds(1)).complete()); }
            finally { shutdown(region); shutdown(global); }
        }
    }

    private static final class Callback {
        private final boolean player;
        private final Consumer<ScheduledTask> action;
        private final Runnable retired;
        private final AtomicInteger cancels = new AtomicInteger();
        private final ScheduledTask task = proxy(ScheduledTask.class, (method, args) -> {
            assertEquals("cancel", method); cancels.incrementAndGet(); return ScheduledTask.CancelledState.CANCELLED_BY_CALLER;
        });
        private Callback(boolean player, Consumer<ScheduledTask> action, Runnable retired) { this.player = player; this.action = action; this.retired = retired; }
        private void run() { action.accept(task); }
        private void retire() { retired.run(); }
    }
    private static ExecutorService executor(String name, AtomicReference<Thread> ref) {
        return Executors.newSingleThreadExecutor(task -> { var thread = new Thread(task, name); thread.setDaemon(true); ref.set(thread); return thread; });
    }
    private static void run(ExecutorService executor, Runnable task) {
        try { executor.submit(task).get(5, TimeUnit.SECONDS); }
        catch (ExecutionException failure) {
            if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
            if (failure.getCause() instanceof Error error) throw error;
            throw new AssertionError(failure.getCause());
        } catch (Exception failure) { throw new AssertionError(failure); }
    }
    private static void shutdown(ExecutorService executor) {
        executor.shutdownNow();
        try { assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS)); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
    }
    @FunctionalInterface private interface Call { Object invoke(String method, Object[] args); }
    private static <T> T proxy(Class<T> type, Call call) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (instance, method, args) -> call.invoke(method.getName(), args)));
    }
}
