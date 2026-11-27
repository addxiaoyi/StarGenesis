package dev.stargenesis.paper.communication;

import dev.stargenesis.paper.runtime.PlayerCommandQueue.Connection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class RadioRuntimeTest {
    private static final UUID ALICE = new UUID(0, 501), BOB = new UUID(0, 502);
    private static final Duration WAIT = Duration.ofSeconds(3);
    private static final VirtualMessageBus.Endpoint ENDPOINT = new VirtualMessageBus.Endpoint("runtime", 0, 0, 0, 16);
    private static final Set<VirtualMessageBus.ProtocolKey> INSTALLED = Set.of(RadioProtocol.key(), ServiceContractDefinition.key());
    @TempDir Path directory;

    @Test void fullQueueNeverBlocksAdmissionDisconnectOrTickAndDiscardsOldConnectionCommands() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var staleRuns = new AtomicInteger();
        var lateResponse = new AtomicBoolean();
        try (var runtime = runtime()) {
            Connection old = runtime.connected(ALICE);
            await(runtime, old, service -> { service.join(ALICE, ENDPOINT, INSTALLED); return List.of(); });
            runtime.execute(old, service -> {
                assertEquals("StarGenesis-Radio", Thread.currentThread().getName());
                entered.countDown(); waitFor(release); return List.of("late");
            }, lines -> lateResponse.set(true));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            try {
                var admission = CompletableFuture.runAsync(() -> {
                    for (int index = 0; index < 128; index++)
                        runtime.execute(old, service -> { staleRuns.incrementAndGet(); return List.of(); }, lines -> { });
                    assertThrows(RejectedExecutionException.class, () -> runtime.execute(old, service -> List.of(), lines -> { }));
                    for (int index = 0; index < 1000; index++) runtime.requestTick();
                    runtime.disconnected(ALICE);
                    runtime.connected(ALICE);
                });
                admission.get(3, TimeUnit.SECONDS);
                assertFalse(runtime.isCurrent(old));
            } finally { release.countDown(); }
            List<String> state = awaitEventually(runtime, runtime.connection(ALICE), service ->
                    List.of(Integer.toString(service.participantCount()), Long.toString(service.tick())));
            assertEquals(List.of("0", "0"), state);
            assertEquals(0, staleRuns.get());
            assertFalse(lateResponse.get());
        } finally { release.countDown(); }
    }

    @Test void repeatedTickRequestsCoalesceWhileWorkerIsBusy() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var runtime = runtime()) {
            Connection player = runtime.connected(ALICE);
            runtime.execute(player, service -> { entered.countDown(); waitFor(release); return List.of(); }, lines -> { });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            for (int index = 0; index < 1000; index++) runtime.requestTick();
            release.countDown();
            assertEquals(List.of("1"), await(runtime, player, service -> List.of(Long.toString(service.tick()))));
            runtime.close();
            assertTrue(runtime.isStopped());
            assertEquals(1, store().load().orElseThrow().radio().tick());
        } finally { release.countDown(); }
    }

    @Test void closeWithFullQueueSavesDirtyTickWithoutRunningUnstartedCommands() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var discarded = new AtomicInteger();
        try (var runtime = runtime()) {
            Connection player = runtime.connected(ALICE);
            runtime.execute(player, service -> {
                service.advance(); entered.countDown(); waitFor(release); return List.of();
            }, lines -> { });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            for (int index = 0; index < 128; index++)
                runtime.execute(player, service -> { discarded.incrementAndGet(); return List.of(); }, lines -> { });
            var closing = CompletableFuture.supplyAsync(() -> runtime.close(WAIT, WAIT));
            long deadline = System.nanoTime() + WAIT.toNanos();
            while (!runtime.isClosed() && System.nanoTime() < deadline) Thread.sleep(1);
            assertTrue(runtime.isClosed());
            release.countDown();
            assertTrue(closing.get(5, TimeUnit.SECONDS).complete());
            assertTrue(runtime.isStopped());
            assertEquals(0, discarded.get());
            assertEquals(1, store().load().orElseThrow().radio().tick());
            assertThrows(RejectedExecutionException.class, () -> runtime.execute(player, service -> List.of(), lines -> { }));
        } finally { release.countDown(); }
    }

    @Test void failedSaveNeverConfirmsSuccessAndCanRetryWithSameIdentity() throws Exception {
        try (var runtime = runtime()) {
            Connection alice = runtime.connected(ALICE);
            Connection bob = runtime.connected(BOB);
            await(runtime, alice, service -> { service.join(ALICE, ENDPOINT, INSTALLED); return List.of(); });
            await(runtime, bob, service -> { service.join(BOB, ENDPOINT, INSTALLED); return List.of(); });
            Path blocker = directory.resolve("radio-state.json.tmp");
            Files.createDirectory(blocker);
            List<String> failure = await(runtime, alice, service -> {
                service.send(ALICE, RadioProtocol.protocol(), BOB, 1, payload()); return List.of("committed");
            });
            assertEquals(List.of("无线操作未保存，原状态已保留；可稍后重试。"), failure);
            assertFalse(Files.exists(directory.resolve("radio-state.json")));
            assertEquals(List.of("0"), await(runtime, alice, service -> List.of(Integer.toString(service.retainedEvidenceCount()))));
            Files.delete(blocker);
            assertEquals(List.of("true"), await(runtime, alice, service ->
                    List.of(Boolean.toString(service.send(ALICE, RadioProtocol.protocol(), BOB, 1, payload()).queued()))));
            assertEquals(1, store().load().orElseThrow().radio().evidence().size());
            assertEquals(List.of("false"), await(runtime, alice, service ->
                    List.of(Boolean.toString(service.send(ALICE, RadioProtocol.protocol(), BOB, 1, payload()).queued()))));
        }
    }

    @Test void timedOutWriteRetainsDirectoryOwnershipAndDoesNotClaimCleanShutdown() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var runtime = runtime()) {
            Connection player = runtime.connected(ALICE);
            runtime.execute(player, service -> { entered.countDown(); waitFor(release); service.advance(); return List.of(); }, lines -> { });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            var result = runtime.close(Duration.ZERO, Duration.ofMillis(20));
            assertFalse(result.complete());
            assertFalse(runtime.isStopped());
            assertThrows(IOException.class, this::runtime);
            release.countDown();
            assertTrue(runtime.close(WAIT, WAIT).complete());
            assertFalse(runtime.isStopped(), "A cancelled final checkpoint cannot be reported as saved");
            assertFalse(Files.exists(directory.resolve("radio-state.json")));
        } finally { release.countDown(); }
        try (var restarted = runtime()) {
            var player = restarted.connected(ALICE);
            assertEquals(List.of("0"), await(restarted, player, service -> List.of(Long.toString(service.tick()))));
        }
    }

    @Test void finalSaveFailureReportsUncleanAndKeepsLastCommittedFile() throws Exception {
        try (var runtime = runtime()) {
            Connection player = runtime.connected(ALICE);
            await(runtime, player, service -> { service.advance(); service.flush(); return List.of(); });
            byte[] before = Files.readAllBytes(directory.resolve("radio-state.json"));
            await(runtime, player, service -> { service.advance(); return List.of(); });
            Files.createDirectory(directory.resolve("radio-state.json.tmp"));
            assertTrue(runtime.close(WAIT, WAIT).complete());
            assertFalse(runtime.isStopped());
            assertArrayEquals(before, Files.readAllBytes(directory.resolve("radio-state.json")));
        }
    }

    @Test void periodicSaveFailureRetriesTheSameLogicalTick() throws Exception {
        try (var runtime = runtime()) {
            Connection player = runtime.connected(ALICE);
            await(runtime, player, service -> {
                for (int tick = 0; tick < 19; tick++) service.advance();
                return List.of();
            });
            Path blocker = directory.resolve("radio-state.json.tmp");
            Files.createDirectory(blocker);
            runtime.requestTick();
            assertEquals(List.of("19"), await(runtime, player, service -> List.of(Long.toString(service.tick()))));
            assertFalse(runtime.isClosed());
            assertFalse(Files.exists(directory.resolve("radio-state.json")));
            Files.delete(blocker);
            runtime.requestTick();
            assertEquals(List.of("20"), await(runtime, player, service -> List.of(Long.toString(service.tick()))));
            assertEquals(20, store().load().orElseThrow().radio().tick());
            runtime.close();
            assertTrue(runtime.isStopped());
        }
    }

    @Test void invalidStartupReleasesLeaseWithoutRewritingCorruptState() throws Exception {
        Path file = directory.resolve("radio-state.json");
        Files.writeString(file, "invalid");
        assertThrows(IOException.class, this::runtime);
        assertEquals("invalid", Files.readString(file));
        Files.delete(file);
        try (var runtime = runtime()) { assertFalse(runtime.isClosed()); }
    }

    private RadioRuntime runtime() throws IOException {
        var logger = Logger.getAnonymousLogger(); logger.setLevel(Level.OFF);
        return new RadioRuntime(directory, 64, logger);
    }
    private RadioPersistence store() throws IOException {
        return new RadioPersistence(directory.resolve("radio-state.json"), RadioProtocol.protocol(),
                ServiceContractDefinition.protocol(), ServiceContractDefinition.contract());
    }
    private static Map<String, String> payload() { return Map.of("sequence", "1", "channel", "runtime", "value", "test"); }
    private static List<String> await(RadioRuntime runtime, Connection player, RadioRuntime.Operation operation) throws Exception {
        var result = new CompletableFuture<List<String>>();
        runtime.execute(player, operation, result::complete);
        return result.get(3, TimeUnit.SECONDS);
    }
    private static List<String> awaitEventually(RadioRuntime runtime, Connection player, RadioRuntime.Operation operation) throws Exception {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (true) {
            try { return await(runtime, player, operation); }
            catch (RejectedExecutionException full) { if (System.nanoTime() >= deadline) throw full; Thread.sleep(1); }
        }
    }
    private static void waitFor(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try { latch.await(); break; } catch (InterruptedException ignored) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
