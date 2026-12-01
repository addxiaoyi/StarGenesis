package dev.stargenesis.design;

import java.io.IOException;
import java.io.Writer;
import java.security.MessageDigest;
import java.util.Objects;

/** Streams character-generator output with the same replacement rule as String.getBytes(UTF_8). */
final class Utf8DigestWriter extends Writer {
    private final MessageDigest digest;
    private final byte[] buffer = new byte[512];
    private int size;
    private char pendingHighSurrogate;
    private boolean closed;

    Utf8DigestWriter(MessageDigest digest) {
        this.digest = Objects.requireNonNull(digest, "digest");
    }

    @Override public void write(char[] value, int offset, int length) throws IOException {
        requireOpen();
        Objects.checkFromIndexSize(offset, length, value.length);
        for (int index = offset; index < offset + length; index++) encode(value[index]);
    }

    @Override public void write(String value, int offset, int length) throws IOException {
        requireOpen();
        Objects.checkFromIndexSize(offset, length, value.length());
        for (int index = offset; index < offset + length; index++) encode(value.charAt(index));
    }

    @Override public void write(int value) throws IOException {
        requireOpen();
        encode((char) value);
    }

    @Override public void flush() throws IOException {
        requireOpen();
        drain(); // A surrogate pair may span writes, including an intervening flush.
    }

    @Override public void close() {
        if (closed) return;
        if (pendingHighSurrogate != 0) {
            emit('?');
            pendingHighSurrogate = 0;
        }
        drain();
        closed = true;
    }

    private void requireOpen() throws IOException {
        if (closed) throw new IOException("Digest writer is closed");
    }

    private void encode(char unit) {
        if (pendingHighSurrogate != 0) {
            char high = pendingHighSurrogate;
            pendingHighSurrogate = 0;
            if (Character.isLowSurrogate(unit)) {
                int point = Character.toCodePoint(high, unit);
                emit(0xf0 | (point >>> 18));
                emit(0x80 | ((point >>> 12) & 0x3f));
                emit(0x80 | ((point >>> 6) & 0x3f));
                emit(0x80 | (point & 0x3f));
                return;
            }
            emit('?');
        }
        if (unit < 0x80) emit(unit);
        else if (unit < 0x800) {
            emit(0xc0 | (unit >>> 6));
            emit(0x80 | (unit & 0x3f));
        } else if (Character.isHighSurrogate(unit)) pendingHighSurrogate = unit;
        else if (Character.isLowSurrogate(unit)) emit('?');
        else {
            emit(0xe0 | (unit >>> 12));
            emit(0x80 | ((unit >>> 6) & 0x3f));
            emit(0x80 | (unit & 0x3f));
        }
    }

    private void emit(int value) {
        if (size == buffer.length) drain();
        buffer[size++] = (byte) value;
    }

    private void drain() {
        digest.update(buffer, 0, size);
        size = 0;
    }
}
