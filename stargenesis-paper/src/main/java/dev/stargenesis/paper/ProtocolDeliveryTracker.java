package dev.stargenesis.paper;

import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.sim.ProtocolDelivery;
import dev.stargenesis.sim.ProtocolMailboxHub;
import dev.stargenesis.sim.ProtocolMessage;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** Global-owned delivery state. Only a batch's admission boundary is shared with the storage worker. */
final class ProtocolDeliveryTracker {
    private final AtomicLong tick = new AtomicLong();
    private final Map<AgentId, Batch> batches = new HashMap<>();
    private final Set<ProtocolMessage> uncertain = new HashSet<>();

    boolean contains(AgentId recipient) { return batches.containsKey(recipient); }

    Batch begin(AgentId recipient, List<ProtocolInboxEntry> entries, long currentTick) {
        if (batches.containsKey(recipient)) throw new IllegalStateException("Recipient already has a delivery batch");
        if (entries.isEmpty() || entries.size() > ProtocolMailboxHub.MAX_PENDING_PER_AGENT
                || entries.stream().anyMatch(entry -> !entry.message().recipient().equals(recipient)))
            throw new IllegalArgumentException("Invalid local delivery batch");
        tick.set(currentTick);
        Batch batch = new Batch(entries, tick);
        batches.put(recipient, batch);
        return batch;
    }

    List<Expiry> advance(ProtocolMailboxHub hub) {
        // Publish the deadline before removing expired entries. Admission reads this clock once.
        tick.set(Math.addExact(hub.tick(), 1));
        List<Expiry> result = new ArrayList<>();
        for (ProtocolDelivery delivery : hub.advance()) {
            ProtocolMessage message = delivery.message();
            Batch batch = batches.get(message.recipient());
            if (batch == null || !batch.messages.contains(message)) result.add(expiry(message));
        }
        return List.copyOf(result);
    }

    /** A stale completion cannot remove a later batch for the same player. */
    Completion finish(ProtocolMailboxHub hub, AgentId recipient, Batch batch, boolean committed) {
        if (!batches.remove(recipient, batch)) return null;
        List<ProtocolMessage> admitted = batch.finish();
        List<ProtocolMessage> persisted = committed ? admitted : List.of();
        if (committed) uncertain.removeAll(admitted);
        else uncertain.addAll(admitted); // A failed admitted save may have renamed before its barrier failed.
        List<ProtocolMessage> pending = persisted.stream().filter(message -> message.expiresAt() > hub.tick()).toList();
        if (!pending.isEmpty()) hub.acknowledgePersisted(recipient, pending);
        Set<ProtocolMessage> saved = Set.copyOf(persisted);
        List<Expiry> expired = new ArrayList<>();
        for (ProtocolMessage message : batch.messages) {
            if (message.expiresAt() <= hub.tick() && !saved.contains(message)) expired.add(expiry(message));
        }
        return new Completion(persisted, List.copyOf(expired));
    }

    private Expiry expiry(ProtocolMessage message) { return new Expiry(message, uncertain.remove(message)); }

    record Expiry(ProtocolMessage message, boolean uncertain) { }
    record Completion(List<ProtocolMessage> persisted, List<Expiry> expired) { }

    static final class Batch {
        private final List<ProtocolInboxEntry> entries;
        private final List<ProtocolMessage> messages;
        private final AtomicLong tick;
        private List<ProtocolMessage> admitted = List.of();
        private boolean claimed, finished;

        private Batch(List<ProtocolInboxEntry> entries, AtomicLong tick) {
            this.entries = List.copyOf(entries);
            messages = entries.stream().map(ProtocolInboxEntry::message).toList();
            this.tick = tick;
        }

        /** Called after the authoritative read, immediately before constructing the new inbox. */
        synchronized List<ProtocolInboxEntry> admit() {
            if (finished) return List.of();
            if (claimed) throw new IllegalStateException("Delivery batch was already admitted");
            claimed = true;
            long now = tick.get();
            List<ProtocolInboxEntry> live = entries.stream().filter(entry -> entry.message().expiresAt() > now).toList();
            admitted = live.stream().map(ProtocolInboxEntry::message).toList();
            return live;
        }

        private synchronized List<ProtocolMessage> finish() { finished = true; return admitted; }
    }
}
