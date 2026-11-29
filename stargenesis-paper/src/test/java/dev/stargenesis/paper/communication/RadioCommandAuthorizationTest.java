package dev.stargenesis.paper.communication;

import dev.stargenesis.paper.runtime.PlayerCommandQueue.Connection;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

class RadioCommandAuthorizationTest {
    @TempDir Path directory;
    private static final UUID ALICE = new UUID(0, 9001), BOB = new UUID(0, 9002);
    private static final Duration WAIT = Duration.ofSeconds(3);

    @Test void completionProtocolIdsComeFromTheVerifiedCustomProfile() throws Exception {
        var signed = new SignedRadioFixture(directory);
        try (var f = new Fixture(signed.open("completion"))) {
            var ids = f.controller.protocolIds();
            assertEquals(List.of(signed.radio.metadata().id().value(), signed.service.metadata().id().value()), ids);
            assertThrows(UnsupportedOperationException.class, () -> ids.add("genesis:radio"));
            assertFalse(Files.exists(f.stateFile()));
        }
    }

    @Test void completionProtocolIdsStillSupportTheBuiltinProfile() throws Exception {
        try (var f = new Fixture(directory)) {
            assertEquals(List.of("genesis:radio", "genesis:service"), f.controller.protocolIds());
            assertFalse(Files.exists(f.stateFile()));
        }
    }

    @Test void customFieldsCommandRechecksPermissionAndUsesSelectedProtocolOnRetry() throws Exception {
        var signed = new SignedRadioFixture(directory); var profile = signed.open("custom_commands");
        try (var f = new Fixture(profile)) {
            f.joinBoth();
            String[] command = {"send", "fields", "example:telemetry", BOB.toString(), "1", "count=1", "enabled=true", "position=1,2,3", "resource=iron"};
            f.command(command); var check = f.next(); f.onRegion(() -> f.allowed = false); f.fire(check); f.idle(); f.fire(f.next());
            assertEquals(List.of("0"), f.query(s -> List.of(Integer.toString(s.retainedEvidenceCount())))); assertFalse(Files.exists(f.stateFile()));
            f.onRegion(() -> f.allowed = true); f.command(command); f.fire(f.next()); f.idle(); f.fire(f.next());
            assertEquals(signed.radio.metadata().hash(), f.store().load().orElseThrow().radio().evidence().getFirst().protocolHash());
            assertTrue(f.messages.getLast().contains("已排入"));
        }
    }

    @Test void actualAckCommandResolvesCustomPinAndRejectsBuiltinIdWithoutStorageChanges() throws Exception {
        var signed = new SignedRadioFixture(directory); var profile = signed.open("custom_ack");
        try (var f = new Fixture(profile)) {
            f.joinBoth(); f.query(s -> { s.send(BOB, signed.radio, ALICE, 4, SignedRadioFixture.payload()); s.advance(); return List.of(); });
            byte[] before = Files.readAllBytes(f.stateFile());
            f.command("ack", BOB.toString(), "0", "4", "genesis:radio"); assertTrue(f.pending.isEmpty());
            assertArrayEquals(before, Files.readAllBytes(f.stateFile()));
            f.command("ack", BOB.toString(), "0", "4", "example:telemetry"); f.fire(f.next()); f.idle(); f.fire(f.next());
            assertTrue(f.messages.getLast().contains("消息已确认"));
            assertEquals(1, f.store().load().orElseThrow().radio().acknowledged().size());
        }
    }

    @Test void actualInboxAndStatusUseTheCustomContractAndProfile() throws Exception {
        var signed = new SignedRadioFixture(directory); var profile = signed.open("custom_contract");
        try (var f = new Fixture(profile)) {
            f.joinBoth(); f.query(s -> { s.send(BOB, signed.service, ALICE, 1, SignedRadioFixture.control("custom", "offer", 5)); s.advance(); return List.of(); });
            f.command("inbox"); f.fire(f.next()); f.idle(); f.fire(f.next());
            assertEquals(4, f.store().load().orElseThrow().contracts().states().getFirst().expiresAt());
            f.messages.clear(); f.command("status"); f.fire(f.next()); f.idle(); f.fire(f.next());
            assertEquals(3, f.messages.size()); assertTrue(f.messages.getFirst().contains("profile=custom_contract"));
            assertTrue(f.messages.get(1).contains("example:telemetry")); assertTrue(f.messages.getLast().contains("example:contract#"));
            assertTrue(f.controller.description().stream().anyMatch(line -> line.contains(signed.contract.metadata().hash())));
        }
    }

