package dev.stargenesis.paper;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ArenaNetworkPolicyTest {
    private static final byte[] SECRET = new byte[32];
    private static final ProtocolRelaySettings GATEWAY = new ProtocolRelaySettings(true, "hub_a", Map.of("hub_b", SECRET));

    @Test
    void independentRoomsRemainAvailableWhenNoAuthorityIsConfigured() {
        var independent = ArenaNetworkPolicy.from(false, new ProtocolRelaySettings(false, "disabled", Map.of()), null);
        assertTrue(independent.hostsRooms());
        assertDoesNotThrow(() -> independent.requireStoredRoomsAllowed(5));
        assertDoesNotThrow(() -> independent.requireTarget("any_peer"));
        assertDoesNotThrow(() -> independent.requirePacket(request()));
        assertThrows(IllegalArgumentException.class, () -> independent.requirePacket(request().coordinatedBy("hub_b")));
    }

    @Test
    void authorityRequiresExplicitRelayAndTrustedServerConfiguration() {
        for (Object invalid : List.of(7, true, " ", "hub_b/other", "unknown_peer"))
            assertThrows(IllegalArgumentException.class, () -> ArenaNetworkPolicy.from(true, GATEWAY, invalid));
        assertThrows(IllegalArgumentException.class, () -> ArenaNetworkPolicy.from(false, GATEWAY, "hub_b"));
        assertThrows(IllegalArgumentException.class, () -> ArenaNetworkPolicy.from(true,
                new ProtocolRelaySettings(false, "disabled", Map.of()), "hub_b"));
    }

    @Test
    void onlyTheAuthorityCanHostAndRestoreRooms() {
        var gateway = ArenaNetworkPolicy.from(true, GATEWAY, "hub_b");
        assertFalse(gateway.hostsRooms());
        assertThrows(IllegalStateException.class, gateway::requireHosting);
        assertDoesNotThrow(() -> gateway.requireStoredRoomsAllowed(0));
        assertThrows(IllegalStateException.class, () -> gateway.requireStoredRoomsAllowed(1));
        assertDoesNotThrow(() -> gateway.requireTarget("hub_b"));
        assertThrows(IllegalArgumentException.class, () -> gateway.requireTarget("hub_c"));
        var authority = ArenaNetworkPolicy.from(true,
                new ProtocolRelaySettings(true, "hub_b", Map.of("hub_a", SECRET)), "hub_b");
        assertTrue(authority.hostsRooms());
        assertDoesNotThrow(() -> authority.requireStoredRoomsAllowed(256));
        assertDoesNotThrow(() -> authority.requirePacket(request().coordinatedBy("hub_b")));
        assertThrows(IllegalArgumentException.class, () -> authority.requirePacket(request()));
    }

    @Test
    void authorityAssertionIsAuthenticatedAndConstrainsEveryPacketKind() {
        ArenaRelayPacket request = request().coordinatedBy("hub_b");
        byte[] encoded = ArenaRelayPacketCodec.encode(request, SECRET);
        assertEquals(2, ByteBuffer.wrap(encoded).getInt(4));
        assertEquals(request, ArenaRelayPacketCodec.decode(encoded, SECRET, "hub_b", Set.of("hub_a")));
        assertNotEquals(ArenaRelayPacketCodec.fingerprint(request()), ArenaRelayPacketCodec.fingerprint(request));
        byte[] changed = encoded.clone(); changed[27] ^= 1; // Authenticated authority ID, not its MAC.
        assertThrows(IllegalArgumentException.class,
                () -> ArenaRelayPacketCodec.decode(changed, SECRET, "hub_b", Set.of("hub_a")));
        assertThrows(IllegalArgumentException.class, () -> request.coordinatedBy("hub_c"));
        for (var kind : List.of(ArenaRelayPacket.Kind.RESPONSE, ArenaRelayPacket.Kind.NOTICE)) {
            var reply = new ArenaRelayPacket(kind, "hub_b", "hub_a", request.requestId(), request.actorId(),
                    List.of(), "结果", 1_000, 31_000).coordinatedBy("hub_b");
            assertEquals(reply, ArenaRelayPacketCodec.decode(ArenaRelayPacketCodec.encode(reply, SECRET),
                    SECRET, "hub_a", Set.of("hub_b")));
            assertDoesNotThrow(() -> new ArenaNetworkPolicy("hub_a", "hub_b").requirePacket(reply));
            assertThrows(IllegalArgumentException.class, () -> new ArenaNetworkPolicy("hub_a", "hub_c").requirePacket(reply));
            assertThrows(IllegalArgumentException.class, () -> reply.coordinatedBy("hub_a"));
        }
    }

    @Test
    void legacyPacketsArePreservedButCannotEnterACoordinatedNetwork() {
        byte[] encoded = ArenaRelayPacketCodec.encode(request(), SECRET);
        // Independent struct/HMAC encoding of the original v1 format, fixed before adding coordination.
        byte[] legacy = java.util.Base64.getDecoder().decode("U0dBQwAAAAEAAAVodWJfYQAFaHViX2IAAAAAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAAAAAAAAgAAAAAAAAPoAAAAAAAAeRgBAAVyb29tc+v8EKzW6epVK0GaOry0tBSlZdVI6e3340Cc7ug82I0k");
        assertArrayEquals(legacy, encoded);
        assertEquals(1, ByteBuffer.wrap(encoded).getInt(4));
        ArenaRelayPacket decoded = ArenaRelayPacketCodec.decode(encoded, SECRET, "hub_b", Set.of("hub_a"));
        assertEquals("", decoded.authorityServer());
        assertArrayEquals(encoded, ArenaRelayPacketCodec.encode(decoded, SECRET));
        assertThrows(IllegalArgumentException.class,
                () -> new ArenaNetworkPolicy("hub_b", "hub_b").requirePacket(decoded));
        assertThrows(IllegalStateException.class,
                () -> new ArenaNetworkPolicy("hub_a", "hub_b").requirePacket(request().coordinatedBy("hub_b")));
    }

    private static ArenaRelayPacket request() {
        return ArenaRelayPacket.request("hub_a", "hub_b", UUID.fromString("00000000-0000-0000-0000-000000000001"),
                UUID.fromString("00000000-0000-0000-0000-000000000002"), List.of("rooms"), 1_000, 31_000);
    }
}
