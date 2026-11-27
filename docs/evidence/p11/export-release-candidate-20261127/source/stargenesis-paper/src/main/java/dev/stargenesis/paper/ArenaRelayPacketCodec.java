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
            if (version != 1 && version != VERSION && version != 3)
                throw new IllegalArgumentException("Unsupported arena relay packet version");
            int kindValue = input.readUnsignedByte();
            if (kindValue >= ArenaRelayPacket.Kind.values().length)
                throw new IllegalArgumentException("Unknown arena relay packet kind");
            ArenaRelayPacket.Kind kind = ArenaRelayPacket.Kind.values()[kindValue];
            String source = readText(input, 32);
            String target = readText(input, 32);
            String authority = version == 1 ? "" : readText(input, 32);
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
                packet = new ArenaRelayPacket(kind, source, target, requestId, actorId, java.util.List.of(),
                        readText(input, ArenaRelayPacket.MAX_RESPONSE_BYTES), createdAtMillis, expiresAtMillis);
            }
            packet = version == 3 ? packet.inCluster(authority) : packet.coordinatedBy(authority);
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

    private static byte[] body(ArenaRelayPacket packet) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(MAGIC);
            output.writeInt(packet.clustered() ? 3 : packet.authorityServer().isEmpty() ? 1 : VERSION);
            output.writeByte(packet.kind().ordinal());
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
