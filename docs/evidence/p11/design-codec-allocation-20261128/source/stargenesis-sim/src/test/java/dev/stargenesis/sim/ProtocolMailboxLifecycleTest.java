package dev.stargenesis.sim;

import dev.stargenesis.api.sim.AgentId;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class ProtocolMailboxLifecycleTest {
    private static final AgentId A = id(1);
    private static final AgentId B = id(2);
    private static final String PROTOCOL = "genesis:trade";
    private static final Comparator<ProtocolMessage> ORDER = Comparator.comparing(ProtocolMessage::sender)
            .thenComparingLong(ProtocolMessage::sentAt).thenComparingLong(ProtocolMessage::sequence);

    @Test void cumulativePermissionsStayBoundedWithoutLosingEarlierGrantsOrPendingMessages() {
        ProtocolMailboxHub hub = new ProtocolMailboxHub();
        Set<String> first = IntStream.range(0, 63).mapToObj(i -> "genesis:p" + i).collect(Collectors.toSet());
        hub.register(A, first);
        hub.register(B, Set.of("genesis:p0", "genesis:p63", "genesis:p64"));
        hub.send(A, B, "genesis:p0", "queued before the grant", 20);
        hub.register(A, Set.of("genesis:p0", "genesis:p63"));
        var before = hub.checkpoint();
        hub.register(A, first);
        assertEquals(before, hub.checkpoint());
        assertThrows(IllegalArgumentException.class, () -> hub.register(A, Set.of("genesis:p63", "genesis:p64")));
        assertEquals(before, hub.checkpoint());
        ProtocolMailboxHub restored = roundTrip(hub);
        assertEquals(ProtocolDelivery.Status.QUEUED, restored.send(A, B, "genesis:p63", "allowed", 20).status());
        assertEquals("PROTOCOL_NOT_AUTHORIZED", restored.send(A, B, "genesis:p64", "denied", 20).reason());
    }

    @Test void fullQueueRejectionDoesNotCreateAPhantomRecipientOrPreventRetirement() {
        ProtocolMailboxHub hub = fullHub();
        AgentId idle = id(999);
        hub.register(idle, Set.of(PROTOCOL));
        var before = hub.checkpoint();
        assertEquals("MAILBOX_FULL", hub.send(A, idle, PROTOCOL, "rejected", 20).reason());
        assertFalse(hub.pendingRecipients().contains(idle));
        assertEquals(before.pendingMessages(), hub.checkpoint().pendingMessages());
        assertEquals(1, hub.checkpoint().sendsThisStep()); // Rejections still consume the send budget.
        assertTrue(hub.retireIfIdle(idle));
        hub.drain(id(100));
        hub.register(idle, Set.of(PROTOCOL));
        assertEquals(ProtocolDelivery.Status.QUEUED, hub.send(A, idle, PROTOCOL, "retry", 20).status());
        assertEquals(hub.checkpoint(), roundTrip(hub).checkpoint());
    }

    @Test void partialAcknowledgementIsAtomicAndCanResumeThenRefillAllFreedCapacity() {
        ProtocolMailboxHub hub = fullHub();
        AgentId recipient = id(100);
        List<ProtocolMessage> messages = hub.pendingMessages(recipient);
        List<ProtocolMessage> half = IntStream.range(0, messages.size()).filter(i -> i % 2 == 0)
                .mapToObj(messages::get).toList();
        var before = hub.checkpoint();
        ProtocolMessage unknown = new ProtocolMessage(0, hub.tick(), hub.tick() + 20, A, recipient, PROTOCOL, "unknown");
        List<ProtocolMessage> invalid = new ArrayList<>(half);
        invalid.add(unknown);
        assertThrows(IllegalArgumentException.class, () -> hub.acknowledgePersisted(recipient, invalid));
        assertThrows(IllegalArgumentException.class, () -> hub.acknowledgePersisted(recipient, List.of(messages.getFirst(), messages.getFirst())));
        assertEquals(before, hub.checkpoint());
        hub.acknowledgePersisted(recipient, half);
        assertEquals(messages.stream().filter(message -> !half.contains(message)).toList(), hub.pendingMessages(recipient));
        ProtocolMailboxHub restored = roundTrip(hub);
        for (int i = 0; i < half.size(); i++) {
            assertEquals(hub.send(A, recipient, PROTOCOL, "refill-" + i, 20),
                    restored.send(A, recipient, PROTOCOL, "refill-" + i, 20));
        }
        assertEquals(ProtocolMailboxHub.MAX_PENDING_TOTAL, hub.checkpoint().pendingMessages().size());
        assertEquals(hub.checkpoint(), restored.checkpoint());
        hub.advance();
        assertEquals("MAILBOX_FULL", hub.send(A, recipient, PROTOCOL, "overfill", 20).reason());
    }

    @Test void completeAcknowledgementRemovesTheMailboxAndAllowsAnIdleRecipientToRetire() {
        ProtocolMailboxHub hub = fullHub();
        AgentId recipient = id(100);
        hub.acknowledgePersisted(recipient, hub.pendingMessages(recipient));
        assertFalse(hub.pendingRecipients().contains(recipient));
        assertTrue(hub.retireIfIdle(recipient));
        assertEquals(ProtocolMailboxHub.MAX_PENDING_TOTAL - ProtocolMailboxHub.MAX_PENDING_PER_AGENT,
                roundTrip(hub).checkpoint().pendingMessages().size());
    }

    @Test void drainPreservesSenderOrderAndReleasesEveryMailboxSlot() {
        ProtocolMailboxHub hub = fullHub();
        for (int mailbox = 0; mailbox < 32; mailbox++) {
            AgentId recipient = id(100 + mailbox);
            var messages = hub.pendingMessages(recipient);
            var deliveries = hub.drain(recipient);
            assertEquals(messages.stream().sorted(ORDER).toList(), deliveries.stream().map(ProtocolDelivery::message).toList());
            assertTrue(deliveries.stream().allMatch(delivery -> delivery.status() == ProtocolDelivery.Status.DELIVERED));
            assertTrue(hub.drain(recipient).isEmpty());
            assertFalse(hub.pendingRecipients().contains(recipient));
        }
        assertTrue(hub.checkpoint().pendingMessages().isEmpty());
        assertEquals(ProtocolDelivery.Status.QUEUED, hub.send(A, B, PROTOCOL, "after drain", 20).status());
        assertEquals(hub.checkpoint(), roundTrip(hub).checkpoint());
    }

    @Test void mixedExpiryKeepsSurvivorsOrderedAndResetsSenderBudgetsAcrossRecovery() {
        ProtocolMailboxHub hub = new ProtocolMailboxHub();
        for (AgentId agent : List.of(A, B, id(100), id(101), id(102))) hub.register(agent, Set.of(PROTOCOL));
        for (int i = 0; i < 64; i++) hub.send(i % 2 == 0 ? B : A, id(100 + i % 3), PROTOCOL, "message-" + i, i % 3 == 2 ? 2 : 1);
        var before = hub.checkpoint();
        ProtocolMailboxHub restored = roundTrip(hub);
        var expired = hub.advance();
        assertEquals(restored.advance(), expired);
        assertEquals(before.pendingMessages().stream().filter(message -> message.expiresAt() == 1).toList(),
                expired.stream().map(ProtocolDelivery::message).toList());
        assertTrue(expired.stream().allMatch(delivery -> delivery.status() == ProtocolDelivery.Status.EXPIRED));
        assertEquals(Set.of(id(102)), hub.pendingRecipients());
        assertEquals(before.pendingMessages().stream().filter(message -> message.expiresAt() == 2).toList(), hub.pendingMessages(id(102)));
        assertEquals(0, hub.checkpoint().sendsThisStep());
        assertTrue(hub.checkpoint().nextSequenceBySender().isEmpty());
        assertTrue(hub.retireIfIdle(id(100)));
        hub.acknowledgePersisted(id(102), hub.pendingMessages(id(102)).subList(0, 3));
        var survivors = hub.checkpoint().pendingMessages();
        assertEquals(survivors, hub.advance().stream().map(ProtocolDelivery::message).toList());
        assertTrue(hub.pendingRecipients().isEmpty());
        assertEquals(hub.checkpoint(), roundTrip(hub).checkpoint());
    }

    @Test void alternatingExpiryInTheSameMailboxPreservesLiveMessagesAfterRefill() {
        ProtocolMailboxHub hub = new ProtocolMailboxHub();
        AgentId recipient = id(100);
        for (AgentId agent : List.of(A, B, recipient)) hub.register(agent, Set.of(PROTOCOL));
        for (int i = 0; i < 64; i++) hub.send(A, recipient, PROTOCOL, "first-" + i, i % 2 == 0 ? 1 : 3);
        var first = hub.pendingMessages(recipient);
        assertEquals(first.stream().filter(message -> message.expiresAt() == 1).toList(),
                hub.advance().stream().map(ProtocolDelivery::message).toList());
        for (int i = 0; i < 64; i++) hub.send(B, recipient, PROTOCOL, "second-" + i, 3);
        var before = hub.checkpoint();
        assertTrue(hub.advance().isEmpty());
        assertEquals(before.pendingMessages(), hub.checkpoint().pendingMessages());
        var restored = roundTrip(hub);
        var expired = hub.advance();
        assertEquals(restored.advance(), expired);
        assertEquals(first.stream().filter(message -> message.expiresAt() == 3).toList(),
                expired.stream().map(ProtocolDelivery::message).toList());
        assertEquals(64, hub.pendingMessages(recipient).size());
        assertTrue(hub.pendingMessages(recipient).stream().allMatch(message -> message.sender().equals(B)));
        assertEquals(hub.checkpoint(), restored.checkpoint());
        assertEquals(64, hub.advance().size());
        assertTrue(hub.pendingRecipients().isEmpty());
        assertTrue(hub.retireIfIdle(recipient));
    }

    private static ProtocolMailboxHub fullHub() {
        Set<AgentId> agents = new HashSet<>(Set.of(A, B));
        for (int i = 0; i < 32; i++) agents.add(id(100 + i));
        ProtocolMailboxHub hub = new ProtocolMailboxHub(agents,
                agents.stream().collect(Collectors.toMap(agent -> agent, ignored -> Set.of(PROTOCOL))));
        for (int i = 0; i < ProtocolMailboxHub.MAX_PENDING_TOTAL; i++) {
            if (i > 0 && i % 64 == 0) hub.advance();
            hub.send(i % 2 == 0 ? B : A, id(100 + i / 128), PROTOCOL, "message-" + i, 1000);
        }
        hub.advance();
        return hub;
    }

    private static ProtocolMailboxHub roundTrip(ProtocolMailboxHub hub) {
        return ProtocolMailboxHub.restore(ProtocolMailboxCheckpointCodec.decode(ProtocolMailboxCheckpointCodec.encode(hub.checkpoint())));
    }

    private static AgentId id(long value) { return new AgentId(new UUID(0, value)); }
}
