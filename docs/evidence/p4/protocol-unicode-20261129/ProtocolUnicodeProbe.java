package dev.stargenesis.paper;

import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.sim.*;
import java.util.*;

/** Reproduces whether one accepted Java payload changes across each existing UTF-8 wire format. */
public final class ProtocolUnicodeProbe {
    public static void main(String[] arguments) {
        UUID sender = new UUID(0, 1), recipient = new UUID(0, 2);
        for (String payload : List.of("a\ud800b", "a\udc00b", "a\udc00\ud800b", "a🚀界é\n\tb")) {
            String identity = units(payload);
            try {
                var hub = new ProtocolMailboxHub(Set.of(new AgentId(sender), new AgentId(recipient)));
                hub.register(new AgentId(sender), Set.of("genesis:protocol"));
                hub.register(new AgentId(recipient), Set.of("genesis:protocol"));
                ProtocolMessage message = hub.send(new AgentId(sender), new AgentId(recipient), "genesis:protocol", payload, 10).message();
                String restored = ProtocolMailboxCheckpointCodec.decode(ProtocolMailboxCheckpointCodec.encode(hub.checkpoint()))
                        .pendingMessages().getFirst().payload();
                var inbox = ProtocolInboxCheckpoint.empty(recipient).append(List.of(new ProtocolInboxEntry(message, "sender", new UUID(0, 3))));
                String received = ProtocolInboxCheckpointCodec.decode(ProtocolInboxCheckpointCodec.encode(inbox), recipient)
                        .entries().getFirst().message().payload();
                System.out.println("message " + identity + " accepted; mailbox=" + units(restored) + "; inbox=" + units(received)
                        + "; lossless=" + (payload.equals(restored) && payload.equals(received)));
            } catch (IllegalArgumentException rejected) { System.out.println("message " + identity + " rejected: " + rejected.getMessage()); }
            try {
                var packet = new ProtocolRelayPacket("a", "b", new UUID(0, 3), sender, "sender", recipient,
                        "genesis:protocol", payload, 1_000, 11_000);
                var restored = ProtocolRelayPacketCodec.decode(ProtocolRelayPacketCodec.encode(packet, new byte[32]),
                        new byte[32], "b", Set.of("a"), 1_000);
                System.out.println("relay " + identity + " accepted; restored=" + units(restored.payload()) + "; lossless=" + packet.equals(restored));
            } catch (IllegalArgumentException rejected) { System.out.println("relay " + identity + " rejected: " + rejected.getMessage()); }
        }
    }

    private static String units(String value) {
        return value.chars().mapToObj(c -> String.format("%04x", c)).collect(java.util.stream.Collectors.joining(" "));
    }
}
