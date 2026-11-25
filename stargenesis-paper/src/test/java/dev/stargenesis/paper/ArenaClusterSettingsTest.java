package dev.stargenesis.paper;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ArenaClusterSettingsTest {
    @Test
    void testTransportCannotReachRemoteDnsOrCarryCredentialsOrPaths() {
        for (String uri : List.of("http://localhost:2379", "http://10.0.0.1:2379", "https://127.0.0.1:2379",
                "http://u:p@127.0.0.1:2379", "http://127.0.0.1:2379/", "http://127.0.0.1:2379?q=a",
                "http://127.0.0.1:2379#x", "http://127.0.0.1", "http://127.0.0.1:65536"))
            assertThrows(IllegalArgumentException.class, () -> settings(uri));
        assertDoesNotThrow(() -> settings("http://127.0.0.1:2379"));
        assertDoesNotThrow(() -> settings("http://[::1]:2379"));
    }

    @Test
    void membershipAndClusterIdentityAreBoundedAndManifestIsDeterministic() {
        var first = settings("http://127.0.0.1:2379");
        var second = new ArenaClusterSettings("hub_b", "test_cluster", "18446744073709551615", first.endpoints(),
                Set.of("hub_b", "hub_a"), null);
        assertEquals(first.manifest(), second.manifest());
        for (String id : List.of("0", "-1", "18446744073709551616", "1.0", "01"))
            assertThrows(IllegalArgumentException.class, () -> new ArenaClusterSettings("hub_a", "test_cluster", id,
                    first.endpoints(), first.members(), null));
        assertThrows(IllegalArgumentException.class, () -> new ArenaClusterSettings("hub_a", "test_cluster", "1",
                first.endpoints(), Set.of("hub_b", "hub_c"), null));
    }

    @Test
    void clusterPacketsBindNetworkAndMembershipWhileRoutingCanChangeOwners() {
        var policy = ArenaNetworkPolicy.clustered(settings("http://127.0.0.1:2379"));
        assertFalse(policy.hostsRooms());
        assertThrows(IllegalStateException.class, policy::requireHosting);
        assertThrows(IllegalStateException.class, () -> policy.requireStoredRoomsAllowed(1));
        policy.updateCluster("hub_a", true);
        var packet = ArenaRelayPacket.request("hub_b", "hub_a", UUID.randomUUID(), UUID.randomUUID(),
                List.of("rooms"), 1_000, 31_000).inCluster("test_cluster");
        byte[] secret = new byte[32];
        byte[] encoded = ArenaRelayPacketCodec.encode(packet, secret);
        assertEquals(3, java.nio.ByteBuffer.wrap(encoded).getInt(4));
        assertEquals(packet, ArenaRelayPacketCodec.decode(encoded, secret, "hub_a", Set.of("hub_b")));
        assertDoesNotThrow(() -> policy.requirePacket(packet));
        assertThrows(IllegalArgumentException.class, () -> policy.requirePacket(packet.coordinatedBy("hub_a")));
        assertThrows(IllegalArgumentException.class, () -> policy.requirePacket(packet.inCluster("other_cluster")));
        assertThrows(IllegalArgumentException.class, () -> packet.retarget("hub_b"));
        policy.updateCluster("hub_b", false);
        assertThrows(IllegalStateException.class, () -> policy.requirePacket(packet));
        assertDoesNotThrow(() -> policy.requireTarget("auto"));
        assertDoesNotThrow(() -> policy.requireTarget("hub_a"));
        assertThrows(IllegalArgumentException.class, () -> policy.requireTarget("outsider"));
        assertEquals("hub_b", policy.currentOwner());
    }

    static ArenaClusterSettings settings(String endpoint) {
        return new ArenaClusterSettings("hub_a", "test_cluster", "18446744073709551615",
                List.of(URI.create(endpoint)), Set.of("hub_a", "hub_b"), null);
    }
}
