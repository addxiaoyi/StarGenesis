package dev.stargenesis.paper;

import dev.stargenesis.sim.ProtocolMessage;

import java.util.Objects;
import java.util.UUID;

record ProtocolInboxEntry(ProtocolMessage message, String senderName, UUID sessionId) {
    ProtocolInboxEntry {
        Objects.requireNonNull(message, "message");
        if (!ProtocolRelayPacket.validSenderName(senderName))
            throw new IllegalArgumentException("Invalid protocol sender name");
        Objects.requireNonNull(sessionId, "sessionId");
    }
}
