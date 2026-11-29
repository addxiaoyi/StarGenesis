package dev.stargenesis.paper;

import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.sim.ProtocolMessage;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ProtocolRelayTimeWindowTest {
    private static final UUID SENDER = new UUID(0, 1), OWNER = new UUID(0, 2), ID = new UUID(0, 3);
    private static final long NOW = 1_800_000_000_000L;
    private static final byte[] SECRET = new byte[32];

    @Test void authenticatedFuturePacketsPersistAndReplayWithoutChangingTheirOriginalExpiry() {
        for (long offset : List.of(-119_999L, -30_001L, -30_000L, -1L, 0L, 1L, 29_999L, 30_000L)) {
            var packet = packet(offset);
            var decoded = ProtocolRelayPacketCodec.decode(ProtocolRelayPacketCodec.encode(packet, SECRET),
                    SECRET, "target", Set.of("source"), NOW);
            var entry = entry(decoded);
            var checkpoint = ProtocolInboxCheckpoint.empty(OWNER).appendRelay(decoded, NOW);
            var restored = ProtocolInboxCheckpointCodec.decode(ProtocolInboxCheckpointCodec.encode(checkpoint), OWNER);
            assertEquals(checkpoint, restored);
            assertEquals(List.of(entry), restored.entries());
            assertEquals(packet.expiresAtMillis(), restored.relayReceipts().get(ID).expiresAtMillis());
            var cleared = restored.clearMessages();
            assertSame(cleared, cleared.appendRelay(decoded, NOW));
            assertSame(cleared, cleared.appendRelay(decoded, packet.expiresAtMillis() - 1));
            assertThrows(IllegalArgumentException.class,
                    () -> cleared.appendRelay(decoded, packet.expiresAtMillis()));
            assertTrue(cleared.entries().isEmpty());
            assertEquals(packet.expiresAtMillis(), cleared.relayReceipts().get(ID).expiresAtMillis());
        }
    }

    @Test void authenticationStillRejectsExpiredPacketsAndClockSkewBeyondThirtySeconds() {
        for (long offset : List.of(-120_001L, -120_000L, 30_001L)) {
            byte[] signed = ProtocolRelayPacketCodec.encode(packet(offset), SECRET);
            assertThrows(IllegalArgumentException.class,
                    () -> ProtocolRelayPacketCodec.decode(signed, SECRET, "target", Set.of("source"), NOW));
        }
        assertThrows(IllegalArgumentException.class, () -> new ProtocolRelayPacket("source", "target", ID,
                SENDER, "Sender", OWNER, "genesis:protocol", "8:sequence=1:7", NOW, NOW + 120_001));
    }

    @Test void remainingReceiptWindowIsBoundedAndCannotOverflow() {
        var empty = ProtocolInboxCheckpoint.empty(OWNER);
        for (long[] window : List.of(new long[] {NOW, NOW}, new long[] {NOW - 1, NOW},
                new long[] {NOW + 150_001, NOW}, new long[] {Long.MAX_VALUE, NOW},
                new long[] {NOW, -1}, new long[] {Long.MAX_VALUE, Long.MIN_VALUE})) {
            var packet = new ProtocolRelayPacket("source", "target", ID, SENDER, "Sender", OWNER,
                    "genesis:protocol", "8:sequence=1:7", window[0] - 120_000, window[0]);
            assertThrows(IllegalArgumentException.class, () -> empty.appendRelay(packet, window[1]));
            assertTrue(empty.entries().isEmpty());
            assertTrue(empty.relayReceipts().isEmpty());
        }
        var packet = new ProtocolRelayPacket("source", "target", ID, SENDER, "Sender", OWNER,
                "genesis:protocol", "8:sequence=1:7", Long.MAX_VALUE - 120_000, Long.MAX_VALUE);
        var nearMaximum = empty.appendRelay(packet, Long.MAX_VALUE - 150_000);
        assertEquals(Long.MAX_VALUE, nearMaximum.relayReceipts().get(ID).expiresAtMillis());
    }

    private static ProtocolRelayPacket packet(long offset) {
        return new ProtocolRelayPacket("source", "target", ID, SENDER, "Sender", OWNER,
                "genesis:protocol", "8:sequence=1:7", NOW + offset, NOW + offset + 120_000);
    }

    private static ProtocolInboxEntry entry(ProtocolRelayPacket packet) {
        return new ProtocolInboxEntry(new ProtocolMessage(3, packet.createdAtMillis(), packet.expiresAtMillis(),
                new AgentId(SENDER), new AgentId(OWNER), packet.protocolId(), packet.payload()), packet.senderName(), ID);
    }
}
