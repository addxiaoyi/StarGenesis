package dev.stargenesis.paper;

import dev.stargenesis.api.design.ProtocolIds;
import dev.stargenesis.sim.ProtocolMailboxHub;
import dev.stargenesis.sim.ProtocolMessage;
import java.util.Objects;
import java.util.UUID;

record ProtocolRelayPacket(String sourceServer, String targetServer, UUID messageId,
                           UUID senderId, String senderName, UUID recipientId,
                           String protocolId, String payload, long createdAtMillis,
                           long expiresAtMillis) {
    static final int MAX_PAYLOAD_BYTES = ProtocolMailboxHub.MAX_MESSAGE_BYTES;

    ProtocolRelayPacket {
        if (!validServerId(sourceServer) || !validServerId(targetServer) || sourceServer.equals(targetServer))
            throw new IllegalArgumentException("Invalid protocol relay server identity");
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(senderId, "senderId");
        Objects.requireNonNull(recipientId, "recipientId");
        if (senderId.equals(recipientId)) throw new IllegalArgumentException("Cannot relay a message to its sender");
        if (!validSenderName(senderName))
            throw new IllegalArgumentException("Invalid protocol relay sender name");
        if (!ProtocolIds.isValid(protocolId))
            throw new IllegalArgumentException("Invalid protocol relay identifier");
        if (!ProtocolMessage.isValidPayload(payload))
            throw new IllegalArgumentException("Invalid protocol relay payload");
        if (createdAtMillis < 0 || expiresAtMillis <= createdAtMillis
                || expiresAtMillis - createdAtMillis > ProtocolRelayPacketCodec.MAX_LIFETIME_MILLIS)
            throw new IllegalArgumentException("Invalid protocol relay lifetime");
    }

    static boolean validServerId(String value) {
        if (value == null || value.isEmpty() || value.length() > 32 || !lowercaseAlphanumeric(value.charAt(0)))
            return false;
        for (int index = 1; index < value.length(); index++) {
            char current = value.charAt(index);
            if (!lowercaseAlphanumeric(current) && current != '_' && current != '-') return false;
        }
        return true;
    }

    static boolean validSenderName(String value) {
        if (value == null || value.isEmpty() || value.length() > 16) return false;
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (!lowercaseAlphanumeric(current) && !(current >= 'A' && current <= 'Z') && current != '_') return false;
        }
        return true;
    }

    private static boolean lowercaseAlphanumeric(char value) {
        return value >= 'a' && value <= 'z' || value >= '0' && value <= '9';
    }
}
