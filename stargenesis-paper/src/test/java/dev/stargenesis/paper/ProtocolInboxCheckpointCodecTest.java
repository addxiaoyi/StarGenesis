package dev.stargenesis.paper;

import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.sim.ProtocolMessage;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ProtocolInboxCheckpointCodecTest {
    private static final UUID OWNER = new UUID(0, 2);
    private static final UUID SENDER = new UUID(0, 1);

    @Test void unicodePayloadsAndRelayReceiptsSurviveInboxRecoveryExactly() {
        for (String payload : List.of("é界🚀\n\t?\ufffd", "🚀".repeat(1024), "界".repeat(1365) + "x")) {
            var checkpoint = ProtocolInboxCheckpoint.empty(OWNER).appendRelay(packet(new UUID(0, 20), payload, 10_000, 20_000), 10_000);
            byte[] encoded = ProtocolInboxCheckpointCodec.encode(checkpoint);
            var decoded = ProtocolInboxCheckpointCodec.decode(encoded, OWNER);
            assertEquals(checkpoint, decoded);
            assertArrayEquals(encoded, ProtocolInboxCheckpointCodec.encode(decoded));
            assertEquals(payload, decoded.entries().getFirst().message().payload());
        }
    }

    @Test void inboxRoundTripIsBoundToItsOwnerAndPreservesReceivedMessages() {
        ProtocolInboxCheckpoint checkpoint = ProtocolInboxCheckpoint.empty(OWNER)
                .append(List.of(entry(0, "one"), entry(1, "two")));
        byte[] encoded = ProtocolInboxCheckpointCodec.encode(checkpoint);
        assertEquals(checkpoint, ProtocolInboxCheckpointCodec.decode(encoded, OWNER));
        assertThrows(IllegalArgumentException.class, () -> ProtocolInboxCheckpointCodec.decode(encoded, SENDER));
    }

    @Test void inboxAppendIsIdempotentAndRemovalDoesNotDiscardConcurrentMessages() {
        ProtocolInboxEntry first = entry(0, "first");
        ProtocolInboxCheckpoint checkpoint = ProtocolInboxCheckpoint.empty(OWNER).append(List.of(first));
        ProtocolInboxEntry second = entry(1, "second");
        ProtocolInboxCheckpoint updated = checkpoint.append(List.of(first, second));
        assertEquals(List.of(first, second), updated.entries());
        assertEquals(List.of(second), updated.remove(first).entries());
    }

    @Test void messagesFromDifferentServerSessionsDoNotCollideAfterTickAndSequenceReset() {
        ProtocolInboxEntry previousSession = entry(0, "old");
        ProtocolInboxEntry currentSession = new ProtocolInboxEntry(previousSession.message(), "sender", new UUID(0, 11));
        ProtocolInboxCheckpoint checkpoint = ProtocolInboxCheckpoint.empty(OWNER)
                .append(List.of(previousSession, currentSession));
        assertEquals(2, checkpoint.entries().size());
    }

    @Test void relayReceiptAndInboxEntryPersistTogetherAndSuppressReplays() {
        UUID messageId = UUID.fromString("00000000-0000-0000-0000-000000000020");
        long now = 1_800_000_000_000L;
        var packet = packet(messageId, "relay", now, now + 60_000);
        ProtocolInboxCheckpoint checkpoint = ProtocolInboxCheckpoint.empty(OWNER)
                .appendRelay(packet, now);
        ProtocolInboxEntry relayed = checkpoint.entries().getFirst();
        ProtocolInboxCheckpoint restored = ProtocolInboxCheckpointCodec.decode(
                ProtocolInboxCheckpointCodec.encode(checkpoint), OWNER);
        assertEquals(checkpoint, restored);
        assertSame(restored, restored.appendRelay(packet, now));
        assertThrows(IllegalArgumentException.class,
                () -> restored.appendRelay(packet(messageId, "different", now, now + 60_000), now));
        for (ProtocolInboxCheckpoint cleared : List.of(restored.remove(relayed), restored.clearMessages())) {
            ProtocolInboxCheckpoint reopened = ProtocolInboxCheckpointCodec.decode(
                    ProtocolInboxCheckpointCodec.encode(cleared), OWNER);
            assertTrue(reopened.entries().isEmpty());
            assertTrue(reopened.relayReceipts().containsKey(messageId));
            assertSame(reopened, reopened.appendRelay(packet, now));
            assertThrows(IllegalArgumentException.class,
                    () -> reopened.appendRelay(packet(messageId, "different", now, now + 60_000), now));
        }
    }

    @Test void versionOneInboxCheckpointsMigrateWithoutRelayReceipts() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(0x53475049);
            output.writeInt(1);
            output.writeLong(OWNER.getMostSignificantBits());
            output.writeLong(OWNER.getLeastSignificantBits());
            output.writeInt(1);
            ProtocolMessage message = entry(0, "legacy").message();
            output.writeLong(message.sequence());
            output.writeLong(message.sentAt());
            output.writeLong(message.expiresAt());
            output.writeLong(message.sender().value().getMostSignificantBits());
            output.writeLong(message.sender().value().getLeastSignificantBits());
            output.writeLong(message.recipient().value().getMostSignificantBits());
            output.writeLong(message.recipient().value().getLeastSignificantBits());
            writeText(output, message.protocolId());
            writeText(output, message.payload());
            writeText(output, "sender");
            output.writeLong(0);
            output.writeLong(10);
        }
        ProtocolInboxCheckpoint restored = ProtocolInboxCheckpointCodec.decode(bytes.toByteArray(), OWNER);
        assertEquals("legacy", restored.entries().getFirst().message().payload());
        assertTrue(restored.relayReceipts().isEmpty());
        assertEquals(restored, ProtocolInboxCheckpointCodec.decode(
                ProtocolInboxCheckpointCodec.encode(restored), OWNER));
    }

    @Test void inboxCodecRejectsTruncatedTrailingAndOversizedCheckpoints() {
        byte[] encoded = ProtocolInboxCheckpointCodec.encode(
                ProtocolInboxCheckpoint.empty(OWNER).append(List.of(entry(0, "payload"))));
        assertThrows(IllegalArgumentException.class,
                () -> ProtocolInboxCheckpointCodec.decode(java.util.Arrays.copyOf(encoded, encoded.length - 1), OWNER));
        assertThrows(IllegalArgumentException.class,
                () -> ProtocolInboxCheckpointCodec.decode(java.util.Arrays.copyOf(encoded, encoded.length + 1), OWNER));
        assertThrows(IllegalArgumentException.class, () -> ProtocolInboxCheckpointCodec.decode(
                new byte[ProtocolInboxCheckpointCodec.MAX_ENCODED_BYTES + 1], OWNER));
    }

    @Test void versionTwoReceiptSurvivesRewriteWithoutInventingARequestBinding() throws IOException {
        UUID id = new UUID(0, 50);
        var restored = ProtocolInboxCheckpointCodec.decode(versionTwoReceipt(OWNER, id, 20_000), OWNER);
        assertEquals(java.util.Map.of(id, ProtocolRelayReceipt.legacy(20_000)), restored.relayReceipts());
        assertThrows(IllegalStateException.class, () -> restored.appendRelay(packet(id, "old", 10_000, 20_000), 10_000));
        var unrelated = restored.append(List.of(entry(1, "local")));
        var rewritten = ProtocolInboxCheckpointCodec.decode(ProtocolInboxCheckpointCodec.encode(unrelated), OWNER);
        assertEquals(unrelated, rewritten);
        assertNull(rewritten.relayReceipts().get(id).requestDigest());
        // Only ordinary expiry pruning retires this unknown history; unrelated receipt IDs remain deliverable.
        var next = rewritten.appendRelay(packet(new UUID(0, 51), "next", 20_000, 30_000), 20_000);
        assertFalse(next.relayReceipts().containsKey(id));
        assertEquals(2, next.entries().size());
    }

    @Test void receiptBindingRejectsInvalidTagTruncationDuplicateAndNegativeExpiry() throws IOException {
        UUID id = new UUID(0, 50);
        var bound = ProtocolInboxCheckpoint.empty(OWNER).appendRelay(packet(id, "payload", 10_000, 20_000), 10_000).clearMessages();
        byte[] encoded = ProtocolInboxCheckpointCodec.encode(bound);
        byte[] tag = encoded.clone(); tag[56] = 2;
        byte[] expiry = encoded.clone(); java.nio.ByteBuffer.wrap(expiry).putLong(48, -1);
        byte[] duplicate = java.util.Arrays.copyOf(encoded, encoded.length + 57);
        System.arraycopy(encoded, 32, duplicate, encoded.length, 57);
        java.nio.ByteBuffer.wrap(duplicate).putInt(28, 2);
        byte[] tooMany = encoded.clone(); java.nio.ByteBuffer.wrap(tooMany).putInt(28, 1701);
        for (byte[] invalid : List.of(tag, expiry, duplicate, tooMany, java.util.Arrays.copyOf(encoded, encoded.length - 1)))
            assertThrows(IllegalArgumentException.class, () -> ProtocolInboxCheckpointCodec.decode(invalid, OWNER));
        byte[] legacyNegative = versionTwoReceipt(OWNER, id, -1);
        assertThrows(IllegalArgumentException.class, () -> ProtocolInboxCheckpointCodec.decode(legacyNegative, OWNER));
    }

    @Test void maximumMessagesAndBoundReceiptsFitTogetherWithinTheNewBound() {
        var entries = new java.util.ArrayList<ProtocolInboxEntry>();
        for (int index = 0; index < ProtocolInboxCheckpoint.MAX_MESSAGES; index++)
            entries.add(new ProtocolInboxEntry(new ProtocolMessage(index, 0, 10, new AgentId(SENDER), new AgentId(OWNER),
                    "a".repeat(31) + ":" + "b".repeat(95), "x".repeat(4096)), "s".repeat(16), new UUID(0, 10)));
        var receipts = new java.util.HashMap<UUID, ProtocolRelayReceipt>();
        for (int index = 0; index < ProtocolInboxCheckpoint.MAX_RELAY_RECEIPTS; index++) {
            var packet = packet(new UUID(0, index), "payload", 10_000, 20_000);
            receipts.put(packet.messageId(), new ProtocolRelayReceipt(20_000, ProtocolRelayPacketCodec.requestDigest(packet)));
        }
        var checkpoint = new ProtocolInboxCheckpoint(OWNER, entries, receipts);
        byte[] encoded = ProtocolInboxCheckpointCodec.encode(checkpoint);
        assertEquals(650_276, encoded.length);
        assertTrue(encoded.length <= ProtocolInboxCheckpointCodec.MAX_ENCODED_BYTES);
        assertEquals(checkpoint, ProtocolInboxCheckpointCodec.decode(encoded, OWNER));
        assertThrows(IllegalStateException.class,
                () -> checkpoint.clearMessages().appendRelay(packet(new UUID(0, 1700), "full", 10_000, 20_000), 10_000));
        var pruned = checkpoint.clearMessages().appendRelay(packet(new UUID(0, 1700), "next", 20_000, 30_000), 20_000);
        assertEquals(1, pruned.relayReceipts().size());
        assertEquals(1, pruned.entries().size());
    }

    @Test void expiredReceiptCannotHideAConflictingVisibleMessage() {
        UUID id = new UUID(0, 50);
        var original = ProtocolInboxCheckpoint.empty(OWNER).appendRelay(packet(id, "old", 10_000, 20_000), 10_000);
        assertThrows(IllegalArgumentException.class,
                () -> original.appendRelay(packet(id, "changed", 10_000, 30_000), 20_000));
        assertEquals("old", original.entries().getFirst().message().payload());
        assertEquals(20_000, original.relayReceipts().get(id).expiresAtMillis());
    }

    static byte[] versionTwoReceipt(UUID owner, UUID id, long expiry) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            output.writeInt(0x53475049); output.writeInt(2);
            output.writeLong(owner.getMostSignificantBits()); output.writeLong(owner.getLeastSignificantBits());
            output.writeInt(0); output.writeInt(1);
            output.writeLong(id.getMostSignificantBits()); output.writeLong(id.getLeastSignificantBits()); output.writeLong(expiry);
        }
        return bytes.toByteArray();
    }

    private static ProtocolInboxEntry entry(long sequence, String payload) {
        return new ProtocolInboxEntry(new ProtocolMessage(sequence, 0, 10, new AgentId(SENDER),
                new AgentId(OWNER), "genesis:protocol", payload), "sender", new UUID(0, 10));
    }

    private static ProtocolRelayPacket packet(UUID id, String payload, long created, long expires) {
        return new ProtocolRelayPacket("source", "target", id, SENDER, "sender", OWNER,
                "genesis:protocol", payload, created, expires);
    }

    private static void writeText(DataOutputStream output, String value) throws IOException {
        byte[] bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        output.writeInt(bytes.length);
        output.write(bytes);
    }
}
