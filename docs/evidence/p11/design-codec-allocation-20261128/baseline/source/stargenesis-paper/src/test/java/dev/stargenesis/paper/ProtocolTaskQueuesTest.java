package dev.stargenesis.paper;

import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.sim.ProtocolMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;

import static org.junit.jupiter.api.Assertions.*;

class ProtocolTaskQueuesTest {
    private static final UUID SENDER = new UUID(0, 1), TARGET = new UUID(0, 2), OTHER = new UUID(0, 3);
    @TempDir Path directory;
    private final AtomicLong clock = new AtomicLong();
    private final ProtocolTaskQueues queues = new ProtocolTaskQueues(clock::get);
    private final List<Runnable> entities = new ArrayList<>(), retired = new ArrayList<>(), global = new ArrayList<>();
    private final AtomicInteger prepared = new AtomicInteger(), committed = new AtomicInteger(), unavailable = new AtomicInteger();
    private final BiPredicate<Runnable, Runnable> scheduler = (work, cancel) -> {
        entities.add(work); retired.add(cancel); return true;
    };

    @Test
    void localSenderKeepsItsQuotaAcrossRecipientPreparationAndGlobalCommit() {
        for (int i = 0; i < 4; i++) assertTrue(local(SENDER, TARGET));
        for (int i = 0; i < 2_000; i++) assertFalse(local(SENDER, OTHER));
        assertEquals(4, entities.size());
        assertEquals(0, prepared.get());
        drain(entities);
        assertEquals(4, prepared.get());
        assertEquals(0, committed.get());
        assertFalse(local(SENDER, OTHER), "Changing recipient does not bypass the sender's outstanding requests");
        assertTrue(local(OTHER, OTHER));
        drain(entities);
        drain(global);
        assertEquals(5, committed.get());
        assertTrue(local(SENDER, TARGET));
    }

    @Test
    void localPreparationsAndAuthenticatedRelayDeliveriesShareTheRecipientQuota() {
        assertTrue(local(SENDER, TARGET));
        for (int i = 0; i < 3; i++) assertTrue(queues.receive(TARGET, scheduler, committed::incrementAndGet));
        for (int i = 0; i < 2_000; i++) {
            if (i % 2 == 0) assertFalse(queues.receive(TARGET, scheduler, () -> fail("Rejected relay executed")));
            else assertFalse(local(OTHER, TARGET));
        }
        assertEquals(4, entities.size());
        clock.addAndGet(1_000_000_000L);
        assertTrue(local(OTHER, OTHER));
        drain(entities); drain(global);
        assertEquals(5, committed.get());
    }

    @Test
    void senderRecipientForwardAndNotificationQueuesHaveSeparateGlobalBounds() {
        for (int i = 0; i < 256; i++) assertTrue(local(new UUID(1, i), new UUID(2, i)));
        assertFalse(local(SENDER, TARGET));
        assertFalse(queues.receive(TARGET, scheduler, () -> fail()));
        for (int i = 0; i < 256; i++) {
            assertTrue(queues.forward(new UUID(3, i), scheduler, committed::incrementAndGet));
            assertTrue(queues.notify(new UUID(4, i), scheduler, committed::incrementAndGet));
        }
        assertFalse(queues.forward(SENDER, scheduler, () -> fail()));
        assertFalse(queues.notify(SENDER, scheduler, () -> fail()));
        assertEquals(768, entities.size());
        drain(entities);
        assertFalse(local(SENDER, TARGET), "Source capacity stays held until global completion");
        assertTrue(queues.receive(TARGET, scheduler, committed::incrementAndGet));
        drain(global); drain(entities);
        assertEquals(769, committed.get());
    }

