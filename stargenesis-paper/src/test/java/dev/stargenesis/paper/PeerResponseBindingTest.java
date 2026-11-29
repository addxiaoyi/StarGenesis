package dev.stargenesis.paper;

import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PeerResponseBindingTest {
    private static final byte[] SECRET = new byte[32];
    private static final UUID ID = new UUID(0, 1), ACTOR = new UUID(0, 2);

    @Test
    void responseDigestEqualsIndependentSha256OfOriginalWireRequestInEveryRoutingMode() throws Exception {
        var factory = FactoryRelayPacket.request("a", "b", ID, ACTOR, List.of("status", "中文😀"));
        var response = FactoryRelayPacket.response(factory, "结果😀");
        assertDigest(FactoryRelayPacketCodec.encode(factory, SECRET), response.requestDigest());
        assertEquals(response, FactoryRelayPacketCodec.decode(FactoryRelayPacketCodec.encode(response, SECRET), SECRET, "a", Set.of("b")));
        var arena = ArenaRelayPacket.request("a", "b", ID, ACTOR, List.of("rooms"), 1000, 31000);
        for (var request : List.of(arena, arena.coordinatedBy("b"), arena.inCluster("network"))) {
            var reply = ArenaRelayPacket.response(request, "结果😀");
            byte[] encoded = ArenaRelayPacketCodec.encode(reply, SECRET);
            assertEquals(4, ByteBuffer.wrap(encoded).getInt(4));
            assertDigest(ArenaRelayPacketCodec.encode(request, SECRET), reply.requestDigest());
            assertEquals(reply, ArenaRelayPacketCodec.decode(encoded, SECRET, "a", Set.of("b")));
        }
    }

    @Test
    void authenticatedMalformedResponseVersionsModesAndDigestLengthsAreRejected() throws Exception {
        var factory = FactoryRelayPacket.request("a", "b", ID, ACTOR, List.of("status"));
        byte[] f = FactoryRelayPacketCodec.encode(FactoryRelayPacket.response(factory, "ok"), SECRET);
        byte[] a = ArenaRelayPacketCodec.encode(ArenaRelayPacket.response(
                ArenaRelayPacket.request("a", "b", ID, ACTOR, List.of("rooms"), 1000, 31000), "ok"), SECRET);
        byte[] bad = f.clone(); bad[8] = 0;
        byte[] badFactory = resign(bad);
        assertThrows(IllegalArgumentException.class, () -> FactoryRelayPacketCodec.decode(badFactory, SECRET, "a", Set.of("b")));
        for (int mode : new int[] {0, 4, 255}) {
            bad = a.clone(); bad[9] = (byte) mode;
            byte[] malformed = resign(bad);
            assertThrows(IllegalArgumentException.class, () -> ArenaRelayPacketCodec.decode(malformed, SECRET, "a", Set.of("b")));
        }
        // Digest bytes follow the bounded header; truncated authenticated bodies cannot borrow bytes from the MAC.
        for (int retained : new int[] {16, 31}) {
            byte[] shortFactory = resign(Arrays.copyOf(f, 47 + retained + 32));
            byte[] shortArena = resign(Arrays.copyOf(a, 64 + retained + 32));
            assertThrows(IllegalArgumentException.class, () -> FactoryRelayPacketCodec.decode(shortFactory, SECRET, "a", Set.of("b")));
            assertThrows(IllegalArgumentException.class, () -> ArenaRelayPacketCodec.decode(shortArena, SECRET, "a", Set.of("b")));
        }
    }

    @Test
    void everyUtf16CodeUnitIsEitherLosslessOrRejectedBeforeSigning() {
        var encoder = StandardCharsets.UTF_8.newEncoder();
        for (int value = 0; value <= Character.MAX_VALUE; value++) {
            String text = "x" + (char) value + "y";
            boolean valid = encoder.canEncode(text) && !(value < 32 && value != '\n' && value != '\t');
            if (!valid) {
                assertThrows(IllegalArgumentException.class, () -> FactoryRelayPacket.request("a", "b", ID, ACTOR, List.of(text)));
                assertThrows(IllegalArgumentException.class, () -> ArenaRelayPacket.request("a", "b", ID, ACTOR, List.of(text), 1, 30001));
            } else {
                var factory = FactoryRelayPacket.request("a", "b", ID, ACTOR, List.of(text));
                var arena = ArenaRelayPacket.request("a", "b", ID, ACTOR, List.of(text), 1, 30001);
                assertEquals(factory, FactoryRelayPacketCodec.decode(FactoryRelayPacketCodec.encode(factory, SECRET), SECRET, "b", Set.of("a")));
                assertEquals(arena, ArenaRelayPacketCodec.decode(ArenaRelayPacketCodec.encode(arena, SECRET), SECRET, "b", Set.of("a")));
            }
        }
        for (String invalid : List.of("x\ud800", "\udc00x", "\ud800\ud800", "\udc00\ud800")) {
            assertThrows(IllegalArgumentException.class, () -> FactoryRelayPacket.response("a", "b", ID, ACTOR, invalid));
            assertThrows(IllegalArgumentException.class, () -> ArenaRelayPacket.response("a", "b", ID, ACTOR, invalid, 1, 30001));
        }
    }

    @Test
    void maximumResponseAndSupplementaryCharactersKeepTheirBudgets() {
        String text = "😀".repeat(1024);
        var factory = FactoryRelayPacket.request("a", "b", ID, ACTOR, List.of("status"));
        var arena = ArenaRelayPacket.request("a", "b", ID, ACTOR, List.of("rooms"), 1, 30001);
        var f = FactoryRelayPacket.response(factory, text);
        var a = ArenaRelayPacket.response(arena, text);
        assertEquals(f, FactoryRelayPacketCodec.decode(FactoryRelayPacketCodec.encode(f, SECRET), SECRET, "a", Set.of("b")));
        assertEquals(a, ArenaRelayPacketCodec.decode(ArenaRelayPacketCodec.encode(a, SECRET), SECRET, "a", Set.of("b")));
        assertThrows(IllegalArgumentException.class, () -> FactoryRelayPacket.response(factory, text + "x"));
        assertThrows(IllegalArgumentException.class, () -> ArenaRelayPacket.response(arena, text + "x"));
    }

    private static void assertDigest(byte[] request, ProtocolRelayRequestDigest actual) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(Arrays.copyOf(request, request.length - 32));
        var buffer = ByteBuffer.allocate(32).putLong(actual.first()).putLong(actual.second()).putLong(actual.third()).putLong(actual.fourth());
        assertArrayEquals(hash, buffer.array());
    }

    private static byte[] resign(byte[] encoded) throws Exception {
        byte[] body = Arrays.copyOf(encoded, encoded.length - 32);
        Mac mac = Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(SECRET, "HmacSHA256"));
        byte[] result = Arrays.copyOf(body, body.length + 32);
        System.arraycopy(mac.doFinal(body), 0, result, body.length, 32);
        return result;
    }
}
