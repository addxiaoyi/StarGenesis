package dev.stargenesis.paper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;

final class ArenaRelayPacketCodec {
    static final int MAX_PACKET_BYTES = 8192;
    private static final int MAGIC = 0x53474143;
    private static final int VERSION = 2;
    private static final int BOUND_RESPONSE_VERSION = 4;
    private static final int MAC_BYTES = 32;

    private ArenaRelayPacketCodec() { }

    static boolean isPacket(byte[] encoded) {
        return encoded != null && encoded.length >= Integer.BYTES
                && ByteBuffer.wrap(encoded).getInt() == MAGIC;
    }

    static byte[] encode(ArenaRelayPacket packet, byte[] secret) {
        requireSecret(secret);
        try {
            byte[] body = body(packet);
            byte[] signature = sign(body, secret);
            if (body.length + signature.length > MAX_PACKET_BYTES)
                throw new IllegalArgumentException("Arena relay packet exceeds its size limit");
            ByteArrayOutputStream encoded = new ByteArrayOutputStream(body.length + signature.length);
            encoded.write(body);
            encoded.write(signature);
            return encoded.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException("Cannot encode arena relay packet", impossible);
        }
    }

    static ArenaRelayPacket decode(byte[] encoded, byte[] secret, String expectedTarget,
                                     Set<String> trustedSources) {
        requireSecret(secret);
        if (encoded == null || encoded.length < 64 || encoded.length > MAX_PACKET_BYTES)
            throw new IllegalArgumentException("Arena relay packet size is outside the allowed range");
        if (!ProtocolRelayPacket.validServerId(expectedTarget) || trustedSources == null
                || trustedSources.isEmpty() || trustedSources.size() > 32
                || trustedSources.stream().anyMatch(source -> !ProtocolRelayPacket.validServerId(source)))
            throw new IllegalArgumentException("Invalid arena relay trust configuration");
        byte[] body = Arrays.copyOf(encoded, encoded.length - MAC_BYTES);
        byte[] signature = Arrays.copyOfRange(encoded, encoded.length - MAC_BYTES, encoded.length);
        if (!MessageDigest.isEqual(sign(body, secret), signature))
            throw new IllegalArgumentException("Arena relay authentication failed");
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(body))) {
            if (input.readInt() != MAGIC)
                throw new IllegalArgumentException("Unsupported arena relay packet format");
            int version = input.readInt();
            if (version != 1 && version != VERSION && version != 3 && version != BOUND_RESPONSE_VERSION)
                throw new IllegalArgumentException("Unsupported arena relay packet version");
            int kindValue = input.readUnsignedByte();
            if (kindValue >= ArenaRelayPacket.Kind.values().length)
                throw new IllegalArgumentException("Unknown arena relay packet kind");
            ArenaRelayPacket.Kind kind = ArenaRelayPacket.Kind.values()[kindValue];
            if (version == BOUND_RESPONSE_VERSION && kind != ArenaRelayPacket.Kind.RESPONSE)
                throw new IllegalArgumentException("Only arena responses use the bound response format");
            int routingVersion = version == BOUND_RESPONSE_VERSION ? input.readUnsignedByte() : version;
            if (routingVersion < 1 || routingVersion > 3)
                throw new IllegalArgumentException("Unknown arena relay routing mode");
            String source = readText(input, 32);
            String target = readText(input, 32);
            String authority = routingVersion == 1 ? "" : readText(input, 32);
            UUID requestId = readUuid(input);
            UUID actorId = readUuid(input);
            long createdAtMillis = input.readLong();
            long expiresAtMillis = input.readLong();
            ArenaRelayPacket packet;
            if (kind == ArenaRelayPacket.Kind.REQUEST) {
                int count = input.readUnsignedByte();
                if (count < 1 || count > ArenaRelayPacket.MAX_ARGUMENTS)
                    throw new IllegalArgumentException("Invalid arena relay argument count");
                var arguments = new java.util.ArrayList<String>(count);
                for (int index = 0; index < count; index++)
                    arguments.add(readText(input, ArenaRelayPacket.MAX_ARGUMENT_BYTES));
                packet = ArenaRelayPacket.request(source, target, requestId, actorId, arguments, createdAtMillis, expiresAtMillis);
            } else {
                ProtocolRelayRequestDigest digest = version == BOUND_RESPONSE_VERSION
                        ? ProtocolRelayRequestDigest.read(input) : null;
                packet = new ArenaRelayPacket(kind, source, target, requestId, actorId, java.util.List.of(),
                        readText(input, ArenaRelayPacket.MAX_RESPONSE_BYTES), createdAtMillis, expiresAtMillis,
                        authority, routingVersion == 3, digest);
            }
            packet = routingVersion == 3 ? packet.inCluster(authority) : packet.coordinatedBy(authority);
            if (input.available() != 0) throw new IllegalArgumentException("Trailing arena relay packet data");
            if (!packet.targetServer().equals(expectedTarget) || !trustedSources.contains(packet.sourceServer()))
                throw new IllegalArgumentException("Arena relay server is not trusted for this destination");
            return packet;
        } catch (IOException failure) {
            throw new IllegalArgumentException("Malformed or truncated arena relay packet", failure);
        }
    }

    static String fingerprint(ArenaRelayPacket packet) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body(packet)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        } catch (IOException impossible) {
            throw new IllegalStateException("Cannot fingerprint arena relay packet", impossible);
        }
    }

    static ProtocolRelayRequestDigest requestDigest(ArenaRelayPacket request) {
        if (request.kind() != ArenaRelayPacket.Kind.REQUEST)
            throw new IllegalArgumentException("Expected an arena relay request");
        try { return ProtocolRelayRequestDigest.of(body(request)); }
        catch (IOException impossible) { throw new IllegalStateException("Cannot digest arena relay request", impossible); }
    }

    private static byte[] body(ArenaRelayPacket packet) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(MAGIC);
            int routingVersion = packet.clustered() ? 3 : packet.authorityServer().isEmpty() ? 1 : VERSION;
            output.writeInt(packet.requestDigest() == null ? routingVersion : BOUND_RESPONSE_VERSION);
            output.writeByte(packet.kind().ordinal());
            if (packet.requestDigest() != null) output.writeByte(routingVersion);
            writeText(output, packet.sourceServer(), 32);
            writeText(output, packet.targetServer(), 32);
            if (!packet.authorityServer().isEmpty()) writeText(output, packet.authorityServer(), 32);
            writeUuid(output, packet.requestId());
            writeUuid(output, packet.actorId());
            output.writeLong(packet.createdAtMillis());
            output.writeLong(packet.expiresAtMillis());
            if (packet.kind() == ArenaRelayPacket.Kind.REQUEST) {
                output.writeByte(packet.arguments().size());
                for (String argument : packet.arguments())
                    writeText(output, argument, ArenaRelayPacket.MAX_ARGUMENT_BYTES);
            } else {
                if (packet.requestDigest() != null) packet.requestDigest().write(output);
                writeText(output, packet.response(), ArenaRelayPacket.MAX_RESPONSE_BYTES);
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] sign(byte[] body, byte[] secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(body);
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("HMAC-SHA256 is unavailable", failure);
        }
    }

    private static void requireSecret(byte[] secret) {
        if (secret == null || secret.length < 32 || secret.length > 128)
            throw new IllegalArgumentException("Arena relay shared secret must contain 32-128 bytes");
    }

    private static void writeText(DataOutputStream output, String value, int maximumBytes) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maximumBytes) throw new IllegalArgumentException("Arena relay text exceeds size limit");
        output.writeShort(bytes.length);
        output.write(bytes);
    }

    private static String readText(DataInputStream input, int maximumBytes) throws IOException {
        int length = input.readUnsignedShort();
        if (length < 1 || length > maximumBytes || length > input.available())
            throw new IllegalArgumentException("Invalid arena relay text length");
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(input.readNBytes(length))).toString();
        } catch (CharacterCodingException failure) {
            throw new IllegalArgumentException("Malformed arena relay UTF-8", failure);
        }
    }

    private static void writeUuid(DataOutputStream output, UUID value) throws IOException {
        output.writeLong(value.getMostSignificantBits());
        output.writeLong(value.getLeastSignificantBits());
    }

    private static UUID readUuid(DataInputStream input) throws IOException {
        return new UUID(input.readLong(), input.readLong());
    }
}