    @Test
    void waitingInTwoSchedulersNeverRenewsTheOriginalLocalDeadline() {
        assertTrue(local(SENDER, TARGET));
        clock.set(29_000_000_000L);
        drain(entities);
        assertEquals(1, prepared.get());
        clock.set(30_000_000_000L);
        drain(global);
        assertEquals(0, committed.get());
        assertEquals(1, unavailable.get());
        assertTrue(local(SENDER, TARGET));
        clock.addAndGet(30_000_000_000L);
        drain(entities);
        assertEquals(1, prepared.get(), "Expired target work must not read player state");
        assertTrue(global.isEmpty());
        assertEquals(2, unavailable.get());
        assertTrue(local(SENDER, TARGET));
        clock.addAndGet(29_999_999_999L);
        drain(entities); drain(global);
        assertEquals(1, committed.get());
    }

    @Test
    void falseThrowingAndRetiredEntitySchedulersReleaseBothPermits() {
        for (int i = 0; i < 4; i++) assertFalse(queues.local(SENDER, TARGET, (work, cancel) -> false,
                () -> { fail(); return null; }, global::add, unavailable::incrementAndGet));
        for (int i = 0; i < 4; i++) assertTrue(local(SENDER, TARGET));
        retired.forEach(Runnable::run);
        retired.forEach(Runnable::run);
        drain(entities);
        assertEquals(4, unavailable.get());
        assertEquals(0, prepared.get());
        clock.addAndGet(2_000_000_000L);
        for (int i = 0; i < 4; i++) assertThrows(RejectedExecutionException.class, () ->
                queues.local(SENDER, TARGET, (work, cancel) -> { throw new RejectedExecutionException(); },
                        () -> null, global::add, unavailable::incrementAndGet));
        for (int i = 0; i < 4; i++) assertTrue(local(SENDER, TARGET));
        drain(entities); drain(global);
        assertEquals(4, committed.get());
    }

    @Test
    void preparationGlobalSchedulingAndCommitFailuresDoNotLeakSenderCapacity() {
        for (int i = 0; i < 4; i++) {
            assertTrue(queues.local(SENDER, TARGET, scheduler, () -> { throw new IllegalStateException("read failed"); },
                    global::add, unavailable::incrementAndGet));
            assertThrows(IllegalStateException.class, () -> entities.removeFirst().run());
        }
        for (int i = 0; i < 4; i++) assertTrue(queues.local(SENDER, TARGET, scheduler,
                () -> committed::incrementAndGet, work -> { throw new RejectedExecutionException(); }, unavailable::incrementAndGet));
        drain(entities);
        assertEquals(4, unavailable.get());
        clock.addAndGet(2_000_000_000L);
        for (int i = 0; i < 4; i++) assertTrue(queues.local(SENDER, TARGET, scheduler,
                () -> () -> { throw new IllegalStateException("commit failed"); }, global::add, unavailable::incrementAndGet));
        drain(entities);
        while (!global.isEmpty()) assertThrows(IllegalStateException.class, () -> global.removeFirst().run());
        for (int i = 0; i < 4; i++) assertTrue(local(SENDER, TARGET));
        drain(entities); drain(global);
        assertEquals(4, committed.get());
    }

    @Test
    void retiredCallbacksAfterPreparationCannotCancelOrDuplicateAGlobalCommit() {
        assertTrue(local(SENDER, TARGET));
        Runnable recipientTask = entities.getFirst();
        drain(entities);
        retired.getFirst().run(); recipientTask.run();
        Runnable commit = global.getFirst();
        drain(global); commit.run();
        assertEquals(1, prepared.get());
        assertEquals(1, committed.get());
        assertEquals(0, unavailable.get());
    }

    @Test
    void shutdownSkipsQueuedPreparationCommitForwardAndNotificationWork() {
        assertTrue(local(SENDER, TARGET));
        drain(entities);
        assertTrue(local(SENDER, TARGET));
        assertTrue(queues.receive(TARGET, scheduler, () -> fail()));
        assertTrue(queues.forward(TARGET, scheduler, () -> fail()));
        assertTrue(queues.notify(TARGET, scheduler, () -> fail()));
        queues.close();
        drain(entities); drain(global);
        assertEquals(1, prepared.get());
        assertEquals(0, committed.get());
        assertFalse(local(SENDER, TARGET));
        assertFalse(queues.receive(TARGET, scheduler, () -> fail()));
        assertFalse(queues.forward(TARGET, scheduler, () -> fail()));
        assertFalse(queues.notify(TARGET, scheduler, () -> fail()));
    }

