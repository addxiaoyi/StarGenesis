package dev.stargenesis.paper;

import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.sim.ProtocolMessage;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class ProtocolIdentifierContractTest {
    private static final UUID SENDER = new UUID(0, 1), RECIPIENT = new UUID(0, 2), MESSAGE = new UUID(0, 3);
    private static final byte[] KEY = new byte[32];
    private static final Pattern SERVER = Pattern.compile("[a-z0-9][a-z0-9_-]{0,31}");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");

    @Test void serverIdsMatchTheOriginalGrammarForEveryUtf16UnitAndLengthBoundary() {
        assertFalse(ProtocolRelayPacket.validServerId(null));
        for (int unit = 0; unit <= Character.MAX_VALUE; unit++) {
            char value = (char) unit;
            for (String id : List.of(value + "", value + "a", "a" + value, "a" + value + "b"))
                assertEquals(SERVER.matcher(id).matches(), ProtocolRelayPacket.validServerId(id), id);
        }
        for (int length = 0; length < 35; length++)
            for (String id : List.of("a".repeat(length), "0".repeat(length), "a" + "_".repeat(length), "0" + "-".repeat(length)))
                assertEquals(SERVER.matcher(id).matches(), ProtocolRelayPacket.validServerId(id), id);
    }

    @Test void senderNamesMatchTheOriginalGrammarForEveryUtf16UnitAndLengthBoundary() {
        assertFalse(ProtocolRelayPacket.validSenderName(null));
        for (int unit = 0; unit <= Character.MAX_VALUE; unit++) {
            char value = (char) unit;
            for (String name : List.of(value + "", value + "A", "A" + value, "A" + value + "_"))
                assertEquals(NAME.matcher(name).matches(), ProtocolRelayPacket.validSenderName(name), name);
        }
        for (int length = 0; length < 19; length++)
            for (String name : List.of("A".repeat(length), "0".repeat(length), "_".repeat(length)))
                assertEquals(NAME.matcher(name).matches(), ProtocolRelayPacket.validSenderName(name), name);
    }

    @Test void acceptedBoundaryIdsSurviveChipRelayInboxAndReceiptRecovery() {
        for (String id : List.of("a".repeat(31) + ":" + "b".repeat(95),
                "a".repeat(32) + ":" + "b".repeat(94), "a:b../")) {
            var chips = ProtocolChipState.empty(SENDER).unlock(id).equip(id);
            byte[] chipBytes = ProtocolChipStateCodec.encode(chips);
            assertEquals(chips, ProtocolChipStateCodec.decode(chipBytes, SENDER));
            var packet = packet(id, "_Player0123456789");
            byte[] wire = ProtocolRelayPacketCodec.encode(packet, KEY);
            var received = ProtocolRelayPacketCodec.decode(wire, KEY, "hub_b", Set.of("hub_a"), 50);
            assertEquals(packet, received);
            assertArrayEquals(wire, ProtocolRelayPacketCodec.encode(received, KEY));
            var inbox = ProtocolInboxCheckpoint.empty(RECIPIENT).appendRelay(received, 50);
            byte[] saved = ProtocolInboxCheckpointCodec.encode(inbox);
            var restored = ProtocolInboxCheckpointCodec.decode(saved, RECIPIENT);
            assertEquals(inbox, restored);
            assertArrayEquals(saved, ProtocolInboxCheckpointCodec.encode(restored));
            assertSame(restored, restored.appendRelay(received, 60));
            var cleared = ProtocolInboxCheckpointCodec.decode(ProtocolInboxCheckpointCodec.encode(restored.clearMessages()), RECIPIENT);
            assertSame(cleared, cleared.appendRelay(received, 60));
        }
    }

    @Test void unencodableIdsAreRejectedBeforeChipOrRelayStateExists() {
        var chips = ProtocolChipState.empty(SENDER).unlock("genesis:protocol").equip("genesis:protocol");
        byte[] before = ProtocolChipStateCodec.encode(chips);
        for (String id : List.of("a".repeat(32) + ":" + "b".repeat(95), "a:" + "b".repeat(96), "A:b", "a:b\ud800")) {
            assertThrows(IllegalArgumentException.class, () -> chips.unlock(id));
            assertThrows(IllegalArgumentException.class, () -> new ProtocolChipState(SENDER, Set.of(id), id));
            assertThrows(IllegalArgumentException.class, () -> packet(id, "Sender"));
            assertArrayEquals(before, ProtocolChipStateCodec.encode(chips));
        }
    }

    @Test void inboxAndRelayApplyIdenticalSenderNameBoundaries() {
        var message = new ProtocolMessage(0, 0, 10, new AgentId(SENDER), new AgentId(RECIPIENT), "a:b", "payload");
        for (String name : new String[] {null, "", "_", "A", "0123456789_AbcdeF", "A".repeat(17), "-name", "name\n", "界", "\ud800"}) {
            boolean valid = name != null && NAME.matcher(name).matches();
            if (valid) {
                assertEquals(name, new ProtocolInboxEntry(message, name, MESSAGE).senderName());
                assertEquals(name, packet("a:b", name).senderName());
            } else {
                assertThrows(IllegalArgumentException.class, () -> new ProtocolInboxEntry(message, name, MESSAGE));
                assertThrows(IllegalArgumentException.class, () -> packet("a:b", name));
            }
        }
    }

    private static ProtocolRelayPacket packet(String protocol, String senderName) {
        return new ProtocolRelayPacket("hub_a", "hub_b", MESSAGE, SENDER, senderName, RECIPIENT, protocol, "payload", 1, 100);
    }
}
