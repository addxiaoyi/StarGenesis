package dev.stargenesis.paper;

import java.nio.charset.StandardCharsets;
import java.util.Set;

/** Selects a candidate key only. Authority comes exclusively from the complete authenticated decoder. */
final class RelayPacketAuthentication {
    private RelayPacketAuthentication() { }

    static ProtocolRelayPacket protocolIncoming(byte[] encoded, ProtocolRelaySettings settings, long now) {
        String peer = peer(encoded, settings, Format.PROTOCOL, false);
        return ProtocolRelayPacketCodec.decode(encoded, settings.secretFor(peer), settings.serverId(), Set.of(peer), now);
    }

    static ProtocolRelayPacket protocolOutgoing(byte[] encoded, ProtocolRelaySettings settings, long now) {
        String peer = peer(encoded, settings, Format.PROTOCOL, true);
        return ProtocolRelayPacketCodec.decode(encoded, settings.secretFor(peer), peer, Set.of(settings.serverId()), now);
    }

    static ProtocolRelayAcknowledgement acknowledgement(byte[] encoded, ProtocolRelaySettings settings, long now) {
        String peer = peer(encoded, settings, Format.ACKNOWLEDGEMENT, false);
        return ProtocolRelayAcknowledgementCodec.decode(encoded, settings.secretFor(peer), settings.serverId(), Set.of(peer), now);
    }

    static FactoryRelayPacket factoryIncoming(byte[] encoded, ProtocolRelaySettings settings) {
        String peer = peer(encoded, settings, Format.FACTORY, false);
        return FactoryRelayPacketCodec.decode(encoded, settings.secretFor(peer), settings.serverId(), Set.of(peer));
    }

    static FactoryRelayPacket factoryOutgoing(byte[] encoded, ProtocolRelaySettings settings) {
        String peer = peer(encoded, settings, Format.FACTORY, true);
        return FactoryRelayPacketCodec.decode(encoded, settings.secretFor(peer), peer, Set.of(settings.serverId()));
    }

    static ArenaRelayPacket arenaIncoming(byte[] encoded, ProtocolRelaySettings settings) {
        String peer = peer(encoded, settings, Format.ARENA, false);
        return ArenaRelayPacketCodec.decode(encoded, settings.secretFor(peer), settings.serverId(), Set.of(peer));
    }

    static ArenaRelayPacket arenaOutgoing(byte[] encoded, ProtocolRelaySettings settings) {
        String peer = peer(encoded, settings, Format.ARENA, true);
        return ArenaRelayPacketCodec.decode(encoded, settings.secretFor(peer), peer, Set.of(settings.serverId()));
    }

    private static String peer(byte[] encoded, ProtocolRelaySettings settings, Format format, boolean outgoing) {
        Set<String> peers = settings.trustedServers();
        // With one key there is nothing to select. The full decoder still authenticates both route fields.
        if (peers.size() == 1) return peers.iterator().next();
        if (encoded == null || encoded.length < format.minimum || encoded.length > format.maximum)
            throw new IllegalArgumentException("Relay packet size is outside the allowed range");
        int offset = format.offset;
        // Arena response v4 adds a routing-version byte before the original source/target fields.
        if (format == Format.ARENA && encoded[4] == 0 && encoded[5] == 0 && encoded[6] == 0 && encoded[7] == 4)
            offset++;
        int sourceLength = length(encoded, offset, format.prefixBytes);
        String source = new String(encoded, offset + format.prefixBytes, sourceLength, StandardCharsets.US_ASCII);
        offset += format.prefixBytes + sourceLength;
        int targetLength = length(encoded, offset, format.prefixBytes);
        String target = new String(encoded, offset + format.prefixBytes, targetLength, StandardCharsets.US_ASCII);
        String local = outgoing ? source : target, remote = outgoing ? target : source;
        // Configured server IDs are ASCII. Non-ASCII or malformed claims cannot select another identity.
        if (!local.equals(settings.serverId()) || !peers.contains(remote))
            throw new IllegalArgumentException("Relay route does not match a configured peer and local server");
        return remote;
    }

    private static int length(byte[] encoded, int offset, int prefixBytes) {
        int bodyEnd = encoded.length - 32; // Routing fields must not overlap the HMAC.
        if (offset > bodyEnd - prefixBytes)
            throw new IllegalArgumentException("Truncated relay routing fields");
        int length = Byte.toUnsignedInt(encoded[offset]);
        if (prefixBytes == 2) length = (length << 8) | Byte.toUnsignedInt(encoded[offset + 1]);
        if (length < 1 || length > 32 || length > bodyEnd - offset - prefixBytes)
            throw new IllegalArgumentException("Invalid relay server identity length");
        return length;
    }

    private enum Format {
        PROTOCOL(100, ProtocolRelayPacketCodec.MAX_PACKET_BYTES, 8, 2),
        ACKNOWLEDGEMENT(101, 256, 8, 1),
        FACTORY(64, FactoryRelayPacketCodec.MAX_PACKET_BYTES, 9, 2),
        ARENA(64, ArenaRelayPacketCodec.MAX_PACKET_BYTES, 9, 2);

        private final int minimum, maximum, offset, prefixBytes;

        Format(int minimum, int maximum, int offset, int prefixBytes) {
            this.minimum = minimum; this.maximum = maximum; this.offset = offset; this.prefixBytes = prefixBytes;
        }
    }
}
