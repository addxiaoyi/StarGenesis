package dev.stargenesis.paper;

import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.sim.ProtocolMessage;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

record ProtocolInboxCheckpoint(UUID ownerId, List<ProtocolInboxEntry> entries, Map<UUID, ProtocolRelayReceipt> relayReceipts) {
    static final int MAX_MESSAGES = 128;
    static final int MAX_RELAY_RECEIPTS = 1700;

    ProtocolInboxCheckpoint {
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(entries, "entries");
        Objects.requireNonNull(relayReceipts, "relayReceipts");
        if (entries.size() > MAX_MESSAGES) throw new IllegalArgumentException("Protocol inbox is full");
        List<ProtocolInboxEntry> copiedEntries = new ArrayList<>(entries);
        Set<MessageIdentity> identities = new HashSet<>();
        for (ProtocolInboxEntry entry : copiedEntries) {
            Objects.requireNonNull(entry, "entry");
            if (!entry.message().recipient().value().equals(ownerId))
                throw new IllegalArgumentException("Protocol inbox contains a message for another player");
            if (!identities.add(MessageIdentity.of(entry)))
                throw new IllegalArgumentException("Protocol inbox contains a duplicate message");
        }
        entries = List.copyOf(copiedEntries);
        if (relayReceipts.size() > MAX_RELAY_RECEIPTS
                || relayReceipts.entrySet().stream().anyMatch(receipt -> receipt.getKey() == null
                || receipt.getValue() == null))
            throw new IllegalArgumentException("Invalid protocol relay receipt history");
        relayReceipts = Map.copyOf(relayReceipts);
    }

    ProtocolInboxCheckpoint(UUID ownerId, List<ProtocolInboxEntry> entries) {
        this(ownerId, entries, Map.of());
    }

    static ProtocolInboxCheckpoint empty(UUID ownerId) {
        return new ProtocolInboxCheckpoint(ownerId, List.of());
    }

    ProtocolInboxCheckpoint append(List<ProtocolInboxEntry> incoming) {
        Objects.requireNonNull(incoming, "incoming");
        if (incoming.isEmpty()) return this;
        List<ProtocolInboxEntry> updated = null;
        Set<MessageIdentity> identities = new HashSet<>();
        entries.forEach(entry -> identities.add(MessageIdentity.of(entry)));
        for (ProtocolInboxEntry entry : incoming) {
            Objects.requireNonNull(entry, "entry");
            if (!entry.message().recipient().value().equals(ownerId))
                throw new IllegalArgumentException("Protocol inbox contains a message for another player");
            if (identities.add(MessageIdentity.of(entry))) {
                if (updated == null) updated = new ArrayList<>(entries);
                updated.add(entry);
            }
        }
        return updated == null ? this : new ProtocolInboxCheckpoint(ownerId, updated, relayReceipts);
    }

    ProtocolInboxCheckpoint appendRelay(ProtocolRelayPacket packet, long nowMillis) {
        Objects.requireNonNull(packet, "packet");
        if (!packet.recipientId().equals(ownerId))
            throw new IllegalArgumentException("Protocol inbox contains a message for another player");
        long expiresAtMillis = packet.expiresAtMillis();
        // A peer clock may be ahead within the authenticated packet's allowed skew.
        // Keep the original expiry: the packet's own lifetime is still at most 120 seconds.
        if (nowMillis < 0 || expiresAtMillis <= nowMillis || expiresAtMillis - nowMillis
                > ProtocolRelayPacketCodec.MAX_LIFETIME_MILLIS + ProtocolRelayPacketCodec.MAX_CLOCK_SKEW_MILLIS)
            throw new IllegalArgumentException("Protocol relay message has expired");
        var digest = ProtocolRelayPacketCodec.requestDigest(packet);
        var existing = relayReceipts.get(packet.messageId());
        if (existing != null && existing.expiresAtMillis() > nowMillis) {
            if (existing.requestDigest() == null)
                throw new IllegalStateException("Legacy protocol relay receipt cannot verify the original request");
            if (!existing.requestDigest().equals(digest))
                throw new IllegalArgumentException("Protocol relay message ID belongs to a different request");
            return this;
        }
        Map<UUID, ProtocolRelayReceipt> receipts = new java.util.HashMap<>(relayReceipts);
        receipts.entrySet().removeIf(receipt -> receipt.getValue().expiresAtMillis() <= nowMillis);
        if (receipts.size() >= MAX_RELAY_RECEIPTS)
            throw new IllegalStateException("Protocol relay receipt history is full");
        var incoming = new ProtocolInboxEntry(new ProtocolMessage(packet.messageId().getLeastSignificantBits() & Long.MAX_VALUE,
                packet.createdAtMillis(), expiresAtMillis, new AgentId(packet.senderId()), new AgentId(ownerId),
                packet.protocolId(), packet.payload()), packet.senderName(), packet.messageId());
        MessageIdentity incomingIdentity = MessageIdentity.of(incoming);
        boolean present = false;
        for (ProtocolInboxEntry entry : entries) {
            if (!MessageIdentity.of(entry).equals(incomingIdentity)) continue;
            if (!entry.equals(incoming))
                throw new IllegalArgumentException("Protocol inbox contains a different message with the same identity");
            present = true;
        }
        List<ProtocolInboxEntry> updated = new ArrayList<>(entries);
        if (!present) updated.add(incoming);
        if (updated.size() > MAX_MESSAGES) throw new IllegalArgumentException("Protocol inbox is full");
        receipts.put(packet.messageId(), new ProtocolRelayReceipt(expiresAtMillis, digest));
        return new ProtocolInboxCheckpoint(ownerId, updated, receipts);
    }

    ProtocolInboxCheckpoint remove(ProtocolInboxEntry selected) {
        Objects.requireNonNull(selected, "selected");
        MessageIdentity selectedIdentity = MessageIdentity.of(selected);
        List<ProtocolInboxEntry> updated = entries.stream()
                .filter(entry -> !MessageIdentity.of(entry).equals(selectedIdentity))
                .toList();
        return updated.size() == entries.size() ? this : new ProtocolInboxCheckpoint(ownerId, updated, relayReceipts);
    }

    ProtocolInboxCheckpoint clearMessages() {
        return entries.isEmpty() ? this : new ProtocolInboxCheckpoint(ownerId, List.of(), relayReceipts);
    }

    private record MessageIdentity(UUID sessionId, AgentId sender, long sentAt, long sequence) {
        private static MessageIdentity of(ProtocolInboxEntry entry) {
            ProtocolMessage message = entry.message();
            return new MessageIdentity(entry.sessionId(), message.sender(), message.sentAt(), message.sequence());
        }
    }
}