    @Test void queuedRotationCannotRunAfterManagementPermissionIsWithdrawn() throws Exception {
        try (var f = new Fixture(directory)) {
            f.seedResolvedMessage(); byte[] before = Files.readAllBytes(f.stateFile());
            f.command("rotate"); var check = f.next(); f.onRegion(() -> f.manage = false); f.fire(check); f.idle();
            f.fire(f.next());
            assertEquals(List.of("0"), f.query(s -> List.of(Integer.toString(s.archiveCount()))));
            assertArrayEquals(before, Files.readAllBytes(f.stateFile())); assertTrue(f.messages.isEmpty());
        }
    }

    @Test void queuedSendCannotConsumeMessageIdentityOrBudgetAfterRadioPermissionIsWithdrawn() throws Exception {
        try (var f = new Fixture(directory)) {
            f.joinBoth(); f.command("send", BOB.toString(), "1", "test", "value");
            var check = f.next(); f.onRegion(() -> f.allowed = false); f.fire(check); f.idle(); f.fire(f.next());
            assertEquals(List.of("0"), f.query(s -> List.of(Integer.toString(s.retainedEvidenceCount()))));
            assertFalse(Files.exists(f.stateFile()));
            f.onRegion(() -> f.allowed = true); f.command("send", BOB.toString(), "1", "test", "value");
            f.fire(f.next()); f.idle(); f.fire(f.next());
            assertEquals(List.of("1"), f.query(s -> List.of(Integer.toString(s.retainedEvidenceCount()))));
            assertTrue(f.messages.getLast().contains("已排入"));
        }
    }

    @Test void ordinaryStatusDoesNotRequireManagementPermissionAndRespondsOnRegion() throws Exception {
        try (var f = new Fixture(directory)) {
            f.onRegion(() -> f.manage = false); f.command("status"); f.fire(f.next()); f.idle(); f.fire(f.next());
            assertEquals(3, f.messages.size()); assertTrue(f.messages.getFirst().contains("虚拟无线 tick="));
        }
    }

    @Test void revokedInboxCannotApplyAContractOrAcknowledgeItsMessage() throws Exception {
        try (var f = new Fixture(directory)) {
            f.joinBoth(); f.query(s -> {
                s.send(BOB, ServiceContractDefinition.protocol(), ALICE, 1,
                        Map.of("contract", "offer", "action", "offer", "units", "3"));
                s.advance(); return List.of();
            });
            byte[] before = Files.readAllBytes(f.stateFile());
            f.command("inbox"); var check = f.next(); f.onRegion(() -> f.allowed = false); f.fire(check); f.idle(); f.fire(f.next());
            assertEquals(List.of("1", "0"), f.query(s -> List.of(Integer.toString(s.pendingCount(ALICE)), Integer.toString(s.activeContracts()))));
            assertArrayEquals(before, Files.readAllBytes(f.stateFile()));
            f.onRegion(() -> f.allowed = true); f.command("inbox"); f.fire(f.next()); f.idle(); f.fire(f.next());
            assertEquals(List.of("0", "1"), f.query(s -> List.of(Integer.toString(s.pendingCount(ALICE)), Integer.toString(s.activeContracts()))));
        }
    }

    @Test void revokedAcknowledgementKeepsPreviouslyDeliveredMessageAndDiskBytes() throws Exception {
        try (var f = new Fixture(directory)) {
            f.joinBoth(); var identity = f.query(s -> {
                s.send(BOB, RadioProtocol.protocol(), ALICE, 1, Map.of("sequence", "1", "channel", "test", "value", "value"));
                s.advance(); var message = s.poll(ALICE, 1).getFirst(); return List.of(Long.toString(message.tick()));
            });
            byte[] before = Files.readAllBytes(f.stateFile());
            f.command("ack", BOB.toString(), identity.getFirst(), "1", RadioProtocol.ID.value());
            var check = f.next(); f.onRegion(() -> f.allowed = false); f.fire(check); f.idle(); f.fire(f.next());
            assertEquals(List.of("1"), f.query(s -> List.of(Integer.toString(s.pendingCount(ALICE)))));
            assertArrayEquals(before, Files.readAllBytes(f.stateFile()));
        }
    }

