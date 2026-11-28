package dev.stargenesis.paper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class FactoryServiceTest {
    private static final UUID ACTOR = new UUID(0, 1), OTHER = new UUID(0, 2);
    private static final List<UUID> MEMBERS = List.of(ACTOR, OTHER, new UUID(0, 3), new UUID(0, 4));
    @TempDir Path directory;
    private final AtomicLong clock = new AtomicLong();
    private final List<Runnable> queue = new ArrayList<>();
    private final AtomicInteger inspections = new AtomicInteger();
    private final List<String> warnings = new ArrayList<>();
    private final List<String> replies = new ArrayList<>();

    @Test
    void localPeerAndMenuRequestsShareOneActorLimitBeforeSchedulingOrStorage() throws Exception {
        FactoryService service = service();
        Map<String, String> before = files();
        service.execute(ACTOR, new String[] {"status"}, replies::add);
        service.execute(ACTOR, new String[] {"status"}, replies::add);
        service.inspectOrganization(ACTOR, view -> assertTrue(view.factoryStarted()), replies::add);
        service.executeRelayed(request("status"), replies::add);
        assertEquals(4, queue.size());
        for (int i = 0; i < 2_000; i++) {
            switch (i % 3) {
                case 0 -> service.execute(ACTOR, new String[] {"advance", "0", "1"}, replies::add);
                case 1 -> service.executeRelayed(request("advance", "0", "1"), replies::add);
                default -> service.inspectOrganization(ACTOR, view -> fail("Rejected inspection ran"), replies::add);
            }
        }
        assertEquals(4, queue.size());
        assertEquals(2_000, replies.size());
        assertTrue(replies.stream().allMatch(value -> value == null || value.contains("队列繁忙")));
        assertEquals(0, inspections.get());
        assertEquals(before, files(), "Rejected operations must not create receipts or change the ledger");
        service.execute(OTHER, new String[] {"status"}, replies::add);
        assertEquals(5, queue.size());
        drain();
        assertEquals(1, inspections.get());
        assertEquals(0, new FactoryCheckpointStore(directory).load().orElseThrow().tick());
        assertEquals(1, service.relayReceipts().size(), "Only the accepted peer query gets a receipt");
    }

    @Test
    void cyclingActorsCannotCreateAnUnboundedTargetQueue() throws Exception {
        FactoryService service = service();
        Map<String, String> before = files();
        for (int i = 0; i < 300; i++)
            service.execute(new UUID(1, i), new String[] {"status"}, replies::add);
        assertEquals(256, queue.size());
        assertEquals(44, replies.size());
        assertEquals(before, files());
        drain();
        assertEquals(300, replies.size());
        assertEquals(before, files());
    }

    @Test
    void expiredWorkDoesNotReadMenusWriteReceiptsOrCommitAndOriginalPeerRequestCanRetry() throws Exception {
        FactoryService service = service();
        Map<String, String> before = files();
        FactoryRelayPacket packet = request("station", "queue", "factory:frame", "11", "1");
        service.execute(ACTOR, new String[] {"advance", "0", "1"}, replies::add);
        service.executeRelayed(packet, replies::add);
        service.inspectOrganization(ACTOR, view -> fail("Expired inspection ran"), replies::add);
        clock.set(30_000_000_000L);
        drain();
        assertEquals(3, replies.size());
        assertTrue(replies.get(0).contains("已过期"));
        assertNull(replies.get(1), "No terminal acknowledgement: the source keeps the original request");
        assertTrue(replies.get(2).contains("已过期"));
        assertEquals(0, inspections.get());
        assertEquals(before, files());
        service.executeRelayed(packet, replies::add);
        drain();
        assertTrue(replies.getLast().contains("预计 tick 2"));
        var committed = new FactoryCheckpointStore(directory).load().orElseThrow();
        assertEquals(1, committed.stationJobs().size());
        assertEquals(FactoryRelayReceiptStore.State.DONE,
                service.relayReceipts().find(packet.requestId()).orElseThrow().state());
        service.executeRelayed(packet, replies::add);
        drain();
        assertEquals(committed, new FactoryCheckpointStore(directory).load().orElseThrow());
        assertEquals(replies.get(3), replies.get(4));
    }

    @Test
    void queueDeadlineIsExclusiveAndLocalArgumentsAreCopiedBeforeExecution() throws Exception {
        FactoryService service = service();
        String[] arguments = {"advance", "0", "1"};
        service.execute(ACTOR, arguments, replies::add);
        arguments[2] = "2";
        clock.set(29_999_999_999L);
        drain();
        assertEquals(1, new FactoryCheckpointStore(directory).load().orElseThrow().tick());
        assertFalse(replies.getFirst().contains("已过期"));
    }

    @Test
    void cancelledProductionRetryRepliesLocallyAndThroughDurableRelayRecovery() throws Exception {
        FactoryService service = service();
        String[] production = {"station", "queue", "factory:frame", "11", "1"};
        service.execute(ACTOR, production, replies::add);
        drain();
        service.execute(ACTOR, new String[] {"station", "cancel", "12"}, replies::add);
        drain();
        byte[] cancelled = Files.readAllBytes(directory.resolve("factory-v1.checkpoint"));
        service.execute(ACTOR, production, replies::add);
        drain();
        assertTrue(replies.getLast().contains("历史结果：已排入任务"));
        FactoryRelayPacket packet = request(production);
        service.executeRelayed(packet, replies::add);
        drain();
        String historicalReply = replies.getLast();
        assertTrue(historicalReply.contains("历史结果：已排入任务"));
        assertArrayEquals(cancelled, Files.readAllBytes(directory.resolve("factory-v1.checkpoint")));
        assertEquals(FactoryRelayReceiptStore.State.DONE,
                service.relayReceipts().find(packet.requestId()).orElseThrow().state());
        service.close();

        FactoryService recovered = new FactoryService(new FactoryStorage(directory), queue::add, Runnable::run, List::of,
                warnings::add, new PlayerRequestGate(clock::get));
        Map<String, String> committed = files();
        recovered.executeRelayed(packet, replies::add);
        drain();
        assertEquals(historicalReply, replies.getLast());
        assertEquals(committed, files());
        assertTrue(warnings.isEmpty());
        recovered.close();
    }

    @Test
    void shutdownSkipsAlreadyQueuedWritesAndRejectsAllNewEntryPoints() throws Exception {
        FactoryService service = service();
        Map<String, String> before = files();
        service.execute(ACTOR, new String[] {"advance", "0", "1"}, replies::add);
        service.executeRelayed(request("advance", "0", "1"), replies::add);
        service.inspectOrganization(ACTOR, view -> fail("Closed inspection ran"), replies::add);
        service.close();
        drain();
        assertTrue(replies.isEmpty());
        service.execute(ACTOR, new String[] {"advance", "0", "1"}, replies::add);
        service.executeRelayed(request("advance", "0", "1"), replies::add);
        service.inspectOrganization(ACTOR, view -> fail("Closed inspection scheduled"), replies::add);
        service.execute(null, new String[] {"advance", "0", "1"}, replies::add);
        assertTrue(queue.isEmpty());
        assertEquals(4, replies.size());
        assertNull(replies.get(1));
        assertEquals(0, inspections.get());
        assertEquals(before, files());
    }

    @Test
    void deliveredContributionRetryGetsADurableRelayReceiptWithoutChangingTheLedger() throws Exception {
        FactorySession delivered = FactorySession.start(MEMBERS).command(ACTOR,
                new String[] {"order", "factory:delivered", "4", "10", "1", "2"}).session();
        for (UUID member : MEMBERS)
            delivered = delivered.command(member, new String[] {"bid", "factory:delivered", "1", "5"}).session();
        String[] contribution = {"contribute", "factory:delivered", "2", "4"};
        delivered = delivered.command(ACTOR, contribution).session();
        delivered = delivered.command(ACTOR, new String[] {"fulfill", "factory:delivered"}).session();
        new FactoryCheckpointStore(directory).save(delivered.checkpoint());
        byte[] original = Files.readAllBytes(directory.resolve("factory-v1.checkpoint"));
        FactoryRelayPacket packet = request(contribution);
        FactoryService service = new FactoryService(new FactoryStorage(directory), queue::add, Runnable::run, List::of,
                warnings::add, new PlayerRequestGate(clock::get));
        service.executeRelayed(packet, replies::add);
        drain();
        String response = replies.getLast();
        assertTrue(response.contains("该贡献已登记"));
        assertEquals(FactoryRelayReceiptStore.State.DONE,
                service.relayReceipts().find(packet.requestId()).orElseThrow().state());
        assertArrayEquals(original, Files.readAllBytes(directory.resolve("factory-v1.checkpoint")));
        service.close();
        FactoryService restored = new FactoryService(new FactoryStorage(directory), queue::add, Runnable::run, List::of,
                warnings::add, new PlayerRequestGate(clock::get));
        Map<String, String> committed = files();
        restored.executeRelayed(packet, replies::add);
        drain();
        assertEquals(response, replies.getLast());
        assertEquals(committed, files());
        assertTrue(warnings.isEmpty());
        restored.close();
    }

    @Test
    void schedulerRejectionReleasesPermitsAndKeepsPeerRequestsRetryable() throws Exception {
        AtomicBoolean reject = new AtomicBoolean(true);
        FactoryService service = service(work -> {
            if (reject.get()) throw new RejectedExecutionException("fixture queue full");
            queue.add(work);
        });
        Map<String, String> before = files();
        for (int i = 0; i < 4; i++) service.executeRelayed(request("advance", "0", "1"), replies::add);
        assertEquals(4, replies.size());
        assertTrue(replies.stream().allMatch(java.util.Objects::isNull));
        assertEquals(before, files());
        reject.set(false);
        for (int i = 0; i < 4; i++) service.execute(ACTOR, new String[] {"status"}, replies::add);
        assertEquals(4, queue.size(), "Every permit from a scheduler failure must be released");
        drain();
        assertEquals(before, files());
    }

    @Test
    void writeFailureAndThrowingReplyReleasePermitsForLaterCommands() throws Exception {
        FactoryService service = service();
        Path checkpoint = directory.resolve("factory-v1.checkpoint");
        byte[] initial = Files.readAllBytes(checkpoint);
        Files.delete(checkpoint);
        Files.createDirectory(checkpoint);
        Files.writeString(checkpoint.resolve("blocker"), "force an atomic replacement failure");
        for (int i = 0; i < 4; i++) {
            service.execute(ACTOR, new String[] {"advance", "0", "1"}, replies::add);
            drain();
        }
        assertEquals(4, warnings.size());
        assertTrue(replies.stream().allMatch(value -> value.contains("持久化恢复")));
        Files.delete(checkpoint.resolve("blocker"));
        Files.delete(checkpoint);
        Files.write(checkpoint, initial);
        service.execute(ACTOR, new String[] {"status"}, message -> { throw new IllegalStateException("caller failed"); });
        assertThrows(IllegalStateException.class, () -> queue.removeFirst().run());
        service.execute(ACTOR, new String[] {"advance", "0", "1"}, replies::add);
        drain();
        assertEquals(1, new FactoryCheckpointStore(directory).load().orElseThrow().tick());
    }

    @Test
    void consoleRequestsAreBoundedWithoutConsumingAPlayersPerActorQuota() throws Exception {
        FactoryService service = service();
        for (int i = 0; i < 20; i++) service.execute(null, new String[] {"status"}, replies::add);
        assertEquals(4, queue.size());
        assertEquals(16, replies.size());
        service.execute(ACTOR, new String[] {"status"}, replies::add);
        assertEquals(5, queue.size());
        drain();
    }

    private FactoryService service() throws IOException { return service(queue::add); }

    private FactoryService service(java.util.function.Consumer<Runnable> scheduler) throws IOException {
        new FactoryCheckpointStore(directory).save(FactorySession.start(MEMBERS).checkpoint());
        return new FactoryService(new FactoryStorage(directory), scheduler, Runnable::run, () -> {
            inspections.incrementAndGet();
            return List.of(new FactoryService.OnlineMember(ACTOR, "Member"));
        }, warnings::add, new PlayerRequestGate(clock::get));
    }

    private static FactoryRelayPacket request(String... arguments) {
        return FactoryRelayPacket.request("source", "target", UUID.randomUUID(), ACTOR, List.of(arguments));
    }

    private void drain() {
        while (!queue.isEmpty()) queue.removeFirst().run();
    }

    private Map<String, String> files() throws IOException {
        Map<String, String> snapshot = new TreeMap<>();
        try (var files = Files.walk(directory)) {
            for (Path file : files.filter(Files::isRegularFile).toList())
                snapshot.put(directory.relativize(file).toString(), java.util.HexFormat.of().formatHex(Files.readAllBytes(file)));
        }
        return snapshot;
    }
}
