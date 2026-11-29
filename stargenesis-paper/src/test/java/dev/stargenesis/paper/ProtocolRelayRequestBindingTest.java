package dev.stargenesis.paper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ProtocolRelayRequestBindingTest {
    private static final byte[] SECRET = new byte[32];
    private static final long NOW = 1_000;
    private static final ProtocolRelayPacket PACKET = new ProtocolRelayPacket("source", "target", new UUID(0, 1),
            new UUID(0, 2), "Sender", new UUID(0, 3), "genesis:protocol", "8:sequence=1:7", NOW, NOW + 60_000);

    @ParameterizedTest
    @ValueSource(strings = {"source", "target", "id", "sender", "name", "recipient", "protocol", "payload", "created", "expires"})
    void everyRequestFieldIsBound(String field) {
        assertNotEquals(ProtocolRelayPacketCodec.requestDigest(PACKET), ProtocolRelayPacketCodec.requestDigest(changed(PACKET, field)));
    }

    @Test void digestIsExactlyTheCanonicalPacketBodySha256AndDoesNotDependOnSecret() throws Exception {
        byte[] signed = ProtocolRelayPacketCodec.encode(PACKET, SECRET);
        var bytes = new ByteArrayOutputStream();
        ProtocolRelayPacketCodec.requestDigest(PACKET).write(new DataOutputStream(bytes));
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(Arrays.copyOf(signed, signed.length - 32)), bytes.toByteArray());
        byte[] nextSecret = new byte[32]; Arrays.fill(nextSecret, (byte) 9);
        byte[] rotated = ProtocolRelayPacketCodec.encode(PACKET, nextSecret);
        assertFalse(Arrays.equals(signed, rotated));
        assertArrayEquals(Arrays.copyOf(signed, signed.length - 32), Arrays.copyOf(rotated, rotated.length - 32));
        var decoded = ProtocolRelayPacketCodec.decode(rotated, nextSecret, "target", Set.of("source"), NOW);
        assertEquals(ProtocolRelayPacketCodec.requestDigest(PACKET), ProtocolRelayPacketCodec.requestDigest(decoded));
    }

    @Test void requestDigestRoundTripsWithBothAcknowledgementResultsAndIsAuthenticated() {
        for (boolean accepted : new boolean[] {true, false}) {
            var ack = new ProtocolRelayAcknowledgement("target", "source", PACKET.messageId(),
                    ProtocolRelayPacketCodec.requestDigest(PACKET), accepted, NOW);
            byte[] encoded = ProtocolRelayAcknowledgementCodec.encode(ack, SECRET);
            assertEquals(ack, ProtocolRelayAcknowledgementCodec.decode(encoded, SECRET, "source", Set.of("target"), NOW));
            encoded[8 + 1 + 6 + 1 + 6 + 16] ^= 1;
            assertThrows(IllegalArgumentException.class,
                    () -> ProtocolRelayAcknowledgementCodec.decode(encoded, SECRET, "source", Set.of("target"), NOW));
        }
    }

    @Test void authenticatedLegacyAckAndMalformedBindingNeverBecomeTerminalResults() throws Exception {
        var ack = new ProtocolRelayAcknowledgement("target", "source", PACKET.messageId(),
                ProtocolRelayPacketCodec.requestDigest(PACKET), true, NOW);
        byte[] signed = ProtocolRelayAcknowledgementCodec.encode(ack, SECRET);
        byte[] body = Arrays.copyOf(signed, signed.length - 32);
        int digestOffset = 8 + 1 + 6 + 1 + 6 + 16;
        byte[] legacy = new byte[body.length - 32];
        System.arraycopy(body, 0, legacy, 0, digestOffset);
        System.arraycopy(body, digestOffset + 32, legacy, digestOffset, 9);
        ByteBuffer.wrap(legacy).putInt(4, 1);
        byte[] badFlag = body.clone(); badFlag[digestOffset + 32] = 2;
        for (byte[] invalid : new byte[][] {legacy, Arrays.copyOf(body, digestOffset + 31), badFlag, Arrays.copyOf(body, body.length + 1)}) {
            byte[] encoded = sign(invalid);
            assertThrows(IllegalArgumentException.class,
                    () -> ProtocolRelayAcknowledgementCodec.decode(encoded, SECRET, "source", Set.of("target"), NOW));
        }
    }

    private static byte[] sign(byte[] body) throws Exception {
        var mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(SECRET, "HmacSHA256"));
        byte[] signed = Arrays.copyOf(body, body.length + 32);
        System.arraycopy(mac.doFinal(body), 0, signed, body.length, 32);
        return signed;
    }

    static ProtocolRelayPacket changed(ProtocolRelayPacket p, String field) {
        return new ProtocolRelayPacket(field.equals("source") ? "other_source" : p.sourceServer(),
                field.equals("target") ? "other_target" : p.targetServer(),
                field.equals("id") ? new UUID(1, 10) : p.messageId(),
                field.equals("sender") ? new UUID(1, 20) : p.senderId(),
                field.equals("name") ? "ChangedSender" : p.senderName(),
                field.equals("recipient") ? new UUID(1, 30) : p.recipientId(),
                field.equals("protocol") ? "other:protocol" : p.protocolId(),
                field.equals("payload") ? "8:sequence=1:8" : p.payload(),
                p.createdAtMillis() + (field.equals("created") ? 1 : 0),
                p.expiresAtMillis() - (field.equals("expires") ? 1 : 0));
    }
}