    @Test void permissionDeniedAtAdmissionNeverSchedulesOrTouchesStorage() throws Exception {
        try (var f = new Fixture(directory)) {
            f.onRegion(() -> f.manage = false); f.command("rotate");
            assertTrue(f.messages.getLast().contains("stargenesis.radio.manage"));
            f.onRegion(() -> f.allowed = false); f.command("status");
            assertTrue(f.messages.getLast().contains("stargenesis.radio"));
            f.idle(); assertTrue(f.pending.isEmpty()); assertFalse(Files.exists(f.stateFile()));
        }
    }

    @Test void replacementPlayerCannotReceiveOrExecuteTheOriginalQueuedCommand() throws Exception {
        try (var f = new Fixture(directory)) {
            f.seedResolvedMessage(); byte[] before = Files.readAllBytes(f.stateFile());
            f.command("rotate"); var check = f.next(); f.onRegion(() -> f.player = f.player());
            f.fire(check); f.idle(); f.fire(f.next());
            assertArrayEquals(before, Files.readAllBytes(f.stateFile())); assertTrue(f.messages.isEmpty());
        }
    }

    @Test void disconnectionWhileWaitingInvalidatesWorkEvenAfterTheCallbackArrives() throws Exception {
        try (var f = new Fixture(directory)) {
            var runs = new AtomicInteger(); f.submit(f.access(WAIT, new AtomicLong()), runs); var check = f.next();
            f.runtime.disconnected(ALICE); f.connection = f.runtime.connected(ALICE);
            f.fire(check); f.idle(); assertEquals(0, runs.get()); assertTrue(f.pending.isEmpty());
        }
    }

    @Test void offlineDisabledAndReplacedServerContextsDenyWork() throws Exception {
        for (String mode : List.of("offline", "disabled", "server")) {
            try (var f = new Fixture(directory.resolve(mode))) {
                var runs = new AtomicInteger(); f.submit(f.access(WAIT, new AtomicLong()), runs); var check = f.next();
                f.onRegion(() -> { if (mode.equals("offline")) f.online = false; else if (mode.equals("disabled")) f.enabled = false; else f.sameServer = false; });
                f.fire(check); f.idle(); assertEquals(0, runs.get());
            }
        }
    }

    @Test void regionOwnershipIsRequiredAtAdmissionAndPermissionCallback() throws Exception {
        try (var f = new Fixture(directory)) {
            assertNull(RadioPlayerAccess.capture(f.plugin, f.player, f.connection, f.runtime::isCurrent, false));
            f.controller.handle(f.player, new String[]{"status"}); assertTrue(f.pending.isEmpty());
            f.mode = "wrong-thread"; var runs = new AtomicInteger(); f.submit(f.access(WAIT, new AtomicLong()), runs); f.idle();
            assertEquals(0, runs.get()); assertTrue(f.messages.isEmpty());
        }
    }

    @Test void nullThrowingLinkageRetiredAndRetiredAfterGrantSchedulersFailClosed() throws Exception {
        for (String mode : List.of("null", "throw", "linkage", "retired", "grant-retired")) {
            try (var f = new Fixture(directory.resolve(mode))) {
                f.mode = mode; var runs = new AtomicInteger(); f.submit(f.access(WAIT, new AtomicLong()), runs); f.idle();
                assertEquals(0, runs.get()); assertFalse(Files.exists(f.stateFile()));
            }
        }
    }

    @Test void permissionServiceFailureDeniesWorkWithoutExposingExceptionDetails() throws Exception {
        try (var f = new Fixture(directory)) {
            var runs = new AtomicInteger(); f.submit(f.access(WAIT, new AtomicLong()), runs); var check = f.next();
            f.onRegion(() -> f.failPermission = true); f.fire(check); f.idle(); f.fire(f.next());
            assertEquals(0, runs.get()); assertTrue(f.messages.isEmpty());
        }
    }

    @Test void permissionTimeoutCancelsAndIgnoresEveryLateOrRepeatedCallback() throws Exception {
        try (var f = new Fixture(directory)) {
            var runs = new AtomicInteger(); f.submit(f.access(Duration.ofMillis(20), new AtomicLong()), runs);
            var check = f.next(); f.idle(); assertTrue(check.cancels.get() > 0);
            f.fire(check); f.fire(check); f.fire(f.next());
            assertEquals(0, runs.get()); assertTrue(f.messages.getFirst().contains("尚未执行"));
            assertFalse(Files.exists(f.stateFile()));
        }
    }

