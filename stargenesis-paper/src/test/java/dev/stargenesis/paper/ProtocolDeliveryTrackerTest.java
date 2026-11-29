package dev.stargenesis.paper;

import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.sim.ProtocolDelivery;
import dev.stargenesis.sim.ProtocolMailboxCheckpointCodec;
import dev.stargenesis.sim.ProtocolMailboxHub;
import dev.stargenesis.sim.ProtocolMessage;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ProtocolDeliveryTrackerTest {
    private static final AgentId SENDER = new AgentId(new UUID(0, 1)), RECIPIENT = new AgentId(new UUID(0, 2));
    private static final UUID SESSION = new UUID(0, 3);
    private static final String PROTOCOL = "genesis:protocol";
    private final ProtocolMailboxHub hub = new ProtocolMailboxHub(Set.of(SENDER, RECIPIENT),
            Map.of(SENDER, Set.of(PROTOCOL), RECIPIENT, Set.of(PROTOCOL)));
    private final ProtocolDeliveryTracker tracker = new ProtocolDeliveryTracker();

    @Test void expiryBeforeAdmissionSkipsMutationAndReportsOnceAfterTheReadSettles() {
        ProtocolMessage message = send("expired", 1);
        var batch = begin();
        assertTrue(tracker.advance(hub).isEmpty()); // Storage has not yet supplied its result.
        assertTrue(batch.admit().isEmpty());
        var result = tracker.finish(hub, RECIPIENT, batch, true);
        assertTrue(result.persisted().isEmpty());
        assertEquals(List.of(new ProtocolDeliveryTracker.Expiry(message, false)), result.expired());
        assertFalse(tracker.contains(RECIPIENT));
        assertNull(tracker.finish(hub, RECIPIENT, batch, true));
        assertTrue(tracker.advance(hub).isEmpty());
        assertValidCheckpoint();
    }

    @Test void anAdmittedCommitSurvivesExpiryWithoutAcknowledgingRemovedQueueEntries() {
        ProtocolMessage message = send("admitted", 1);
        var batch = begin(); assertEquals(List.of(message), messages(batch.admit()));
        assertTrue(tracker.advance(hub).isEmpty());
        assertTrue(hub.pendingMessages(RECIPIENT).isEmpty());
        assertValidCheckpoint(); // Expired in-flight entries never invalidate the deterministic queue format.
        var result = tracker.finish(hub, RECIPIENT, batch, true);
        assertEquals(List.of(message), result.persisted()); assertTrue(result.expired().isEmpty());
        assertTrue(tracker.advance(hub).isEmpty());
    }

    @Test void mixedBatchAcknowledgesOnlyLiveQueueEntriesWithoutRetryingAlreadySavedMessages() {
        ProtocolMessage expired = send("short", 1), live = send("long", 3);
        var batch = begin(); assertEquals(List.of(expired, live), messages(batch.admit()));
        assertTrue(tracker.advance(hub).isEmpty());
        assertEquals(List.of(live), hub.pendingMessages(RECIPIENT));
        var result = tracker.finish(hub, RECIPIENT, batch, true);
        assertEquals(List.of(expired, live), result.persisted()); assertTrue(result.expired().isEmpty());
        assertTrue(hub.pendingMessages(RECIPIENT).isEmpty()); assertValidCheckpoint();
    }

    @Test void aMixedBatchReadPastOneDeadlinePersistsOnlyItsSurvivors() {
        ProtocolMessage expired = send("short", 1), live = send("long", 2);
        var batch = begin(); assertTrue(tracker.advance(hub).isEmpty());
        assertEquals(List.of(live), messages(batch.admit()));
        assertTrue(tracker.advance(hub).isEmpty());
        var result = tracker.finish(hub, RECIPIENT, batch, true);
        assertEquals(List.of(live), result.persisted());
        assertEquals(List.of(new ProtocolDeliveryTracker.Expiry(expired, false)), result.expired());
        assertTrue(hub.pendingRecipients().isEmpty());
    }

    @Test void queuedMessagesOutsideTheActiveBatchStillExpireAndNewMessagesKeepTheirOwnLifetime() {
        ProtocolMessage first = send("first", 3); var batch = begin(); batch.admit();
        ProtocolMessage outside = send("outside", 1);
        assertEquals(List.of(new ProtocolDeliveryTracker.Expiry(outside, false)), tracker.advance(hub));
        ProtocolMessage later = send("later", 4);
        assertEquals(List.of(first), tracker.finish(hub, RECIPIENT, batch, true).persisted());
        assertEquals(List.of(later), hub.pendingMessages(RECIPIENT));
        var next = begin(); assertEquals(List.of(later), messages(next.admit()));
        assertEquals(List.of(later), tracker.finish(hub, RECIPIENT, next, true).persisted());
        assertValidCheckpoint();
    }

    @Test void failedAdmittedSaveReportsUncertaintyAtExpiryIncludingAfterAnUnadmittedRetry() {
        ProtocolMessage message = send("maybe renamed", 2); var batch = begin(); batch.admit();
        var failed = tracker.finish(hub, RECIPIENT, batch, false);
        assertTrue(failed.persisted().isEmpty()); assertTrue(failed.expired().isEmpty());
        var retry = begin(); // The shared storage fence rejects this attempt before admission.
        assertTrue(tracker.advance(hub).isEmpty()); assertTrue(tracker.advance(hub).isEmpty());
        var result = tracker.finish(hub, RECIPIENT, retry, false);
        assertEquals(List.of(new ProtocolDeliveryTracker.Expiry(message, true)), result.expired());
        assertTrue(tracker.advance(hub).isEmpty()); assertValidCheckpoint();
    }

    @Test void uncertainSaveWithoutRetryCannotTurnIntoADefiniteExpiryAndConfirmationClearsUncertainty() {
        ProtocolMessage unknown = send("unknown", 1), confirmed = send("confirmed", 2);
        var batch = begin(); batch.admit(); tracker.finish(hub, RECIPIENT, batch, false);
        assertEquals(List.of(new ProtocolDeliveryTracker.Expiry(unknown, true)), tracker.advance(hub));
        var retry = begin(); retry.admit();
        var result = tracker.finish(hub, RECIPIENT, retry, true);
        assertEquals(List.of(confirmed), result.persisted()); assertTrue(result.expired().isEmpty());
        assertTrue(tracker.advance(hub).isEmpty());
        assertTrue(hub.pendingRecipients().isEmpty());
    }

    @Test void failedAdmittedSavePastItsDeadlineIsUncertainButAnAbandonedUnstartedSaveIsExpired() {
        ProtocolMessage message = send("uncertain", 1); var batch = begin(); batch.admit(); tracker.advance(hub);
        assertEquals(List.of(new ProtocolDeliveryTracker.Expiry(message, true)), tracker.finish(hub, RECIPIENT, batch, false).expired());
        message = send("never started", 1); batch = begin(); tracker.advance(hub);
        assertEquals(List.of(new ProtocolDeliveryTracker.Expiry(message, false)), tracker.finish(hub, RECIPIENT, batch, false).expired());
        assertTrue(batch.admit().isEmpty());
    }

    @Test void staleCompletionCannotReleaseANewBatchAndExpiredBatchesReleaseTheirQueueCapacity() {
        send("original", 1); var old = begin(); tracker.finish(hub, RECIPIENT, old, false);
        var current = begin();
        assertNull(tracker.finish(hub, RECIPIENT, old, true)); assertTrue(tracker.contains(RECIPIENT));
        assertTrue(old.admit().isEmpty());
        tracker.advance(hub); tracker.finish(hub, RECIPIENT, current, false);
        for (int count = 0; count < 128; count++) {
            if (count % 64 == 0) tracker.advance(hub);
            assertEquals(ProtocolDelivery.Status.QUEUED, hub.send(SENDER, RECIPIENT, PROTOCOL, "refill-" + count, 10).status());
        }
        assertEquals(128, hub.pendingMessages(RECIPIENT).size());
        assertValidCheckpoint();
    }

    @Test void workerReadsThePublishedLogicalClockWithoutAccessingTheGlobalOwnedHub() throws Exception {
        send("expired", 1); send("live", 3); var batch = begin(); tracker.advance(hub);
        List<ProtocolInboxEntry> admitted = CompletableFuture.supplyAsync(batch::admit).get(5, TimeUnit.SECONDS);
        assertEquals(List.of("live"), admitted.stream().map(entry -> entry.message().payload()).toList());
        assertThrows(IllegalStateException.class, batch::admit);
        assertEquals(1, tracker.finish(hub, RECIPIENT, batch, true).persisted().size());
        assertFalse(tracker.contains(RECIPIENT));
    }

    private ProtocolMessage send(String payload, long ttl) { return hub.send(SENDER, RECIPIENT, PROTOCOL, payload, ttl).message(); }
    private ProtocolDeliveryTracker.Batch begin() {
        return tracker.begin(RECIPIENT, hub.pendingMessages(RECIPIENT).stream().map(message -> new ProtocolInboxEntry(message, "Sender", SESSION)).toList(), hub.tick());
    }
    private List<ProtocolMessage> messages(List<ProtocolInboxEntry> entries) { return entries.stream().map(ProtocolInboxEntry::message).toList(); }
    private void assertValidCheckpoint() {
        assertEquals(hub.checkpoint(), ProtocolMailboxCheckpointCodec.decode(ProtocolMailboxCheckpointCodec.encode(hub.checkpoint())));
    }
}
