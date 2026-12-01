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
        if (entries.isEmpty() || entries.size() > ProtocolMailboxHub.MAX_PENDING_PER_AGENT)
            throw new IllegalArgumentException("Invalid local delivery batch");
        List<ProtocolMessage> messages = entries.stream().map(entry -> {
            ProtocolMessage message = entry.message();
            if (!message.recipient().equals(recipient))
                throw new IllegalArgumentException("Invalid local delivery batch");
            return message;
        }).toList();
        tick.set(currentTick);
        Batch batch = new Batch(entries, messages, tick);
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
        long now = hub.tick();
        List<ProtocolMessage> pending = persisted.stream().filter(message -> message.expiresAt() > now).toList();
        if (!pending.isEmpty()) hub.acknowledgePersisted(recipient, pending);
        if (persisted.size() == batch.messages.size()) return new Completion(persisted, List.of());
        Set<ProtocolMessage> saved = Set.copyOf(persisted);
        List<Expiry> expired = new ArrayList<>();
        for (ProtocolMessage message : batch.messages) {
            if (message.expiresAt() <= now && !saved.contains(message)) expired.add(expiry(message));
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

        private Batch(List<ProtocolInboxEntry> entries, List<ProtocolMessage> messages, AtomicLong tick) {
            this.entries = List.copyOf(entries);
            this.messages = messages;
            this.tick = tick;
        }

        /** Called after the authoritative read, immediately before constructing the new inbox. */
        synchronized List<ProtocolInboxEntry> admit() {
            if (finished) return List.of();
            if (claimed) throw new IllegalStateException("Delivery batch was already admitted");
            claimed = true;
            long now = tick.get();
            List<ProtocolInboxEntry> live = null;
            List<ProtocolMessage> liveMessages = null;
            for (int index = 0; index < entries.size(); index++) {
                ProtocolMessage message = messages.get(index);
                if (message.expiresAt() > now) {
                    if (live != null) {
                        live.add(entries.get(index));
                        liveMessages.add(message);
                    }
                } else if (live == null) {
                    live = new ArrayList<>(entries.subList(0, index));
                    liveMessages = new ArrayList<>(messages.subList(0, index));
                }
            }
            if (live == null) {
                admitted = messages;
                return entries;
            }
            List<ProtocolInboxEntry> result = List.copyOf(live);
            List<ProtocolMessage> admittedMessages = List.copyOf(liveMessages);
            admitted = admittedMessages;
            return result;
        }

        private synchronized List<ProtocolMessage> finish() { finished = true; return admitted; }
    }
}
