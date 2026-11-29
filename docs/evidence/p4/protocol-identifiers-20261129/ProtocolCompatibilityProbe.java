package dev.stargenesis.paper;

import dev.stargenesis.api.design.*;
import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.design.*;
import dev.stargenesis.sim.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Same baseline-compiled class verifies canonical bytes across candidate JDKs. */
public final class ProtocolCompatibilityProbe {
    private static final UUID A = new UUID(0, 1), B = new UUID(0, 2), ID = new UUID(0, 3);
    private static final AgentId SENDER = new AgentId(A), RECIPIENT = new AgentId(B);
    private static final byte[] KEY = new byte[32];
    public static void main(String[] args) throws Exception {
        Path directory = Path.of(args[0]); Files.createDirectories(directory);
        var ids = new ArrayList<String>(List.of("a:b", "a:0", "a:b../", "a:b//c", "a:b.", "a_:b-/c", "genesis:protocol"));
        for (int namespace : new int[] {1, 2, 30, 31, 32})
            for (int path : new int[] {1, 2, 93, 94, 95}) {
                String id = "a".repeat(namespace) + ":" + "b".repeat(path);
                if (id.length() <= 127) ids.add(id);
            }
        int index = 0;
        for (String id : ids) {
            Path sample = directory.resolve(String.format(Locale.ROOT, "%03d", index++)); Files.createDirectories(sample);
            Files.writeString(sample.resolve("id.txt"), id, StandardCharsets.US_ASCII);
            var chip = ProtocolChipState.empty(A).unlock(id).equip(id);
            byte[] chipBytes = ProtocolChipStateCodec.encode(chip);
            require(chip.equals(ProtocolChipStateCodec.decode(chipBytes, A)));
            Files.write(sample.resolve("chip.bin"), chipBytes);
            var hub = new ProtocolMailboxHub(Set.of(SENDER, RECIPIENT), Map.of(SENDER, Set.of(id), RECIPIENT, Set.of(id)));
            hub.send(SENDER, RECIPIENT, id, "first界🚀", 10);
            hub.send(RECIPIENT, SENDER, id, "reply", 5);
            byte[] mailbox = ProtocolMailboxCheckpointCodec.encode(hub.checkpoint());
            var restored = ProtocolMailboxHub.restore(ProtocolMailboxCheckpointCodec.decode(mailbox));
            require(hub.checkpoint().equals(restored.checkpoint()));
            require(hub.send(SENDER, RECIPIENT, id, "continued", 3).equals(restored.send(SENDER, RECIPIENT, id, "continued", 3)));
            require(hub.drain(RECIPIENT).equals(restored.drain(RECIPIENT)));
            Files.write(sample.resolve("mailbox.bin"), mailbox);
            var packet = new ProtocolRelayPacket("hub_a", "hub_b", ID, A, "_Player012345678", B, id, "first界🚀", 1, 100);
            byte[] wire = ProtocolRelayPacketCodec.encode(packet, KEY);
            require(packet.equals(ProtocolRelayPacketCodec.decode(wire, KEY, "hub_b", Set.of("hub_a"), 50)));
            Files.write(sample.resolve("wire.bin"), wire);
            var inbox = ProtocolInboxCheckpoint.empty(B).appendRelay(packet, 50);
            byte[] inboxBytes = ProtocolInboxCheckpointCodec.encode(inbox);
            var recovered = ProtocolInboxCheckpointCodec.decode(inboxBytes, B);
            require(inbox.equals(recovered)); require(recovered == recovered.appendRelay(packet, 60));
            Files.write(sample.resolve("inbox.bin"), inboxBytes);
            var cleared = ProtocolInboxCheckpointCodec.decode(ProtocolInboxCheckpointCodec.encode(recovered.clearMessages()), B);
            require(cleared == cleared.appendRelay(packet, 60));
            Files.write(sample.resolve("cleared.bin"), ProtocolInboxCheckpointCodec.encode(cleared));
            var ack = new ProtocolRelayAcknowledgement("hub_b", "hub_a", ID, ProtocolRelayPacketCodec.requestDigest(packet), true, 50);
            byte[] acknowledgement = ProtocolRelayAcknowledgementCodec.encode(ack, KEY);
            require(ack.equals(ProtocolRelayAcknowledgementCodec.decode(acknowledgement, KEY, "hub_a", Set.of("hub_b"), 50)));
            Files.write(sample.resolve("ack.bin"), acknowledgement);
            if (!id.contains("..") && !id.endsWith("/")) {
                var protocol = new Protocol(new DesignMetadata(new DesignId(id), 1, "1.0.0", A, "probe", List.of(),
                        "0".repeat(64), new DesignPermissions(true, true, Set.of())),
                        List.of(new Protocol.Field("value", Protocol.FieldType.INTEGER, true)), 128);
                var codec = new DesignCodec(); String sealed = codec.writeEdited(protocol, A);
                require(sealed.equals(codec.write(codec.load(sealed))));
                Files.writeString(sample.resolve("definition.json"), sealed, StandardCharsets.UTF_8);
            }
        }
        System.out.printf("{\"cases\":%d,\"java\":\"%s\"}%n", ids.size(), System.getProperty("java.version"));
    }
    private static void require(boolean condition) { if (!condition) throw new AssertionError("Contract failed"); }
}
