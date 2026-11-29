package dev.stargenesis.paper;

import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Immutable SHA-256 of a canonical relay request body, excluding its HMAC. */
record ProtocolRelayRequestDigest(long first, long second, long third, long fourth) {
    static ProtocolRelayRequestDigest of(byte[] body) {
        try {
            ByteBuffer digest = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(body));
            return new ProtocolRelayRequestDigest(digest.getLong(), digest.getLong(), digest.getLong(), digest.getLong());
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }

    static ProtocolRelayRequestDigest read(DataInput input) throws IOException {
        return new ProtocolRelayRequestDigest(input.readLong(), input.readLong(), input.readLong(), input.readLong());
    }

    void write(DataOutput output) throws IOException {
        output.writeLong(first);
        output.writeLong(second);
        output.writeLong(third);
        output.writeLong(fourth);
    }
}