    @Test
    void forwardingAndFeedbackHaveCarrierCapsShortDeadlinesAndGradualRefill() {
        for (int i = 0; i < 16; i++) {
            assertTrue(queues.forward(TARGET, scheduler, committed::incrementAndGet));
            assertTrue(queues.notify(TARGET, scheduler, committed::incrementAndGet));
        }
        assertFalse(queues.forward(TARGET, scheduler, () -> fail()));
        assertFalse(queues.notify(TARGET, scheduler, () -> fail()));
        assertTrue(queues.forward(OTHER, scheduler, committed::incrementAndGet));
        clock.set(5_000_000_000L);
        drain(entities);
        assertEquals(0, committed.get());
        for (int i = 0; i < 64; i++) {
            assertTrue(queues.forward(TARGET, scheduler, committed::incrementAndGet));
            drain(entities);
        }
        assertFalse(queues.forward(TARGET, scheduler, () -> fail()));
        clock.addAndGet(15_625_000L);
        assertTrue(queues.forward(TARGET, scheduler, committed::incrementAndGet));
        assertFalse(queues.forward(TARGET, scheduler, () -> fail()));
        drain(entities);
        assertEquals(65, committed.get());
    }

    @Test
    void expiredDeliveryLeavesOriginalSignedOutboxAndReceiptFreeInboxForRetry() throws Exception {
        long nowMillis = 1_800_000_000_000L;
        UUID messageId = new UUID(0, 4);
        byte[] secret = new byte[32];
        var packet = new ProtocolRelayPacket("hub_a", "hub_b", messageId, SENDER, "sender", TARGET,
                "genesis:protocol", "sequence=2:42", nowMillis, nowMillis + 120_000);
        byte[] signed = ProtocolRelayPacketCodec.encode(packet, secret);
        var outbox = new ProtocolRelayOutboxStore(directory);
        outbox.save(messageId, signed);
        var inbox = new AtomicReference<>(ProtocolInboxCheckpoint.empty(TARGET));
        byte[] before = ProtocolInboxCheckpointCodec.encode(inbox.get());
        Runnable deliver = () -> {
            var decoded = ProtocolRelayPacketCodec.decode(signed, secret, "hub_b", Set.of("hub_a"),
                    nowMillis + clock.get() / 1_000_000L);
            var entry = new ProtocolInboxEntry(new ProtocolMessage(4, nowMillis, nowMillis + 120_000,
                    new AgentId(SENDER), new AgentId(TARGET), decoded.protocolId(), decoded.payload()), "sender", messageId);
            inbox.set(inbox.get().appendRelay(entry, messageId, decoded.expiresAtMillis(),
                    nowMillis + clock.get() / 1_000_000L));
            committed.incrementAndGet();
        };
        assertTrue(queues.receive(TARGET, scheduler, deliver));
        clock.set(30_000_000_000L);
        drain(entities);
        assertEquals(0, committed.get());
        assertArrayEquals(before, ProtocolInboxCheckpointCodec.encode(inbox.get()));
        assertArrayEquals(signed, outbox.load(messageId).orElseThrow().packet());
        assertTrue(queues.receive(TARGET, scheduler, deliver));
        drain(entities);
        assertEquals(1, inbox.get().entries().size());
        assertEquals(1, inbox.get().relayReceipts().size());
        inbox.set(ProtocolInboxCheckpointCodec.decode(ProtocolInboxCheckpointCodec.encode(inbox.get().clearMessages()), TARGET));
        assertTrue(queues.receive(TARGET, scheduler, deliver));
        drain(entities);
        assertTrue(inbox.get().entries().isEmpty());
        assertEquals(1, inbox.get().relayReceipts().size());
        assertArrayEquals(signed, outbox.load(messageId).orElseThrow().packet());
    }

