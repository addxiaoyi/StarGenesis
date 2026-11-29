package dev.stargenesis.paper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class ArenaRelayOutboxWorkerTest {
    private static final UUID ACTOR = new UUID(0, 901);
    private static final byte[] SECRET = new byte[32], OTHER_SECRET = new byte[32];
    static { OTHER_SECRET[0] = 1; }
    private static final long NOW = 100_000;
    private static final ProtocolRelaySettings SETTINGS = new ProtocolRelaySettings(true, "hub_a", Map.of("hub_b", SECRET, "hub_c", OTHER_SECRET));
    @TempDir Path directory;

    @Test
    void wallClockJumpsCannotResetTheDispatchWindowAndNanoTimeWrapKeepsFairness() throws Exception {
        for (long jump : new long[] {-100, 10_000}) {
            try (Fixture f = new Fixture(false)) {
                f.clock.set(Long.MAX_VALUE - 500_000_000L);
                for (int i = 1; i <= 40; i++) f.seed(i);
                f.holdCallbacks.set(true); f.dispatch(); f.run(f.held());
                assertEquals(32, f.forwarded.size()); f.forwarded.clear();
                f.millis.set(NOW + jump); f.dispatch(); f.run(f.held());
                assertTrue(f.forwarded.isEmpty(), "Wall-clock adjustment cannot reset the 32-per-second budget");
                f.clock.addAndGet(999_999_999L); f.dispatch(); f.run(f.held());
                assertTrue(f.forwarded.isEmpty());
                f.clock.incrementAndGet(); f.dispatch(); f.run(f.held());
                assertEquals(32, f.forwarded.size());
                for (int i = 33; i <= 40; i++) assertEquals(id(i), f.forwarded.remove().requestId());
                assertEquals(id(1), f.forwarded.remove().requestId());
                f.forwarded.clear(); f.clock.addAndGet(1_000_000_000L);
                f.dispatch(); f.run(f.held());
                assertEquals(32, f.forwarded.size());
                for (int i = 25; i <= 32; i++) assertEquals(id(i), f.forwarded.remove().requestId());
                assertEquals(id(1), f.forwarded.remove().requestId());
                assertArrayEquals(encode(f.packet(1)), Files.readAllBytes(path(id(1))));
            }
        }
    }

    @Test
    void actorThrottleUsesElapsedTimeAndKeepsNewPacketWallClockTimestamps() throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.clock.set(Long.MAX_VALUE - 500_000_000L);
            f.rejectCallbacks.set(true); f.execute(); f.rejectedCallback();
            f.rejectCallbacks.set(false); f.millis.set(NOW + 10_000);
            f.execute(); assertTrue(f.message().contains("间隔一秒"));
            assertEquals(1, f.store.loadAll().size());
            f.millis.set(NOW - 10_000); f.clock.addAndGet(999_999_999L);
            f.execute(); assertTrue(f.message().contains("间隔一秒"));
            assertEquals(1, f.store.loadAll().size());
            f.clock.incrementAndGet();
            f.execute(); assertTrue(f.message().contains("已持久排队"));
            assertEquals(2, f.store.loadAll().size());
            var packets = f.store.loadAll().stream().map(record -> ArenaRelayPacketCodec.decode(record.packet(), SECRET, "hub_b", Set.of("hub_a"))).toList();
            assertTrue(packets.stream().anyMatch(packet -> packet.createdAtMillis() == NOW - 10_000
                    && packet.expiresAtMillis() == NOW + 20_000));
        }
    }

    @Test
    void slowSaveLeavesGlobalFreeAndOnlyPublishesCommittedPacket() throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.operations.stage.set("move"); f.execute(); f.entered();
            assertFalse(f.global.submit(f.store::isPaused).get(500, TimeUnit.MILLISECONDS));
            assertNotSame(f.globalThread.get(), f.operations.thread.get());
            assertTrue(f.feedback.isEmpty()); assertTrue(f.forwarded.isEmpty());
            f.operations.release.countDown(); assertTrue(f.message().contains("已持久排队"));
            ArenaRelayPacket packet = f.forward();
            assertEquals(NOW, packet.createdAtMillis()); assertEquals(NOW + 30_000, packet.expiresAtMillis());
            assertArrayEquals(encode(packet), Files.readAllBytes(path(packet.requestId())));
        }
    }

    @Test
    void sharedPermitsRemainHeldThroughCallbacksAndQueuedSaveExpiresWithoutFile() throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.holdCallbacks.set(true); f.operations.stage.set("move"); f.execute(); f.entered();
            for (int i = 0; i < 3; i++) f.execute();
            assertNull(f.admission.tryAcquire(ACTOR));
            f.clock.set(PlayerRequestGate.MAX_QUEUE_NANOS); f.operations.release.countDown();
            for (int i = 0; i < 4; i++) f.run(f.held());
            assertTrue(f.message().contains("已持久排队"));
            for (int i = 0; i < 3; i++) assertTrue(f.message().contains("超过 30 秒"));
            assertEquals(1, f.store.loadAll().size());
            try (var permit = f.admission.tryAcquire(ACTOR)) { assertNotNull(permit); }
        }
    }

    @Test
    void sameActorRateLimitAndCallbackRejectionDoNotLeakAdmission() throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.rejectCallbacks.set(true); f.execute(); f.rejectedCallback();
            f.rejectCallbacks.set(false); f.execute(); assertTrue(f.message().contains("间隔一秒"));
            assertEquals(1, f.store.loadAll().size());
            f.millis.addAndGet(1_000); f.clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(1_000)); f.execute(); assertTrue(f.message().contains("已持久排队"));
            assertEquals(2, f.store.loadAll().size());
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {-10_000_000_000L, 0, Long.MAX_VALUE - 500_000_000L})
    void scansCoalesceAndGiveNewPacketsPriorityUnderCarrierPressure(long initialNanos) throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.clock.set(initialNanos);
            for (int i = 1; i <= 3; i++) f.seed(i);
            f.holdCallbacks.set(true); f.operations.stage.set("directory"); f.dispatch(); f.entered();
            assertFalse(f.global.submit(f.store::isPaused).get(500, TimeUnit.MILLISECONDS));
            f.run(() -> { for (int i = 0; i < 2000; i++) f.service.dispatch(f.transport); });
            f.operations.release.countDown(); Runnable first = f.held();
            assertTrue(f.callbacks.isEmpty());
            f.capacity.set(1); f.run(first); assertEquals(id(1), f.forward().requestId());
            for (int i = 2; i <= 9; i++) {
                f.millis.addAndGet(1100); f.clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(1100)); f.capacity.set(1); f.dispatch(); f.run(f.held());
                assertEquals(id((i - 1) % 3 + 1), f.forward().requestId());
            }
        }
    }

    @Test
    void dispatchWindowLimitsAndDelayedCallbacksPreserveOriginalExpiry() throws Exception {
        try (Fixture f = new Fixture(false)) {
            for (int i = 1; i <= 40; i++) f.seed(i);
            f.holdCallbacks.set(true); f.dispatch(); f.run(f.held());
            assertEquals(32, f.forwarded.size()); f.forwarded.clear();
            f.dispatch(); f.run(f.held()); assertTrue(f.forwarded.isEmpty());
            f.millis.addAndGet(1000); f.clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(1000)); f.dispatch(); Runnable callback = f.held();
            f.millis.set(NOW + 30_000); f.run(callback); assertTrue(f.forwarded.isEmpty());
            f.dispatch(); f.run(f.held()); assertTrue(f.store.loadAll().isEmpty());
            assertEquals(40, f.feedback.size()); assertTrue(f.message().contains("结果未知"));
        }
    }

    @Test
    void expiryDeletionUsesWorkerAndInvalidRecordsAreRetained() throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.seed(1); f.store.save(id(2), new byte[] {1, 2, 3});
            f.millis.set(NOW + 30_000); f.operations.stage.set("remove"); f.dispatch(); f.entered();
            assertNotSame(f.globalThread.get(), f.operations.thread.get()); assertTrue(f.feedback.isEmpty());
            f.operations.release.countDown(); assertTrue(f.message().contains("结果未知"));
            assertFalse(Files.exists(path(id(1)))); assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(path(id(2))));
        }
    }

    @Test
    void responseRequiresOriginalPeerActorAuthorityAndLifetime() throws Exception {
        try (Fixture f = new Fixture(false)) {
            ArenaRelayPacket request = f.seed(1); f.holdCallbacks.set(true);
            var original = response(request, "hub_b");
            for (ArenaRelayPacket bad : List.of(response(request, "hub_c"),
                    ArenaRelayPacket.response(ArenaRelayPacket.request("hub_a", "hub_b", id(1), id(99), request.arguments(), NOW, NOW + 30_000), "ok"),
                    ArenaRelayPacket.response(ArenaRelayPacket.request("hub_a", "hub_b", id(1), ACTOR, request.arguments(), NOW + 1, NOW + 30_000), "ok"),
                    ArenaRelayPacket.response(ArenaRelayPacket.request("hub_a", "hub_b", id(1), ACTOR, request.arguments(), NOW, NOW + 29_999), "ok"),
                    original.inCluster("wrong_network"))) {
                f.receive(bad); f.run(f.held()); assertTrue(Files.exists(path(id(1)))); assertTrue(f.feedback.isEmpty());
            }
            f.receive(original); f.run(f.held()); f.run(f.held());
            assertFalse(Files.exists(path(id(1)))); assertEquals("远程竞技结果 | ok", f.message());
        }
    }

    @Test
    void legacyResponsesCannotAcknowledgeIndependentOrClusterRequests() throws Exception {
        for (boolean clustered : List.of(false, true)) {
            try (Fixture f = new Fixture(clustered)) {
                var request = f.seed(clustered ? 2 : 1); f.holdCallbacks.set(true);
                var legacy = ArenaRelayPacket.response("hub_b", "hub_a", request.requestId(), ACTOR, "legacy", NOW, NOW + 30_000);
                if (clustered) legacy = legacy.inCluster(request.authorityServer());
                var decoded = ArenaRelayPacketCodec.decode(ArenaRelayPacketCodec.encode(legacy, SECRET), SECRET, "hub_a", Set.of("hub_b"));
                f.receive(decoded); f.run(f.held());
                assertArrayEquals(encode(request), Files.readAllBytes(path(request.requestId()))); assertTrue(f.feedback.isEmpty());
                f.receive(response(request, "hub_b")); f.run(f.held()); f.run(f.held());
                assertFalse(Files.exists(path(request.requestId()))); assertEquals("远程竞技结果 | ok", f.message());
            }
        }
    }

    @Test
    void responseForAnotherCommandCannotRemovePendingRequestWithSameIdentity() throws Exception {
        try (Fixture f = new Fixture(false)) {
            ArenaRelayPacket pending = f.seed(1);
            ArenaRelayPacket different = ArenaRelayPacket.request(pending.sourceServer(), pending.targetServer(),
                    pending.requestId(), pending.actorId(), List.of("rooms", "2"),
                    pending.createdAtMillis(), pending.expiresAtMillis());
            f.holdCallbacks.set(true);
            f.receive(response(different, "hub_b")); f.run(f.held());
            f.dispatch(); // Queued after any deletion; an old response must not consume this request.
            f.run(f.held());
            assertArrayEquals(encode(pending), Files.readAllBytes(path(pending.requestId())));
            assertTrue(f.feedback.isEmpty());
            f.receive(response(pending, "hub_b")); f.run(f.held()); f.run(f.held());
            assertFalse(Files.exists(path(pending.requestId())));
            assertEquals("远程竞技结果 | ok", f.message());
        }
    }

    @Test
    void duplicateResponsesWaitForOneDurableDeleteAndOneReply() throws Exception {
        try (Fixture f = new Fixture(false)) {
            var request = f.seed(1); f.operations.stage.set("remove"); f.receive(response(request, "hub_b")); f.entered();
            f.receive(response(request, "hub_b")); f.receive(response(request, "hub_b"));
            assertTrue(Files.exists(path(id(1)))); assertTrue(f.feedback.isEmpty());
            assertFalse(f.global.submit(f.store::isPaused).get(500, TimeUnit.MILLISECONDS));
            f.operations.release.countDown(); assertEquals("远程竞技结果 | ok", f.message());
            f.run(() -> { }); assertFalse(Files.exists(path(id(1)))); assertTrue(f.feedback.isEmpty());
        }
    }

    @Test
    void disconnectBetweenResponseReadAndRemovalRetainsOriginalForRetry() throws Exception {
        try (Fixture f = new Fixture(false)) {
            var request = f.seed(1); f.holdCallbacks.set(true); f.receive(response(request, "hub_b"));
            Runnable validated = f.held(); f.connected.set(false); f.run(validated); f.run(f.held());
            assertArrayEquals(encode(request), Files.readAllBytes(path(id(1)))); assertTrue(f.feedback.isEmpty());
            f.connected.set(true); f.receive(response(request, "hub_b")); f.run(f.held()); f.run(f.held());
            assertEquals("远程竞技结果 | ok", f.message()); assertFalse(Files.exists(path(id(1))));
        }
    }

    @Test
    void originalFileReplacementBeforeDeletionCannotAcknowledgeDifferentRequest() throws Exception {
        try (Fixture f = new Fixture(false)) {
            var request = f.seed(1); f.holdCallbacks.set(true); f.receive(response(request, "hub_b"));
            Runnable validated = f.held();
            var replacement = ArenaRelayPacket.request("hub_a", "hub_b", id(1), id(88), List.of("rooms"), NOW, NOW + 30_000);
            f.store.remove(id(1)); f.store.save(id(1), encode(replacement)); f.run(validated); f.run(f.held());
            assertArrayEquals(encode(replacement), Files.readAllBytes(path(id(1)))); assertTrue(f.feedback.isEmpty());
        }
    }

    @Test
    void responseFloodIsBoundedAndExpiredResponseWorkDoesNotDelete() throws Exception {
        try (Fixture f = new Fixture(false)) {
            var request = f.seed(1); f.holdCallbacks.set(true);
            f.operations.stage.set("move"); f.execute(); f.entered();
            f.receive(response(request, "hub_b")); f.clock.set(PlayerRequestGate.MAX_QUEUE_NANOS);
            f.operations.release.countDown(); f.run(f.held()); f.run(f.held()); f.run(f.held());
            assertTrue(Files.exists(path(id(1)))); f.message(); assertTrue(f.feedback.isEmpty());
            f.run(() -> { for (int i = 1; i <= 1000; i++) f.service.receiveResponse(response(f.packet(i), "hub_b"), f.transport); });
            for (int i = 0; i < PlayerRequestGate.MAX_PENDING; i++) f.held();
            assertTrue(f.callbacks.isEmpty()); f.execute(); assertTrue(f.message().contains("队列繁忙"));
        }
    }

    @Test
    void uncertainDeletionPausesDispatchAndDoesNotReportSuccess() throws Exception {
        try (Fixture f = new Fixture(false)) {
            var request = f.seed(1); f.operations.failAfterDelete.set(true); f.receive(response(request, "hub_b"));
            assertTrue(f.message().contains("存储结果待确认")); assertTrue(f.store.isPaused());
            f.dispatch(); f.execute(); assertTrue(f.message().contains("存储结果待确认")); assertTrue(f.forwarded.isEmpty());
        }
    }

    @Test
    void clusterRetargetUsesLatestOwnerAndPeerKeyWithoutChangingDurableIdentityOrDeadline() throws Exception {
        try (Fixture f = new Fixture(true)) {
            var original = f.seed(1); f.holdCallbacks.set(true); f.dispatch(); Runnable callback = f.held();
            f.policy.updateCluster("hub_c", false); f.run(callback);
            ArenaRelayPacket routed = f.forward(); assertEquals(original.retarget("hub_c"), routed);
            assertArrayEquals(encode(original), Files.readAllBytes(path(id(1))));
            var wrongCommand = ArenaRelayPacket.request("hub_a", "hub_c", original.requestId(), ACTOR,
                    List.of("rooms", "2"), NOW, NOW + 30_000).inCluster(original.authorityServer());
            f.receive(ArenaRelayPacket.response(wrongCommand, "wrong command")); f.run(f.held());
            // A responder cannot attach the digest of the old destination to its new identity.
            var oldDestination = ArenaRelayPacket.response(original, "wrong route");
            f.receive(new ArenaRelayPacket(oldDestination.kind(), "hub_c", "hub_a", original.requestId(), ACTOR,
                    List.of(), "wrong route", NOW, NOW + 30_000, original.authorityServer(), true, oldDestination.requestDigest()));
            f.run(f.held());
            assertArrayEquals(encode(original), Files.readAllBytes(path(id(1)))); assertTrue(f.feedback.isEmpty());
            f.receive(response(original, "hub_c")); f.run(f.held()); f.run(f.held());
            assertEquals("远程竞技结果 | ok", f.message()); assertFalse(Files.exists(path(id(1))));
        }
    }

    @Test
    void clusterLocalTakeoverCoalescesExecutionAndDeletesOnlyAfterConfirmedResult() throws Exception {
        try (Fixture f = new Fixture(true)) {
            var request = f.seed(1); f.policy.updateCluster("hub_a", true); f.dispatch();
            Local local = f.local(); assertEquals(request.expiresAtMillis(), local.deadline());
            f.millis.addAndGet(1100); f.clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(1100)); f.holdCallbacks.set(true); f.dispatch(); f.run(f.held());
            assertTrue(f.locals.isEmpty()); f.holdCallbacks.set(false);
            f.run(() -> local.reply().accept(null)); assertTrue(Files.exists(path(id(1))));
            f.millis.addAndGet(1100); f.clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(1100)); f.dispatch(); Local retry = f.local();
            f.run(() -> retry.reply().accept("taken over")); assertEquals("远程竞技结果 | taken over", f.message());
            assertFalse(Files.exists(path(id(1)))); assertTrue(f.forwarded.isEmpty());
        }
    }

    @Test
    void localInitialCommandHoldsSharedAdmissionThroughResultAndCloseSuppressesLateReply() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.policy.updateCluster("hub_a", true); List<Local> local = new java.util.ArrayList<>();
            for (int i = 0; i < 4; i++) { f.execute(); local.add(f.local()); f.millis.addAndGet(1100); f.clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(1100)); }
            assertNull(f.admission.tryAcquire(ACTOR)); assertTrue(f.store.loadAll().isEmpty());
            f.run(() -> local.getFirst().reply().accept("local ok")); assertEquals("local ok", f.message());
            // Feedback is queued inside the result callback; wait for its finally block to release admission.
            f.run(() -> { });
            try (var permit = f.admission.tryAcquire(ACTOR)) { assertNotNull(permit); }
            assertTrue(f.service.close());
            for (Local operation : local.subList(1, local.size())) f.run(() -> operation.reply().accept("late"));
            assertTrue(f.feedback.isEmpty());
        }
    }

    @Test
    void delayedLocalInitialCommandAndMissingClusterOwnerDoNotCreateOrExecuteRequest() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.policy.updateCluster("", false); f.execute(); assertTrue(f.message().contains("正在恢复"));
            f.millis.addAndGet(1100); f.clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(1100)); f.policy.updateCluster("hub_a", true); f.holdCallbacks.set(true); f.execute();
            Runnable callback = f.held(); f.millis.addAndGet(30_000); f.run(callback);
            assertTrue(f.message().contains("超过 30 秒")); assertTrue(f.locals.isEmpty()); assertTrue(f.store.loadAll().isEmpty());
        }
    }

    @Test
    void shutdownWaitsForActiveSaveCancelsQueuedSaveAndRestartUsesOriginalPacket() throws Exception {
        try (Fixture f = new Fixture(false); ExecutorService closer = Executors.newSingleThreadExecutor()) {
            f.operations.stage.set("move"); f.execute(); f.entered(); f.execute(); var stopped = closer.submit(f.service::close);
            try { assertThrows(java.util.concurrent.TimeoutException.class, () -> stopped.get(200, TimeUnit.MILLISECONDS)); }
            finally { f.operations.release.countDown(); }
            assertTrue(stopped.get(5, TimeUnit.SECONDS)); assertEquals(1, f.store.loadAll().size()); assertTrue(f.feedback.isEmpty());
        }
        try (Fixture f = new Fixture(false)) {
            byte[] original = f.store.loadAll().getFirst().packet(); f.dispatch();
            assertArrayEquals(original, encode(f.forward()));
        }
    }

    @Test
    void shutdownWaitsForResponseDeletionAndSuppressesLateFeedback() throws Exception {
        try (Fixture f = new Fixture(false); ExecutorService closer = Executors.newSingleThreadExecutor()) {
            var request = f.seed(1); f.operations.stage.set("remove"); f.receive(response(request, "hub_b")); f.entered();
            var stopped = closer.submit(f.service::close);
            try { assertThrows(java.util.concurrent.TimeoutException.class, () -> stopped.get(200, TimeUnit.MILLISECONDS)); }
            finally { f.operations.release.countDown(); }
            assertTrue(stopped.get(5, TimeUnit.SECONDS)); assertFalse(Files.exists(path(id(1)))); assertTrue(f.feedback.isEmpty());
        }
    }

    @Test
    void shutdownWaitsForAlreadyRunningGlobalCallback() throws Exception {
        try (Fixture f = new Fixture(false); ExecutorService closer = Executors.newSingleThreadExecutor()) {
            CountDownLatch entered = new CountDownLatch(1), released = new CountDownLatch(1);
            f.service.execute(ACTOR, "hub_b", ArenaRelayCommand.parse(List.of("rooms")), f.admission.tryAcquire(ACTOR), message -> {
                entered.countDown();
                try { assertTrue(released.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
            }, f.transport);
            assertTrue(entered.await(5, TimeUnit.SECONDS)); var stopped = closer.submit(f.service::close);
            try { assertThrows(java.util.concurrent.TimeoutException.class, () -> stopped.get(200, TimeUnit.MILLISECONDS)); }
            finally { released.countDown(); }
            assertTrue(stopped.get(5, TimeUnit.SECONDS)); assertTrue(f.forwarded.isEmpty());
        }
    }

    @Test
    void shutdownDeadlineReportsUnconfirmedCommitAndUnexpectedDefectFencesService() throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.operations.stage.set("move"); f.execute(); f.entered(); assertFalse(f.service.close());
            f.operations.release.countDown(); assertTrue(f.service.close());
            assertTrue(f.warnings.stream().anyMatch(value -> value.contains("exit was not confirmed")));
        }
        try (Fixture f = new Fixture(false)) {
            f.operations.unexpected.set(true); f.execute(); assertTrue(f.message().contains("已暂停"));
            f.execute(); assertTrue(f.message().contains("已暂停"));
            try (var permit = f.admission.tryAcquire(ACTOR)) { assertNotNull(permit); }
        }
    }

    private static UUID id(int value) { return new UUID(0, value); }
    private Path path(UUID id) { return directory.resolve("arena-relay/outbox/" + id + ".bin"); }
    private static byte[] encode(ArenaRelayPacket packet) { return ArenaRelayPacketCodec.encode(packet, SETTINGS.secretFor(packet.targetServer())); }
    private static ArenaRelayPacket response(ArenaRelayPacket request, String source) {
        if (request.clustered()) return ArenaRelayPacket.response(request.retarget(source), "ok");
        var result = ArenaRelayPacket.response(request, "ok");
        return new ArenaRelayPacket(result.kind(), source, result.targetServer(), result.requestId(), result.actorId(),
                result.arguments(), result.response(), result.createdAtMillis(), result.expiresAtMillis(),
                result.authorityServer(), result.clustered(), result.requestDigest());
    }
    private record Local(long deadline, Consumer<String> reply) { }

    private final class Fixture implements AutoCloseable {
        final Operations operations = new Operations();
        final PeerCommandOutboxStore store = new PeerCommandOutboxStore(directory, "arena-relay", ArenaRelayPacketCodec.MAX_PACKET_BYTES, operations);
        final AtomicLong clock = new AtomicLong(), millis = new AtomicLong(NOW);
        final PlayerRequestGate admission = new PlayerRequestGate(clock::get);
        final AtomicReference<Thread> globalThread = new AtomicReference<>();
        final ExecutorService global = Executors.newSingleThreadExecutor(work -> { Thread thread = new Thread(work, "arena-outbox-test-global"); globalThread.set(thread); return thread; });
        final AtomicBoolean holdCallbacks = new AtomicBoolean(), rejectCallbacks = new AtomicBoolean(), connected = new AtomicBoolean(true);
        final AtomicInteger capacity = new AtomicInteger(Integer.MAX_VALUE);
        final LinkedBlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>(), rejected = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<ArenaRelayPacket> forwarded = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<Local> locals = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<String> feedback = new LinkedBlockingQueue<>();
        final List<String> warnings = new CopyOnWriteArrayList<>();
        final ArenaNetworkPolicy policy;
        final ArenaRelayOutboxService service;
        Fixture(boolean clustered) {
            policy = clustered ? ArenaNetworkPolicy.clustered(new ArenaClusterSettings("hub_a", "test_network", "1",
                    List.of(URI.create("http://127.0.0.1:2379")), Set.of("hub_a", "hub_b", "hub_c"), null)) : new ArenaNetworkPolicy("hub_a", "");
            if (clustered) policy.updateCluster("hub_b", false);
            service = new ArenaRelayOutboxService(store, SETTINGS, policy, work -> {
                if (rejectCallbacks.get()) { rejected.add(work); throw new RejectedExecutionException("fixture stopped"); }
                if (holdCallbacks.get()) callbacks.add(work); else global.execute(work);
            }, (message, failure) -> warnings.add(message), clock::get, millis::get);
        }
        final ArenaRelayOutboxService.Transport transport = new ArenaRelayOutboxService.Transport() {
            @Override public boolean forward(String peer, byte[] packet) {
                assertSame(globalThread.get(), Thread.currentThread()); if (capacity.getAndDecrement() <= 0) return false;
                forwarded.add(ArenaRelayPacketCodec.decode(packet, SETTINGS.secretFor(peer), peer, Set.of("hub_a"))); return true;
            }
            @Override public boolean online(UUID actor) { assertSame(globalThread.get(), Thread.currentThread()); return true; }
            @Override public boolean stillConnected(UUID actor) { assertNotSame(globalThread.get(), Thread.currentThread()); return connected.get(); }
            @Override public void feedback(UUID actor, String message) { assertSame(globalThread.get(), Thread.currentThread()); feedback.add(message); }
            @Override public void local(UUID actor, ArenaRelayCommand command, long deadline, Consumer<String> reply) {
                assertSame(globalThread.get(), Thread.currentThread()); locals.add(new Local(deadline, reply));
            }
        };
        ArenaRelayPacket packet(int value) { return policy.coordinate(ArenaRelayPacket.request("hub_a", "hub_b", id(value), ACTOR, List.of("rooms"), NOW, NOW + 30_000)); }
        ArenaRelayPacket seed(int value) throws IOException { var packet = packet(value); store.save(packet.requestId(), encode(packet)); return packet; }
        void execute() { service.execute(ACTOR, "hub_b", ArenaRelayCommand.parse(List.of("rooms")), admission.tryAcquire(ACTOR), feedback::add, transport); }
        void dispatch() throws Exception { run(() -> service.dispatch(transport)); }
        void receive(ArenaRelayPacket response) throws Exception { run(() -> service.receiveResponse(response, transport)); }
        void run(Runnable work) throws Exception { global.submit(work).get(5, TimeUnit.SECONDS); }
        void entered() throws Exception { assertTrue(operations.entered.await(5, TimeUnit.SECONDS)); }
        Runnable held() throws Exception { Runnable value = callbacks.poll(5, TimeUnit.SECONDS); assertNotNull(value); return value; }
        void rejectedCallback() throws Exception { assertNotNull(rejected.poll(5, TimeUnit.SECONDS)); }
        ArenaRelayPacket forward() throws Exception { ArenaRelayPacket value = forwarded.poll(5, TimeUnit.SECONDS); assertNotNull(value); return value; }
        Local local() throws Exception { Local value = locals.poll(5, TimeUnit.SECONDS); assertNotNull(value); return value; }
        String message() throws Exception { String value = feedback.poll(5, TimeUnit.SECONDS); assertNotNull(value); return value; }
        @Override public void close() {
            operations.release.countDown(); service.close(); global.shutdown();
            try { assertTrue(global.awaitTermination(5, TimeUnit.SECONDS)); }
            catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
        }
    }

    private static final class Operations extends RelayStoragePaths.FileOperations {
        final AtomicReference<String> stage = new AtomicReference<>();
        final AtomicReference<Thread> thread = new AtomicReference<>();
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        final AtomicBoolean failAfterDelete = new AtomicBoolean(), unexpected = new AtomicBoolean();
        private void hold(String at) throws IOException {
            if (unexpected.compareAndSet(true, false)) throw new NullPointerException("injected worker defect");
            if (stage.compareAndSet(at, null)) {
                thread.set(Thread.currentThread()); entered.countDown();
                try { if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("Diagnostic gate timed out"); }
                catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IOException(failure); }
            }
        }
        @Override void forceDirectory(Path path) throws IOException { hold("directory"); super.forceDirectory(path); }
        @Override void move(Path temporary, Path target) throws IOException { hold("move"); super.move(temporary, target); }
        @Override boolean remove(Path path) throws IOException {
            hold("remove"); boolean removed = super.remove(path);
            if (failAfterDelete.compareAndSet(true, false)) throw new IOException("injected uncertain deletion"); return removed;
        }
    }
}
