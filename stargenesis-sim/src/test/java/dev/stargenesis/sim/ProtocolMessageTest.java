package dev.stargenesis.sim;

import dev.stargenesis.api.sim.AgentId;
import org.junit.jupiter.api.Test;

import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ProtocolMessageTest {
    private static final AgentId SENDER = new AgentId(new UUID(0, 1));
    private static final AgentId RECIPIENT = new AgentId(new UUID(0, 2));
    private static final String PROTOCOL = "genesis:protocol";

    @Test void invalidIdentifiersCannotChangeRegistrationQueueOrSendBudgets() {
        String tooLong = "a".repeat(32) + ":" + "b".repeat(95);
        var permissions = Map.of(SENDER, Set.of(PROTOCOL), RECIPIENT, Set.of(PROTOCOL));
        var hub = new ProtocolMailboxHub(Set.of(SENDER, RECIPIENT), permissions);
        hub.send(SENDER, RECIPIENT, PROTOCOL, "first", 10);
        var before = hub.checkpoint();
        byte[] encoded = ProtocolMailboxCheckpointCodec.encode(before);
        for (String id : List.of(tooLong, "a:" + "b".repeat(96), "A:b", "a:b\ud800")) {
            for (AgentId agent : List.of(SENDER, new AgentId(new UUID(0, 3))))
                assertThrows(IllegalArgumentException.class, () -> hub.register(agent, Set.of(PROTOCOL, id)));
            assertThrows(IllegalArgumentException.class, () -> hub.send(SENDER, RECIPIENT, id, "payload", 10));
            assertThrows(IllegalArgumentException.class, () -> new ProtocolMailboxHub(Set.of(SENDER), Map.of(SENDER, Set.of(id))));
            assertThrows(IllegalArgumentException.class, () -> new ProtocolMailboxCheckpoint(0, Set.of(SENDER),
                    Map.of(SENDER, Set.of(id)), List.of(), Map.of(), 0));
            assertEquals(before, hub.checkpoint());
            assertArrayEquals(encoded, ProtocolMailboxCheckpointCodec.encode(hub.checkpoint()));
        }
        for (int sequence = 1; sequence < ProtocolMailboxHub.MAX_MESSAGES_PER_STEP; sequence++)
            assertEquals(sequence, hub.send(SENDER, RECIPIENT, PROTOCOL, "valid", 10).message().sequence());
        assertThrows(IllegalStateException.class, () -> hub.send(SENDER, RECIPIENT, PROTOCOL, "full", 10));
    }

    @Test void allUtf16UnitsAgreeWithStrictJdkEncodingAndTheControlCharacterContract() {
        var encoder = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        for (int unit = 0; unit <= Character.MAX_VALUE; unit++) {
            String payload = "a" + (char) unit + "b";
            boolean expected;
            try {
                expected = encoder.encode(CharBuffer.wrap(payload)).remaining() <= ProtocolMailboxHub.MAX_MESSAGE_BYTES
                        && (unit >= 32 || unit == '\n' || unit == '\t');
            } catch (CharacterCodingException malformed) { expected = false; }
            assertEquals(expected, ProtocolMessage.isValidPayload(payload), "UTF-16 unit " + unit);
        }
    }

    @Test void utf8ByteBoundariesAcceptWholeSupplementaryCharactersAndRejectOneExtraByte() {
        for (String symbol : List.of("a", "é", "界", "🚀", "\ud800\udc00", "\udbff\udfff", "aé界🚀")) {
            String body = symbol.repeat(ProtocolMailboxHub.MAX_MESSAGE_BYTES / symbol.getBytes(StandardCharsets.UTF_8).length);
            String atLimit = body + "x".repeat(ProtocolMailboxHub.MAX_MESSAGE_BYTES - body.getBytes(StandardCharsets.UTF_8).length);
            assertEquals(4096, atLimit.getBytes(StandardCharsets.UTF_8).length);
            assertTrue(ProtocolMessage.isValidPayload(atLimit));
            assertEquals(atLimit, message(atLimit).payload());
            assertFalse(ProtocolMessage.isValidPayload(atLimit + "x"));
            assertThrows(IllegalArgumentException.class, () -> message(atLimit + "x"));
        }
        for (String payload : List.of("?", "\ufffd", "\n界\t🚀", "\u007f", "\u0085"))
            assertEquals(payload, message(payload).payload());
    }

    @Test void blankControlAndMalformedUnicodePayloadsAreRejectedAtConstruction() {
        assertFalse(ProtocolMessage.isValidPayload(null));
        assertThrows(IllegalArgumentException.class, () -> message(null));
        for (String payload : List.of("", " \n\t\u2003", "a\rb", "a\u0000b", "\ud800", "\udc00",
                "a\ud800b", "a\udc00b", "\udc00\ud800", "\ud800\ud800\udc00", "\ud800\udc00\udc00",
                "x".repeat(4095) + "\ud800", "x".repeat(4097))) {
            assertFalse(ProtocolMessage.isValidPayload(payload));
            assertEquals("Invalid protocol payload", assertThrows(IllegalArgumentException.class,
                    () -> message(payload)).getMessage());
        }
    }

    @Test void rejectedUnicodeDoesNotChangeTheQueueOrSpendASendSequence() {
        var permissions = Map.of(SENDER, Set.of(PROTOCOL), RECIPIENT, Set.of(PROTOCOL));
        var hub = new ProtocolMailboxHub(Set.of(SENDER, RECIPIENT), permissions);
        hub.send(SENDER, RECIPIENT, PROTOCOL, "first", 10);
        var before = hub.checkpoint();
        byte[] encoded = ProtocolMailboxCheckpointCodec.encode(before);
        for (String payload : List.of("a\ud800b", "a\udc00b", "\udc00\ud800")) {
            assertThrows(IllegalArgumentException.class, () -> hub.send(SENDER, RECIPIENT, PROTOCOL, payload, 10));
            assertEquals(before, hub.checkpoint());
            assertArrayEquals(encoded, ProtocolMailboxCheckpointCodec.encode(hub.checkpoint()));
        }
        for (int sequence = 1; sequence < ProtocolMailboxHub.MAX_MESSAGES_PER_STEP; sequence++)
            assertEquals(sequence, hub.send(SENDER, RECIPIENT, PROTOCOL, "valid🚀", 10).message().sequence());
        assertThrows(IllegalStateException.class, () -> hub.send(SENDER, RECIPIENT, PROTOCOL, "full", 10));
    }

    private static ProtocolMessage message(String payload) {
        return new ProtocolMessage(0, 0, 10, SENDER, RECIPIENT, PROTOCOL, payload);
    }
}