    @Test void expiredQueueEntryNeverSchedulesAnAuthorizationCallback() throws Exception {
        try (var f = new Fixture(directory)) {
            var clock = new AtomicLong(); var access = f.access(WAIT, clock);
            clock.set(Duration.ofSeconds(30).toNanos()); var runs = new AtomicInteger(); f.submit(access, runs); f.idle();
            assertEquals(1, f.pending.size()); f.fire(f.next());
            assertEquals(0, runs.get()); assertTrue(f.messages.getFirst().contains("尚未执行"));
        }
    }

    @Test void queueDeadlineIsCheckedAgainAfterTheRegionPermissionCallback() throws Exception {
        try (var f = new Fixture(directory)) {
            var clock = new AtomicLong(); var runs = new AtomicInteger(); f.submit(f.access(WAIT, clock), runs); var check = f.next();
            f.onPermission = () -> clock.set(Duration.ofSeconds(30).toNanos()); f.fire(check); f.idle();
            assertEquals(0, runs.get());
        }
    }

    @Test void cancellationBeforeScheduleAndCancellationFailureCannotReviveWork() throws Exception {
        try (var f = new Fixture(directory)) {
            var access = f.access(WAIT, new AtomicLong()); access.cancel(); var runs = new AtomicInteger(); f.submit(access, runs); f.idle();
            f.fire(f.next()); assertEquals(0, runs.get());
            f.cancelFailure = true; var another = f.access(Duration.ofMillis(20), new AtomicLong()); f.submit(another, runs);
            var check = f.next(); f.idle(); f.fire(check); assertEquals(0, runs.get());
        }
    }

    @Test void closeCancelsPendingAuthorizationAndStillSavesTheFinalCheckpoint() throws Exception {
        try (var f = new Fixture(directory)) {
            f.query(s -> { s.advance(); return List.of(); });
            var runs = new AtomicInteger(); f.submit(f.access(WAIT, new AtomicLong()), runs); var check = f.next();
            assertTrue(f.runtime.close(Duration.ofSeconds(1), Duration.ofSeconds(1)).complete());
            assertTrue(f.runtime.isStopped()); f.fire(check); assertEquals(0, runs.get());
            assertEquals(1, f.store().load().orElseThrow().radio().tick());
        }
    }

    @Test void fullQueueRefusesAnotherRequestWithoutSchedulingItsPermissionCheck() throws Exception {
        try (var f = new Fixture(directory)) {
            var gate = f.access(WAIT, new AtomicLong()); var runs = new AtomicInteger(); f.submit(gate, runs); var check = f.next();
            for (int i = 0; i < 128; i++) f.runtime.execute(f.connection, s -> List.of(), ignored -> { });
            var denied = f.access(WAIT, new AtomicLong()); assertThrows(RejectedExecutionException.class, () -> f.submit(denied, runs));
            assertTrue(f.pending.isEmpty()); gate.cancel(); f.fire(check); f.idle(); assertEquals(0, runs.get());
        }
    }

    @Test void revocationBeforeResponseSuppressesAlreadyCommittedResultWithoutReplayingWork() throws Exception {
        try (var f = new Fixture(directory)) {
            f.seedResolvedMessage(); f.command("rotate"); var check = f.next(); f.fire(check); f.idle(); var response = f.next();
            assertEquals(List.of("1"), f.query(s -> List.of(Integer.toString(s.archiveCount()))));
            byte[] saved = Files.readAllBytes(f.stateFile());
            f.onRegion(() -> f.manage = false); f.fire(response); f.fire(response); f.fire(check); f.idle();
            assertTrue(f.messages.isEmpty()); assertArrayEquals(saved, Files.readAllBytes(f.stateFile()));
        }
    }

    @Test void permissionWithdrawalBetweenResponseLinesStopsRemainingOutput() throws Exception {
        try (var f = new Fixture(directory)) {
            f.command("status"); f.fire(f.next()); f.idle();
            f.onSend = () -> f.allowed = false; f.fire(f.next()); assertEquals(1, f.messages.size());
        }
    }

    @Test void responseFailureOrRetirementDoesNotReplayAnAuthorizedCommit() throws Exception {
        for (boolean retire : List.of(false, true)) {
            try (var f = new Fixture(directory.resolve(Boolean.toString(retire)))) {
                f.seedResolvedMessage(); f.command("rotate"); f.fire(f.next()); f.idle(); var response = f.next();
                if (retire) response.retire.run(); else f.failSend = true;
                f.fire(response); f.fire(response); f.idle(); assertTrue(f.messages.isEmpty());
                assertEquals(List.of("1"), f.query(s -> List.of(Integer.toString(s.archiveCount()))));
            }
        }
    }

