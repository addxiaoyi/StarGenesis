package dev.stargenesis.sim;

import dev.stargenesis.api.sim.AgentId;
import java.util.Objects;

/** Immutable public envelope for one bounded, simulation-only protocol message. */
public record ProtocolMessage(long sequence, long sentAt, long expiresAt, AgentId sender,
                              AgentId recipient, String protocolId, String payload) {
    public ProtocolMessage {
        if (sequence < 0 || sentAt < 0 || expiresAt <= sentAt)
            throw new IllegalArgumentException("Invalid protocol message lifetime");
        Objects.requireNonNull(sender, "sender");
        Objects.requireNonNull(recipient, "recipient");
        if (sender.equals(recipient)) throw new IllegalArgumentException("Cannot message yourself");
        if (protocolId == null || !protocolId.matches("[a-z][a-z0-9_-]{0,31}:[a-z0-9][a-z0-9_./-]{0,94}"))
            throw new IllegalArgumentException("Invalid protocol identifier");
        if (!isValidPayload(payload))
            throw new IllegalArgumentException("Invalid protocol payload");
    }

    /** Shared local/relay contract: nonblank, lossless UTF-8 within the message budget; only tab/newline C0 controls. */
    public static boolean isValidPayload(String payload) {
        // Every UTF-16 code unit needs at least one UTF-8 byte. Bound work before scanning or encoding.
        if (payload == null || payload.length() > ProtocolMailboxHub.MAX_MESSAGE_BYTES || payload.isBlank()) return false;
        int bytes = 0;
        for (int index = 0; index < payload.length(); index++) {
            char unit = payload.charAt(index);
            if (unit < 0x80) {
                if (unit < 32 && unit != '\n' && unit != '\t') return false;
                bytes++;
            } else if (unit < 0x800) bytes += 2;
            else if (Character.isHighSurrogate(unit)) {
                if (++index >= payload.length() || !Character.isLowSurrogate(payload.charAt(index))) return false;
                bytes += 4;
            } else if (Character.isLowSurrogate(unit)) return false;
            else bytes += 3;
            if (bytes > ProtocolMailboxHub.MAX_MESSAGE_BYTES) return false;
        }
        return true;
    }
}
