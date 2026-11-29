package dev.stargenesis.paper.ecology;

import dev.stargenesis.paper.runtime.PersistentWorker;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import net.kyori.adventure.text.Component;
import dev.stargenesis.sim.EcologyReplayVerifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class EcologyCommandAuthorizationTest {
    @TempDir Path directory;
    private static final UUID OWNER = new UUID(0, 9101);

    @Test void queuedResetCannotDeleteTheTankAfterPermissionIsWithdrawn() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] before = f.seed();
            try (var gate = f.block()) {
                f.command("reset"); f.onRegion(() -> f.allowed = false);
            }
            f.finish(); assertTrue(Files.exists(f.file()), "Revoked reset deleted the saved tank");
            assertArrayEquals(before, Files.readAllBytes(f.file())); assertTrue(f.messages.isEmpty());
        }
    }

    @Test void queuedResetCannotDeleteTheTankAfterPlayerDisconnects() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] before = f.seed();
            try (var gate = f.block()) {
                f.command("reset"); f.onRegion(() -> f.online = false);
            }
            f.finish(); assertTrue(Files.exists(f.file()), "Offline reset deleted the saved tank");
            assertArrayEquals(before, Files.readAllBytes(f.file())); assertTrue(f.messages.isEmpty());
        }
    }

    @Test void permissionWithdrawalBetweenResponseLinesStopsTheDashboard() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] before = f.seed(); f.onSend = () -> f.allowed = false;
            f.command("dashboard"); f.finish();
            assertEquals(1, f.messages.size(), "Permission must be checked before every line");
            assertArrayEquals(before, Files.readAllBytes(f.file()));
        }
    }

    @Test void authorizedCommandsPersistReplayAndAllowExplicitReset() throws Exception {
        try (var f = new Fixture(directory)) {
            f.command("start", "42"); f.finish(); assertTrue(Files.exists(f.file()));
            f.messages.clear(); f.command("program", "producer", "1", "32", "128", "0"); f.finish();
            assertTrue(f.messages.getFirst().contains("Matter program applied"));
            f.command("step", "3"); f.finish();
            var replay = f.persistence.load(OWNER).orElseThrow(); assertEquals(4, replay.frames().size());
            assertTrue(EcologyReplayVerifier.verify(replay).passed());
            f.messages.clear(); f.command("replay"); f.finish(); assertTrue(f.messages.getFirst().contains("回放通过"));
            f.command("reset"); f.finish(); assertFalse(Files.exists(f.file()));
        }
    }

    @Test void deniedAdmissionSchedulesNothingAndCannotReadOrDeleteTheTank() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] before = f.seed(); f.onRegion(() -> f.allowed = false);
            for (String operation : List.of("reset", "dashboard", "replay", "step")) f.command(operation);
            f.idle(); assertTrue(f.pending.isEmpty()); assertEquals(4, f.messages.size());
            assertTrue(f.messages.stream().allMatch(line -> line.contains("permission denied")));
            assertArrayEquals(before, Files.readAllBytes(f.file()));
        }
    }

    @Test void reconnectRetiresQueuedCommandsEvenWhenThePlayerObjectIsReused() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] before = f.seed();
            try (var gate = f.block()) { f.command("reset"); f.reconnect(); }
            f.finish(); assertTrue(f.pending.isEmpty()); assertArrayEquals(before, Files.readAllBytes(f.file()));
            f.command("step", "1"); f.finish(); assertEquals(1, f.persistence.load(OWNER).orElseThrow().frames().size());
        }
    }

    @Test void replacementPlayerCannotAuthorizeTheOriginalPendingReset() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] before = f.seed(); f.command("reset"); var check = f.next();
            f.onRegion(() -> f.player = f.player()); f.fire(check); f.finish();
            assertArrayEquals(before, Files.readAllBytes(f.file())); assertTrue(f.messages.isEmpty());
            f.command("dashboard"); f.finish(); assertFalse(f.messages.isEmpty());
        }
    }

    @Test void disabledOfflineAndChangedServerContextsRejectPendingMutations() throws Exception {
        for (String mode : List.of("disabled", "offline", "server")) {
            try (var f = new Fixture(directory.resolve(mode))) {
                byte[] before = f.seed(); f.command("reset"); var check = f.next();
                f.onRegion(() -> { if (mode.equals("disabled")) f.enabled = false; else if (mode.equals("offline")) f.online = false; else f.sameServer = false; });
                f.fire(check); f.finish(); assertArrayEquals(before, Files.readAllBytes(f.file())); assertTrue(f.messages.isEmpty());
            }
        }
    }

    @Test void regionOwnershipIsRequiredAtAdmissionAndAuthorization() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] before = f.seed(); assertTrue(f.controller.handle(f.player, new String[]{"reset"}));
            assertTrue(f.pending.isEmpty());
            f.mode = "wrong-thread"; f.command("reset"); f.finish();
            assertArrayEquals(before, Files.readAllBytes(f.file())); assertTrue(f.messages.isEmpty());
        }
    }

    @Test void schedulerFailuresAndRetirementCannotAuthorizeOrDelete() throws Exception {
        for (String mode : List.of("null", "throw", "linkage", "retired", "grant-retired")) {
            try (var f = new Fixture(directory.resolve(mode))) {
                byte[] before = f.seed(); f.mode = mode; f.command("reset"); f.finish();
                assertArrayEquals(before, Files.readAllBytes(f.file()));
            }
        }
    }

    @Test void permissionLookupFailureIsDeniedWithoutExposingTheException() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] before = f.seed(); f.command("reset"); var check = f.next();
            f.failPermission = true; f.fire(check); f.finish();
            assertArrayEquals(before, Files.readAllBytes(f.file())); assertTrue(f.messages.isEmpty());
        }
    }

    @Test void permissionTimeoutIgnoresLateAndRepeatedCallbacks() throws Exception {
        try (var f = new Fixture(directory, Duration.ofMillis(40))) {
            byte[] before = f.seed(); f.command("reset"); var check = f.next();
            f.idle(); assertTrue(check.cancels.get() > 0); f.fire(check); f.fire(check); f.finish();
            assertArrayEquals(before, Files.readAllBytes(f.file()));
            assertEquals(1, f.messages.size()); assertTrue(f.messages.getFirst().contains("尚未执行"));
        }
    }

    @Test void expiredQueueRequestNeverSchedulesItsPermissionCheck() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] before = f.seed();
            try (var gate = f.block()) { f.command("reset"); f.clock.set(Duration.ofSeconds(30).toNanos()); }
            f.finish(); assertEquals(1, f.scheduled.get());
            assertArrayEquals(before, Files.readAllBytes(f.file())); assertTrue(f.messages.getFirst().contains("尚未执行"));
        }
    }

    @Test void startDeadlineIsRecheckedAfterRegionPermissionLookup() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] before = f.seed(); f.command("reset"); var check = f.next();
            f.onPermission = () -> f.clock.set(Duration.ofSeconds(30).toNanos()); f.fire(check); f.finish();
            assertArrayEquals(before, Files.readAllBytes(f.file())); assertTrue(f.messages.getFirst().contains("尚未执行"));
        }
    }

    @Test void repeatedPermissionAndReplyCallbacksCannotReplayAnAuthorizedStep() throws Exception {
        try (var f = new Fixture(directory)) {
            f.seed(); f.command("step", "1"); var check = f.next(); f.fire(check); f.fire(check); f.idle();
            var response = f.next(); f.fire(response); var lines = List.copyOf(f.messages); f.fire(response); f.fire(check);
            f.idle(); assertEquals(lines, f.messages); assertFalse(lines.isEmpty());
            assertEquals(1, f.persistence.load(OWNER).orElseThrow().frames().size());
        }
    }

    @Test void revokedReplyCannotUndoOrRepeatAnAlreadyCommittedStep() throws Exception {
        try (var f = new Fixture(directory)) {
            f.seed(); f.command("step", "1"); f.fire(f.next()); f.idle(); var response = f.next();
            byte[] committed = Files.readAllBytes(f.file()); f.allowed = false; f.fire(response); f.fire(response);
            assertTrue(f.messages.isEmpty()); assertEquals(1, f.persistence.load(OWNER).orElseThrow().frames().size());
            assertArrayEquals(committed, Files.readAllBytes(f.file()));
        }
    }

    @Test void replySendFailureAndRetirementKeepTheCommittedStateWithoutRetrying() throws Exception {
        for (boolean retire : List.of(false, true)) {
            try (var f = new Fixture(directory.resolve(Boolean.toString(retire)))) {
                f.seed(); f.command("step", "1"); f.fire(f.next()); f.idle(); var response = f.next();
                if (retire) response.retire.run(); else f.failSend = true;
                f.fire(response); f.fire(response); f.finish(); assertTrue(f.messages.isEmpty());
                assertEquals(1, f.persistence.load(OWNER).orElseThrow().frames().size());
            }
        }
    }

    @Test void closeCancelsAuthorizationAndReleasesTheDirectoryBeforeLateCallbacks() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] before = f.seed(); f.command("reset"); var check = f.next();
            f.controller.close(); assertTrue(f.controller.isStopped()); f.fire(check); f.fire(check);
            assertArrayEquals(before, Files.readAllBytes(f.file())); assertTrue(f.messages.isEmpty());
            try (var next = PersistentWorker.commands("ecology-after-close", directory, 1)) { assertFalse(next.isShutdown()); }
            f.command("reset"); assertArrayEquals(before, Files.readAllBytes(f.file()));
        }
    }

    @Test void fullQueueRejectsNewCommandsAndDisconnectStillRetiresAllQueuedWork() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] before = f.seed();
            try (var gate = f.block()) {
                for (int i = 0; i < 128; i++) f.command("reset");
                f.command("reset"); assertEquals(1, f.messages.size()); assertTrue(f.messages.getFirst().contains("队列已满"));
                f.reconnect();
            }
            f.finish(); assertTrue(f.pending.isEmpty()); assertArrayEquals(before, Files.readAllBytes(f.file()));
            f.command("step", "1"); f.finish(); assertEquals(1, f.persistence.load(OWNER).orElseThrow().frames().size());
        }
    }

    @Test void diskFailurePreservesOriginalBytesAndDoesNotExposePathsThenExplicitRetryWorks() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] before = f.seed(); Path temporary = f.file().resolveSibling(f.file().getFileName() + ".tmp");
            Files.createDirectory(temporary); f.command("step", "1"); f.finish();
            assertArrayEquals(before, Files.readAllBytes(f.file())); assertEquals(1, f.messages.size());
            assertTrue(f.messages.getFirst().contains("存档未能读写")); assertFalse(f.messages.getFirst().contains(directory.toString()));
            Files.delete(temporary); f.messages.clear(); f.command("step", "1"); f.finish();
            assertEquals(1, f.persistence.load(OWNER).orElseThrow().frames().size()); assertFalse(f.messages.isEmpty());
        }
    }

    @Test void malformedProgramInputPreservesHistoryAndUsesBoundedPlainText() throws Exception {
        try (var f = new Fixture(directory)) {
            byte[] before = f.seed();
            f.command("program", "producer", "1", "64", "128", "0"); f.finish();
            assertTrue(f.messages.getFirst().contains("操作未完成")); assertArrayEquals(before, Files.readAllBytes(f.file()));
            f.messages.clear(); f.command("program", "§\n" + "x".repeat(600), "1", "32", "128", "0"); f.finish();
            String line = f.messages.getFirst(); assertFalse(line.contains("§")); assertFalse(line.contains("\n"));
            assertTrue(line.codePointCount(0, line.length()) <= 512); assertArrayEquals(before, Files.readAllBytes(f.file()));
        }
    }

    @Test void permissionWithdrawalAfterOperationStartsDoesNotRollBackItsCommit() throws Exception {
        try (var f = new Fixture(directory)) {
            f.seed();
            synchronized (f.persistence) {
                f.command("step", "1"); f.fire(f.next());
                f.awaitStorageLock(); f.allowed = false;
            }
            f.finish(); assertEquals(1, f.persistence.load(OWNER).orElseThrow().frames().size());
            assertTrue(f.messages.isEmpty(), "Reply must still require current permission after a committed write");
        }
    }

    @Test void queuedArgumentsAreCopiedBeforeReturningToTheCaller() throws Exception {
        try (var f = new Fixture(directory)) {
            f.seed(); String[] request = {"step", "1"};
            try (var gate = f.block()) { f.command(request); request[1] = "20"; }
            f.finish(); assertEquals(1, f.persistence.load(OWNER).orElseThrow().frames().size());
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Path root;
        final AtomicReference<Thread> regionThread = new AtomicReference<>();
        final AtomicReference<Thread> workerThread = new AtomicReference<>();
        final ExecutorService region = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "ecology-test-region"); thread.setDaemon(true); regionThread.set(thread); return thread;
        });
        final BlockingQueue<Callback> pending = new LinkedBlockingQueue<>();
        final List<String> messages = new CopyOnWriteArrayList<>();
        final PersistentWorker worker;
        final EcologyController controller;
        final EcologyService service;
        final EcologyPersistence persistence;
        final Plugin plugin;
        final EntityScheduler scheduler;
        volatile Player player;
        volatile boolean allowed = true, online = true, enabled = true, sameServer = true;
        final AtomicLong clock = new AtomicLong();
        final AtomicInteger scheduled = new AtomicInteger();
        volatile boolean failPermission, failSend;
        volatile String mode = "normal";
        volatile Runnable onSend = () -> { }, onPermission = () -> { };

        Fixture(Path root) throws Exception { this(root, Duration.ofSeconds(3)); }
        @SuppressWarnings("unchecked") Fixture(Path root, Duration permissionWait) throws Exception {
            this.root = root;
            var logger = Logger.getAnonymousLogger(); logger.setLevel(Level.OFF);
            worker = PersistentWorker.commands("ecology-test-worker", root, 128);
            persistence = new EcologyPersistence(root); service = new EcologyService(persistence);
            scheduler = proxy(EntityScheduler.class, (method, args) -> {
                assertEquals("run", method); assertNotSame(regionThread.get(), Thread.currentThread());
                scheduled.incrementAndGet();
                if (mode.equals("null")) return null;
                if (mode.equals("throw")) throw new RejectedExecutionException("private scheduler");
                if (mode.equals("linkage")) throw new NoClassDefFoundError("private scheduler");
                var callback = new Callback((Consumer<ScheduledTask>) args[1], (Runnable) args[2]);
                if (mode.equals("retired")) callback.retire.run();
                else if (mode.equals("wrong-thread")) callback.run();
                else if (mode.equals("grant-retired")) { fire(callback); callback.retire.run(); }
                else pending.add(callback);
                return callback.task;
            });
            player = player();
            Server server = proxy(Server.class, (method, args) -> switch (method) {
                case "isOwnedByCurrentRegion" -> Thread.currentThread() == regionThread.get();
                case "getPlayer" -> { assertSame(regionThread.get(), Thread.currentThread()); assertEquals(OWNER, args[0]); yield player; }
                case "getOnlinePlayers" -> List.of(player);
                default -> throw new AssertionError(method);
            });
            plugin = proxy(Plugin.class, (method, args) -> switch (method) {
                case "getServer" -> sameServer ? server : null;
                case "isEnabled" -> enabled;
                case "getLogger" -> logger;
                default -> throw new AssertionError(method);
            });
            controller = run(() -> new EcologyController(plugin, worker, service, permissionWait, Duration.ofSeconds(30), clock::get));
        }

        Player player() {
            return proxy(Player.class, (method, args) -> {
                // getScheduler is safe to acquire off-thread; all mutable player state must stay on its region.
                if (method.equals("getScheduler")) return scheduler;
                assertSame(regionThread.get(), Thread.currentThread(), "Player state accessed outside its region");
                return switch (method) {
                    case "getUniqueId" -> OWNER;
                    case "isOnline" -> online;
                    case "hasPermission" -> {
                        assertEquals("stargenesis.ecology", args[0]);
                        if (failPermission) throw new IllegalStateException("private permission failure");
                        boolean granted = allowed; onPermission.run(); yield granted;
                    }
                    case "sendMessage" -> {
                        if (failSend) throw new IllegalStateException("private send failure");
                        messages.add((String) args[0]); onSend.run(); yield null;
                    }
                    default -> throw new AssertionError(method);
                };
            });
        }

        Path file() { return root.resolve(OWNER + ".ecology.json"); }
        byte[] seed() throws Exception {
            var result = new CompletableFuture<Void>();
            worker.execute(() -> { try { workerThread.set(Thread.currentThread()); service.execute(OWNER, new String[]{"start", "42"}); result.complete(null); }
                catch (Throwable error) { result.completeExceptionally(error); } });
            result.get(3, TimeUnit.SECONDS); return Files.readAllBytes(file());
        }
        Gate block() throws Exception { var gate = new Gate(); worker.execute(gate::waitForRelease); assertTrue(gate.entered.await(3, TimeUnit.SECONDS)); return gate; }
        void command(String... args) { onRegion(() -> assertTrue(controller.handle(player, args))); }
        void fire(Callback callback) { onRegion(callback::run); }
        void reconnect() {
            onRegion(() -> {
                controller.onQuit(new PlayerQuitEvent(player, Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED));
                controller.onJoin(new PlayerJoinEvent(player, Component.empty()));
            });
        }
        Callback next() throws Exception { var callback = pending.poll(3, TimeUnit.SECONDS); assertNotNull(callback); return callback; }
        CompletableFuture<Void> barrier() throws Exception {
            var idle = new CompletableFuture<Void>();
            long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            while (true) {
                try { worker.execute(() -> idle.complete(null)); return idle; }
                catch (RejectedExecutionException full) { if (System.nanoTime() >= deadline) throw full; Thread.sleep(1); }
            }
        }
        void idle() throws Exception { barrier().get(4, TimeUnit.SECONDS); }
        void awaitStorageLock() throws Exception {
            long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            while (true) {
                var info = ManagementFactory.getThreadMXBean().getThreadInfo(workerThread.get().threadId());
                if (info != null && info.getThreadState() == Thread.State.BLOCKED && info.getLockInfo() != null
                        && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(persistence)
                        && info.getLockOwnerId() == Thread.currentThread().threadId()) return;
                assertTrue(System.nanoTime() < deadline, "Worker did not enter storage after authorization"); Thread.sleep(1);
            }
        }
        void finish() throws Exception {
            var idle = barrier();
            long deadline = System.nanoTime() + Duration.ofSeconds(4).toNanos();
            while (!idle.isDone()) {
                var callback = pending.poll(10, TimeUnit.MILLISECONDS);
                if (callback != null) fire(callback);
                assertTrue(System.nanoTime() < deadline, "Worker did not finish");
            }
            idle.get();
            Callback callback; while ((callback = pending.poll()) != null) fire(callback);
        }
        void onRegion(Runnable action) { run(() -> { action.run(); return null; }); }
        <T> T run(Supplier<T> action) {
            try { return region.submit(action::get).get(3, TimeUnit.SECONDS); }
            catch (ExecutionException error) {
                if (error.getCause() instanceof Error fatal) throw fatal;
                if (error.getCause() instanceof RuntimeException failure) throw failure;
                throw new AssertionError(error.getCause());
            } catch (Exception error) { throw new AssertionError(error); }
        }
        @Override public void close() throws Exception {
            try { controller.close(); assertTrue(controller.isStopped()); }
            finally { region.shutdownNow(); assertTrue(region.awaitTermination(3, TimeUnit.SECONDS)); }
        }
    }

    private static final class Gate implements AutoCloseable {
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        void waitForRelease() {
            entered.countDown();
            try { assertTrue(release.await(3, TimeUnit.SECONDS)); }
            catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new AssertionError(error); }
        }
        @Override public void close() { release.countDown(); }
    }
    private static final class Callback {
        final Consumer<ScheduledTask> action; final Runnable retire; final ScheduledTask task;
        final AtomicInteger cancels = new AtomicInteger();
        Callback(Consumer<ScheduledTask> action, Runnable retire) {
            this.action = action; this.retire = retire;
            task = proxy(ScheduledTask.class, (method, args) -> {
                assertEquals("cancel", method); cancels.incrementAndGet(); return ScheduledTask.CancelledState.CANCELLED_BY_CALLER;
            });
        }
        void run() { action.accept(task); }
    }
    @FunctionalInterface private interface Call { Object apply(String method, Object[] args); }
    private static <T> T proxy(Class<T> type, Call call) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (self, method, args) -> call.apply(method.getName(), args)));
    }
}