    @Test void revocationAfterPermissionSnapshotMayCommitButCannotLeakAReply() throws Exception {
        try (var f = new Fixture(directory)) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var access = f.access(WAIT, new AtomicLong());
            f.runtime.execute(f.connection, access, service -> {
                entered.countDown(); await(release); service.advance(); service.flush(); return List.of("committed");
            }, access::respond);
            try {
                f.fire(f.next()); assertTrue(entered.await(3, TimeUnit.SECONDS)); f.onRegion(() -> f.allowed = false);
            } finally { release.countDown(); }
            f.idle(); f.fire(f.next()); assertTrue(f.messages.isEmpty());
            assertEquals(1, f.store().load().orElseThrow().radio().tick());
        }
    }

    @Test void immediateHelpRechecksPermissionsBetweenLines() throws Exception {
        try (var f = new Fixture(directory)) {
            f.onSend = () -> f.allowed = false; f.command(); assertEquals(1, f.messages.size()); assertTrue(f.pending.isEmpty());
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Path root;
        final AtomicReference<Thread> regionThread = new AtomicReference<>();
        final ExecutorService region = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "radio-test-region"); t.setDaemon(true); regionThread.set(t); return t;
        });
        final BlockingQueue<Callback> pending = new LinkedBlockingQueue<>();
        final List<String> messages = new CopyOnWriteArrayList<>();
        final RadioRuntime runtime; final RadioController controller; final Plugin plugin;
        final EntityScheduler scheduler;
        volatile Connection connection;
        volatile Player player;
        volatile boolean allowed = true, manage = true, online = true, enabled = true, sameServer = true;
        volatile boolean failPermission, failSend, cancelFailure;
        volatile String mode = "normal";
        volatile Runnable onSend = () -> { }, onPermission = () -> { };

        Fixture(Path root) throws Exception { this(RadioProfile.builtin(root)); }
        @SuppressWarnings("unchecked") Fixture(RadioProfile profile) throws Exception {
            this.root = profile.directory(); var logger = Logger.getAnonymousLogger(); logger.setLevel(Level.OFF);
            runtime = new RadioRuntime(profile, 64, logger); connection = runtime.connected(ALICE);
            scheduler = proxy(EntityScheduler.class, (method, args) -> {
                assertEquals("run", method); assertNotSame(regionThread.get(), Thread.currentThread());
                if (mode.equals("null")) return null;
                if (mode.equals("throw")) throw new RejectedExecutionException("private scheduler");
                if (mode.equals("linkage")) throw new NoClassDefFoundError("private scheduler");
                var callback = new Callback((Consumer<ScheduledTask>) args[1], (Runnable) args[2], this);
                if (mode.equals("retired")) callback.retire.run();
                else if (mode.equals("wrong-thread")) callback.run();
                else if (mode.equals("grant-retired")) { fire(callback); callback.retire.run(); }
                else pending.add(callback);
                return callback.task;
            });
            player = player();
            Server server = proxy(Server.class, (method, args) -> switch (method) {
                case "isOwnedByCurrentRegion" -> Thread.currentThread() == regionThread.get();
                case "getPlayer" -> { assertSame(regionThread.get(), Thread.currentThread()); assertEquals(ALICE, args[0]); yield player; }
                default -> throw new AssertionError(method);
            });
            plugin = proxy(Plugin.class, (method, args) -> switch (method) {
                case "getServer" -> sameServer ? server : null;
                case "isEnabled" -> enabled;
                case "getName" -> "StarGenesis";
                case "namespace" -> "stargenesis";
                default -> throw new AssertionError(method);
            });
            controller = new RadioController(plugin, runtime, 64);
        }

        Player player() {
            return proxy(Player.class, (method, args) -> {
                assertSame(regionThread.get(), Thread.currentThread(), "Player read outside owned region");
                return switch (method) {
                    case "getUniqueId" -> ALICE;
                    case "getScheduler" -> scheduler;
                    case "isOnline" -> online;
                    case "hasPermission" -> {
                        if (failPermission) throw new IllegalStateException("private permission failure");
                        String permission = (String) args[0]; assertTrue(Set.of(RadioPlayerAccess.PERMISSION, RadioPlayerAccess.MANAGE).contains(permission));
                        boolean value = permission.equals(RadioPlayerAccess.MANAGE) ? manage : allowed; onPermission.run(); yield value;
                    }
                    case "sendMessage" -> {
                        if (failSend) throw new IllegalStateException("private send failure"); messages.add((String) args[0]); onSend.run(); yield null;
                    }
                    default -> throw new AssertionError(method);
                };
            });
        }
        void command(String... args) { onRegion(() -> controller.handle(player, args)); }
        RadioPlayerAccess access(Duration permissionWait, AtomicLong clock) {
            return run(() -> {
                var access = RadioPlayerAccess.capture(plugin, player, connection, runtime::isCurrent, false,
                        permissionWait, Duration.ofSeconds(30), clock::get);
                assertNotNull(access); assertTrue(access.authorized()); return access;
            });
        }
        void submit(RadioPlayerAccess access, AtomicInteger runs) {
            runtime.execute(connection, access, s -> { runs.incrementAndGet(); return List.of("done"); }, access::respond);
        }
        List<String> query(RadioRuntime.Operation operation) throws Exception {
            var result = new CompletableFuture<List<String>>(); runtime.execute(connection, operation, result::complete);
            return result.get(3, TimeUnit.SECONDS);
        }
        void idle() throws Exception {
            long deadline = System.nanoTime() + WAIT.toNanos();
            while (true) {
                try { query(s -> List.of()); return; }
                catch (RejectedExecutionException full) { if (System.nanoTime() >= deadline) throw full; Thread.sleep(1); }
            }
        }
        Callback next() throws Exception { var value = pending.poll(3, TimeUnit.SECONDS); assertNotNull(value); return value; }
        void fire(Callback callback) { onRegion(callback::run); }
        void onRegion(Runnable action) { run(() -> { action.run(); return null; }); }
        <T> T run(Supplier<T> action) {
            try { return region.submit(action::get).get(3, TimeUnit.SECONDS); }
            catch (ExecutionException error) {
                if (error.getCause() instanceof Error fatal) throw fatal;
                if (error.getCause() instanceof RuntimeException failure) throw failure;
                throw new AssertionError(error.getCause());
            } catch (Exception error) { throw new AssertionError(error); }
        }
        void joinBoth() throws Exception {
            runtime.connected(BOB);
            query(s -> {
                var endpoint = new VirtualMessageBus.Endpoint("authorization", 0, 0, 0, 16);
                s.join(ALICE, endpoint, runtime.profile().definitions().protocols().keySet());
                s.join(BOB, endpoint, runtime.profile().definitions().protocols().keySet()); return List.of();
            });
        }
        void seedResolvedMessage() throws Exception {
            joinBoth(); query(s -> {
                s.send(ALICE, RadioProtocol.protocol(), BOB, 1, Map.of("sequence", "1", "channel", "seed", "value", "value"));
                s.advance(); s.acknowledge(BOB, s.poll(BOB, 1).getFirst()); return List.of();
            });
        }
        Path stateFile() { return root.resolve("radio-state.json"); }
        RadioPersistence store() throws Exception { return SignedRadioFixture.persistence(runtime.profile()); }
        @Override public void close() {
            try { assertTrue(runtime.close(WAIT, WAIT).complete()); }
            finally { region.shutdownNow(); try { assertTrue(region.awaitTermination(3, TimeUnit.SECONDS)); } catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); } }
        }
    }

    private static final class Callback {
        final Consumer<ScheduledTask> action; final Runnable retire; final ScheduledTask task;
        final AtomicInteger cancels = new AtomicInteger();
        Callback(Consumer<ScheduledTask> action, Runnable retire, Fixture fixture) {
            this.action = action; this.retire = retire;
            task = proxy(ScheduledTask.class, (method, args) -> {
                assertEquals("cancel", method); cancels.incrementAndGet();
                if (fixture.cancelFailure) throw new IllegalStateException("private cancel failure");
                return ScheduledTask.CancelledState.CANCELLED_BY_CALLER;
            });
        }
        void run() { action.accept(task); }
    }
    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(3, TimeUnit.SECONDS)); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
    }
    @FunctionalInterface private interface Call { Object apply(String method, Object[] args); }
    private static <T> T proxy(Class<T> type, Call call) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (self, method, args) -> call.apply(method.getName(), args)));
    }
}