    @Test
    void asyncPreparationHoldsBothQuotasAndCannotRenewAdmissionTime() {
        var ready = new ArrayList<java.util.function.Consumer<Runnable>>();
        for (int i = 0; i < 4; i++) assertTrue(queues.localAsync(SENDER, TARGET, scheduler, ready::add,
                global::add, unavailable::incrementAndGet));
        drain(entities);
        assertFalse(local(SENDER, OTHER));
        assertFalse(queues.receive(TARGET, scheduler, () -> fail()));
        clock.set(30_000_000_000L);
        ready.forEach(result -> result.accept(committed::incrementAndGet));
        assertTrue(queues.receive(TARGET, scheduler, committed::incrementAndGet));
        drain(global); drain(entities);
        assertEquals(1, committed.get()); assertEquals(4, unavailable.get());
    }

    @Test
    void asyncReceiverHoldsRecipientQuotaUntilStorageAndAckComplete() {
        var done = new ArrayList<Runnable>();
        for (int i = 0; i < 4; i++) assertTrue(queues.receiveAsync(TARGET, scheduler, done::add));
        drain(entities);
        assertFalse(local(SENDER, TARGET));
        done.forEach(Runnable::run); done.forEach(Runnable::run);
        assertTrue(local(SENDER, TARGET)); drain(entities); drain(global);
        assertEquals(1, committed.get());
    }

    @Test
    void senderStorageTimeIsIncludedBeforeRecipientScheduling() {
        var permit = queues.acquireSubmission(SENDER);
        assertNotNull(permit);
        clock.set(30_000_000_000L);
        assertTrue(queues.localAsync(permit, TARGET, scheduler, result -> fail("Expired preparation ran"),
                global::add, unavailable::incrementAndGet));
        drain(entities); assertEquals(1, unavailable.get()); assertTrue(global.isEmpty());
    }

    @Test
    void duplicateAsyncAnswerAndRetirementDoNotDuplicateGlobalCommit() {
        var ready = new AtomicReference<java.util.function.Consumer<Runnable>>();
        assertTrue(queues.localAsync(SENDER, TARGET, scheduler, ready::set, global::add, unavailable::incrementAndGet));
        drain(entities); retired.getFirst().run();
        ready.get().accept(committed::incrementAndGet); ready.get().accept(committed::incrementAndGet);
        drain(global); assertEquals(1, committed.get()); assertEquals(0, unavailable.get());
    }

    @Test
    void receiverCarriesOriginalAdmissionDeadlineIntoItsStorageQueue() {
        var guard = new AtomicReference<java.util.function.BooleanSupplier>();
        var done = new AtomicReference<Runnable>();
        assertTrue(queues.receiveAsyncChecked(TARGET, scheduler, (current, finish) -> { guard.set(current); done.set(finish); }));
        clock.set(29_000_000_000L); drain(entities);
        assertTrue(guard.get().getAsBoolean());
        clock.set(30_000_000_000L);
        assertFalse(guard.get().getAsBoolean(), "Worker handoff cannot renew the original deadline");
        done.get().run();
        assertTrue(queues.receive(TARGET, scheduler, committed::incrementAndGet)); drain(entities);
        assertEquals(1, committed.get());
    }

    @Test
    void rejectedAsyncPreparationSettlesBothQuotasAndReportsUnavailable() {
        for (int i = 0; i < 4; i++) assertTrue(queues.localAsync(SENDER, TARGET, scheduler,
                ready -> { throw new RejectedExecutionException(); }, global::add, unavailable::incrementAndGet));
        drain(entities); assertEquals(4, unavailable.get());
        assertTrue(local(SENDER, TARGET)); drain(entities); drain(global); assertEquals(1, committed.get());
    }

    private boolean local(UUID sender, UUID recipient) {
        return queues.local(sender, recipient, scheduler, () -> { prepared.incrementAndGet(); return committed::incrementAndGet; },
                global::add, unavailable::incrementAndGet);
    }

    private static void drain(List<Runnable> tasks) { while (!tasks.isEmpty()) tasks.removeFirst().run(); }
}
