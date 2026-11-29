package dev.stargenesis.paper;
import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.sim.ProtocolMessage;
import java.util.*;
public final class ProtocolClockSkewProbe {
    public static void main(String[] args) {
        long now = 1_800_000_000_000L;
        UUID sender = new UUID(0, 1), owner = new UUID(0, 2), id = new UUID(0, 3);
        for (long offset : new long[] {-120_001, -120_000, -119_999, -30_001, -30_000, -1, 0, 1, 29_999, 30_000, 30_001}) {
            var packet = new ProtocolRelayPacket("a", "b", id, sender, "sender", owner,
                    "genesis:protocol", "8:sequence=1:7", now + offset, now + offset + 120_000);
            boolean decoded = false, committed = false, recovered = false, replayed = false;
            String error = "";
            try {
                var wire = ProtocolRelayPacketCodec.encode(packet, new byte[32]);
                var accepted = ProtocolRelayPacketCodec.decode(wire, new byte[32], "b", Set.of("a"), now);
                decoded = accepted.equals(packet);
                var entry = new ProtocolInboxEntry(new ProtocolMessage(3, packet.createdAtMillis(), packet.expiresAtMillis(),
                        new AgentId(sender), new AgentId(owner), packet.protocolId(), packet.payload()), packet.senderName(), id);
                var inbox = ProtocolInboxCheckpoint.empty(owner).appendRelay(entry, id, packet.expiresAtMillis(), now);
                committed = inbox.entries().size() == 1 && inbox.relayReceipts().get(id) == packet.expiresAtMillis();
                var restored = ProtocolInboxCheckpointCodec.decode(ProtocolInboxCheckpointCodec.encode(inbox), owner);
                recovered = restored.equals(inbox);
                var cleared = restored.clearMessages();
                replayed = cleared.equals(cleared.appendRelay(entry, id, packet.expiresAtMillis(), now));
            } catch (IllegalArgumentException failure) { error = failure.getMessage(); }
            System.out.printf(Locale.ROOT, "{\"offset\":%d,\"decoded\":%s,\"committed\":%s,\"recovered\":%s,\"replayed\":%s,\"error\":\"%s\"}%n",
                    offset, decoded, committed, recovered, replayed, error);
        }
    }
}
