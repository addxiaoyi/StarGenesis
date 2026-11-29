package dev.stargenesis.paper;

import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RelayPacketAuthenticationTest {
    private static final long NOW = 1_800_000_000_000L;
    private static final UUID ID = new UUID(0, 1), ACTOR = new UUID(0, 2), RECIPIENT = new UUID(0, 3);

    @Test void allPeersDirectionsAndRoutingVersionsMatchTheOriginalAuthenticatedDecoders() {
        for (int count : new int[] {1, 8, 32}) {
            var settings = settings(count, false);
            for (String peer : settings.trustedServers()) {
                for (Sample sample : samples(settings, peer)) {
                    Object decoded = reference(sample, settings, sample.bytes);
                    assertEquals(decoded, selected(sample, settings, sample.bytes), sample.name);
                }
            }
        }
    }

    @Test void everyChangedByteAndEveryTruncationHasTheSameAcceptanceAsFullPeerSearch() {
        var settings = settings(2, false);
        for (Sample sample : samples(settings, "peer_0")) {
            for (int index = 0; index < sample.bytes.length; index++) {
                byte[] changed = sample.bytes.clone(); changed[index] ^= 1;
                equivalentRejection(sample, settings, changed);
                equivalentRejection(sample, settings, Arrays.copyOf(sample.bytes, index));
            }
            equivalentRejection(sample, settings, null);
            equivalentRejection(sample, settings, new byte[8193]);
            equivalentRejection(sample, settings, Arrays.copyOf(sample.bytes, sample.bytes.length + 1));
        }
    }

    @Test void signedMalformedHeadersCannotBypassTheCompleteDecoder() throws Exception {
        var settings = settings(2, false); byte[] secret = settings.secretFor("peer_0");
        for (Sample sample : samples(settings, "peer_0")) {
            for (int version : new int[] {-1, 0, 5, Integer.MAX_VALUE}) {
                byte[] changed = sample.bytes.clone(); ByteBuffer.wrap(changed).putInt(4, version);
                equivalentRejection(sample, settings, signed(changed, secret));
            }
            byte[] magic = sample.bytes.clone(); magic[0] ^= 1;
            equivalentRejection(sample, settings, signed(magic, secret));
            int prefixBytes = sample.kind == Kind.ACK ? 1 : 2;
            int sourceOffset = sample.headerOffset();
            int sourceLength = prefixBytes == 1 ? Byte.toUnsignedInt(sample.bytes[sourceOffset])
                    : Short.toUnsignedInt(ByteBuffer.wrap(sample.bytes).getShort(sourceOffset));
            for (int offset : new int[] {sourceOffset, sourceOffset + prefixBytes + sourceLength}) {
                for (int length : new int[] {0, 33, 255, 65535}) {
                    byte[] changed = sample.bytes.clone();
                    if (prefixBytes == 1) changed[offset] = (byte) length;
                    else ByteBuffer.wrap(changed).putShort(offset, (short) length);
                    equivalentRejection(sample, settings, signed(changed, secret));
                }
                for (byte first : new byte[] {(byte) 0x80, (byte) 0xff, 'P'}) {
                    byte[] changed = sample.bytes.clone(); changed[offset + prefixBytes] = first;
                    equivalentRejection(sample, settings, signed(changed, secret));
                }
            }
            if (sample.kind == Kind.FACTORY || sample.kind == Kind.ARENA) {
                byte[] kind = sample.bytes.clone(); kind[8] = (byte) 255;
                equivalentRejection(sample, settings, signed(kind, secret));
                if (sample.kind == Kind.ARENA && ByteBuffer.wrap(sample.bytes).getInt(4) == 4) {
                    byte[] routing = sample.bytes.clone(); routing[9] = 4;
                    equivalentRejection(sample, settings, signed(routing, secret));
                }
            }
        }
    }

    @Test void aClaimedPeerNeverBorrowsAnotherPeersKeyAndSharedKeysStillRequireTheExactRoute() throws Exception {
        for (boolean shared : new boolean[] {false, true}) {
            var settings = settings(2, shared);
            for (Sample sample : samples(settings, "peer_1")) {
                byte[] wrongKey = signed(sample.bytes, settings.secretFor("peer_0"));
                if (shared) assertEquals(reference(sample, settings, wrongKey), selected(sample, settings, wrongKey));
                else equivalentRejection(sample, settings, wrongKey);
                var missing = new ProtocolRelaySettings(true, "local", Map.of("peer_0", settings.secretFor("peer_0")));
                equivalentRejection(sample, missing, sample.bytes);
                var wrongLocal = new ProtocolRelaySettings(true, "other", settings.peerSecrets());
                equivalentRejection(sample, wrongLocal, sample.bytes);
            }
        }
    }

    @Test void protocolDeadlineAndAcknowledgementWindowsAreStillChecked() {
        var settings = settings(1, false); byte[] secret = settings.secretFor("peer_0");
        var packet = protocol("peer_0", "local"); byte[] encoded = ProtocolRelayPacketCodec.encode(packet, secret);
        assertEquals(packet, RelayPacketAuthentication.protocolIncoming(encoded, settings, NOW + 119_999));
        assertThrows(IllegalArgumentException.class, () -> RelayPacketAuthentication.protocolIncoming(encoded, settings, NOW + 120_000));
        assertThrows(IllegalArgumentException.class, () -> RelayPacketAuthentication.protocolIncoming(encoded, settings, NOW - 30_001));
        var acknowledgement = new ProtocolRelayAcknowledgement("peer_0", "local", ID,
                ProtocolRelayPacketCodec.requestDigest(packet), true, NOW);
        byte[] ack = ProtocolRelayAcknowledgementCodec.encode(acknowledgement, secret);
        assertEquals(acknowledgement, RelayPacketAuthentication.acknowledgement(ack, settings, NOW + 150_000));
        assertThrows(IllegalArgumentException.class, () -> RelayPacketAuthentication.acknowledgement(ack, settings, NOW + 150_001));
    }

    @Test void maximumServerIdsAndPayloadsRemainAccepted() {
        String local = "l".repeat(32), peer = "p".repeat(32);
        var settings = new ProtocolRelaySettings(true, local, Map.of(peer, new byte[128]));
        var packet = new ProtocolRelayPacket(peer, local, ID, ACTOR, "Player", RECIPIENT,
                "genesis:protocol", "🚀".repeat(1024), NOW, NOW + 120_000);
        assertEquals(packet, RelayPacketAuthentication.protocolIncoming(
                ProtocolRelayPacketCodec.encode(packet, new byte[128]), settings, NOW));
        var request = FactoryRelayPacket.request(peer, local, ID, ACTOR, List.of("status"));
        var response = FactoryRelayPacket.response(FactoryRelayPacket.request(local, peer, ID, ACTOR, List.of("status")),
                "a".repeat(FactoryRelayPacket.MAX_RESPONSE_BYTES));
        assertEquals(request, RelayPacketAuthentication.factoryIncoming(FactoryRelayPacketCodec.encode(request, new byte[128]), settings));
        assertEquals(response, RelayPacketAuthentication.factoryIncoming(FactoryRelayPacketCodec.encode(response, new byte[128]), settings));
    }

    @Test void shortestAndLongestRoutesWorkInBothDirectionsWithEveryRoutingFormat() {
        for (int localLength : new int[] {1, 32}) {
            for (int peerLength = 1; peerLength <= 32; peerLength++) {
                String local = "l".repeat(localLength), peer = "p".repeat(peerLength);
                var settings = new ProtocolRelaySettings(true, local, Map.of(peer, new byte[32]));
                for (Sample sample : samples(settings, peer))
                    assertEquals(reference(sample, settings, sample.bytes), selected(sample, settings, sample.bytes), sample.name);
            }
        }
    }

    private static ProtocolRelaySettings settings(int count, boolean shared) {
        Map<String, byte[]> peers = new LinkedHashMap<>();
        for (int index = 0; index < count; index++) {
            byte[] secret = new byte[32]; Arrays.fill(secret, (byte) (shared ? 1 : index + 1));
            peers.put("peer_" + index, secret);
        }
        return new ProtocolRelaySettings(true, "local", peers);
    }

    private static List<Sample> samples(ProtocolRelaySettings settings, String peer) {
        List<Sample> result = new ArrayList<>(); byte[] secret = settings.secretFor(peer);
        for (boolean outgoing : new boolean[] {false, true}) {
            String source = outgoing ? settings.serverId() : peer, target = outgoing ? peer : settings.serverId();
            var protocol = protocol(source, target);
            result.add(new Sample("protocol/" + outgoing, Kind.PROTOCOL, outgoing, ProtocolRelayPacketCodec.encode(protocol, secret)));
            if (!outgoing) result.add(new Sample("ack", Kind.ACK, false, ProtocolRelayAcknowledgementCodec.encode(
                    new ProtocolRelayAcknowledgement(source, target, ID, ProtocolRelayPacketCodec.requestDigest(protocol), true, NOW), secret)));
            var request = FactoryRelayPacket.request(source, target, ID, ACTOR, List.of("status"));
            result.add(new Sample("factory-request/" + outgoing, Kind.FACTORY, outgoing, FactoryRelayPacketCodec.encode(request, secret)));
            var reverse = FactoryRelayPacket.request(target, source, ID, ACTOR, List.of("status"));
            result.add(new Sample("factory-bound/" + outgoing, Kind.FACTORY, outgoing,
                    FactoryRelayPacketCodec.encode(FactoryRelayPacket.response(reverse, "response"), secret)));
            result.add(new Sample("factory-legacy/" + outgoing, Kind.FACTORY, outgoing,
                    FactoryRelayPacketCodec.encode(FactoryRelayPacket.response(source, target, ID, ACTOR, "legacy"), secret)));
            for (int route = 1; route <= 3; route++) {
                var arena = arena(source, target, route);
                result.add(new Sample("arena-request/" + route + "/" + outgoing, Kind.ARENA, outgoing, ArenaRelayPacketCodec.encode(arena, secret)));
                result.add(new Sample("arena-bound/" + route + "/" + outgoing, Kind.ARENA, outgoing,
                        ArenaRelayPacketCodec.encode(ArenaRelayPacket.response(arena(target, source, route), "response"), secret)));
                var notice = new ArenaRelayPacket(ArenaRelayPacket.Kind.NOTICE, source, target, ID, ACTOR,
                        List.of(), "notice", NOW, NOW + ArenaRelayPacket.MAX_LIFETIME_MILLIS);
                notice = route == 3 ? notice.inCluster("cluster") : route == 2 ? notice.coordinatedBy(source) : notice;
                result.add(new Sample("arena-notice/" + route + "/" + outgoing, Kind.ARENA, outgoing, ArenaRelayPacketCodec.encode(notice, secret)));
                var legacy = ArenaRelayPacket.response(source, target, ID, ACTOR, "legacy", NOW,
                        NOW + ArenaRelayPacket.MAX_LIFETIME_MILLIS);
                legacy = route == 3 ? legacy.inCluster("cluster") : route == 2 ? legacy.coordinatedBy(source) : legacy;
                result.add(new Sample("arena-legacy/" + route + "/" + outgoing, Kind.ARENA, outgoing, ArenaRelayPacketCodec.encode(legacy, secret)));
            }
        }
        return result;
    }

    private static ProtocolRelayPacket protocol(String source, String target) {
        return new ProtocolRelayPacket(source, target, ID, ACTOR, "Player", RECIPIENT,
                "genesis:protocol", "8:sequence=1:7", NOW, NOW + 120_000);
    }

    private static ArenaRelayPacket arena(String source, String target, int route) {
        var packet = ArenaRelayPacket.request(source, target, ID, ACTOR, List.of("list"), NOW,
                NOW + ArenaRelayPacket.MAX_LIFETIME_MILLIS);
        return route == 3 ? packet.inCluster("cluster") : route == 2 ? packet.coordinatedBy(target) : packet;
    }

    private static Object selected(Sample sample, ProtocolRelaySettings settings, byte[] bytes) {
        return switch (sample.kind) {
            case PROTOCOL -> sample.outgoing ? RelayPacketAuthentication.protocolOutgoing(bytes, settings, NOW)
                    : RelayPacketAuthentication.protocolIncoming(bytes, settings, NOW);
            case ACK -> RelayPacketAuthentication.acknowledgement(bytes, settings, NOW);
            case FACTORY -> sample.outgoing ? RelayPacketAuthentication.factoryOutgoing(bytes, settings)
                    : RelayPacketAuthentication.factoryIncoming(bytes, settings);
            case ARENA -> sample.outgoing ? RelayPacketAuthentication.arenaOutgoing(bytes, settings)
                    : RelayPacketAuthentication.arenaIncoming(bytes, settings);
        };
    }

    private static Object reference(Sample sample, ProtocolRelaySettings settings, byte[] bytes) {
        for (String peer : settings.trustedServers()) {
            String target = sample.outgoing ? peer : settings.serverId();
            Set<String> sources = Set.of(sample.outgoing ? settings.serverId() : peer);
            try {
                return switch (sample.kind) {
                    case PROTOCOL -> ProtocolRelayPacketCodec.decode(bytes, settings.secretFor(peer), target, sources, NOW);
                    case ACK -> ProtocolRelayAcknowledgementCodec.decode(bytes, settings.secretFor(peer), target, sources, NOW);
                    case FACTORY -> FactoryRelayPacketCodec.decode(bytes, settings.secretFor(peer), target, sources);
                    case ARENA -> ArenaRelayPacketCodec.decode(bytes, settings.secretFor(peer), target, sources);
                };
            } catch (IllegalArgumentException rejected) { }
        }
        throw new IllegalArgumentException("No configured peer authenticated packet");
    }

    private static void equivalentRejection(Sample sample, ProtocolRelaySettings settings, byte[] bytes) {
        assertThrows(IllegalArgumentException.class, () -> reference(sample, settings, bytes), sample.name);
        assertThrows(IllegalArgumentException.class, () -> selected(sample, settings, bytes), sample.name);
    }

    private static byte[] signed(byte[] bytes, byte[] secret) throws Exception {
        byte[] result = bytes.clone(); Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256")); mac.update(result, 0, result.length - 32);
        System.arraycopy(mac.doFinal(), 0, result, result.length - 32, 32); return result;
    }

    private enum Kind { PROTOCOL, ACK, FACTORY, ARENA }
    private record Sample(String name, Kind kind, boolean outgoing, byte[] bytes) {
        int headerOffset() { return kind == Kind.PROTOCOL || kind == Kind.ACK ? 8
                : kind == Kind.ARENA && ByteBuffer.wrap(bytes).getInt(4) == 4 ? 10 : 9; }
    }
}
