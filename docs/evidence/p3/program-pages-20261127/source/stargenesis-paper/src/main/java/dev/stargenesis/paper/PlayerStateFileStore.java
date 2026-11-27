package dev.stargenesis.paper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

/** Per-player, per-feature atomic records; independent of the platform's player save cycle. */
final class PlayerStateFileStore {
    private static final int MAGIC = 0x53475053; // SGPS
    private static final int VERSION = 1;
    static final int MAX_FIELDS = 8;
    static final int MAX_FIELD_BYTES = 1_048_576;
    static final int MAX_RECORD_BYTES = 4 * MAX_FIELD_BYTES;
    private final Path dataDirectory;
    private final AtomicReplacer replacer;

    PlayerStateFileStore(Path dataDirectory) {
        this(dataDirectory, (temporary, target) -> Files.move(temporary, target,
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING));
    }

    PlayerStateFileStore(Path dataDirectory, AtomicReplacer replacer) {
        this.dataDirectory = dataDirectory.toAbsolutePath().normalize();
        this.replacer = Objects.requireNonNull(replacer, "replacer");
    }

    Optional<Map<String, byte[]>> load(UUID owner, String domain) throws IOException {
        Path path = path(owner, domain);
        if (!checkDirectories(owner, false)) return Optional.empty();
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
        requireRegularFile(path);
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            if (channel.size() < 60 || channel.size() > MAX_RECORD_BYTES)
                throw new IOException("Player state record is outside its finite size bounds");
            byte[] encoded = Channels.newInputStream(channel).readNBytes(MAX_RECORD_BYTES + 1);
            return Optional.of(decode(encoded, owner, domain));
        }
    }

    void save(UUID owner, String domain, Map<String, byte[]> fields) throws IOException {
        byte[] encoded = encode(owner, domain, fields);
        checkDirectories(owner, true);
        Path target = path(owner, domain);
        if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) requireRegularFile(target);
        Path temporary = Files.createTempFile(target.getParent(), domain + "-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(encoded);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            // An unsupported atomic move is an error, never a non-atomic fallback.
            replacer.replace(temporary, target);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    Path path(UUID owner, String domain) {
        Objects.requireNonNull(owner, "owner");
        requireName(domain);
        return dataDirectory.resolve("player-state").resolve(owner.toString()).resolve(domain + ".state");
    }

    private boolean checkDirectories(UUID owner, boolean create) throws IOException {
        Path directory = dataDirectory;
        for (String part : new String[] {"", "player-state", owner.toString()}) {
            if (!part.isEmpty()) directory = directory.resolve(part);
            if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) {
                if (!create) return false;
                try { Files.createDirectory(directory); }
                catch (java.nio.file.FileAlreadyExistsException concurrentCreator) {
                    // Another player's operation can create the shared parent first.
                }
            }
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Player state directory is missing, inaccessible or not a real directory");
        }
        return true;
    }

    private static void requireRegularFile(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Player state must be a regular file, not a link or directory");
    }

    private static byte[] encode(UUID owner, String domain, Map<String, byte[]> fields) throws IOException {
        Objects.requireNonNull(owner, "owner");
        requireName(domain);
        if (fields.size() > MAX_FIELDS) throw new IllegalArgumentException("Too many player state fields");
        long size = 128;
        for (var field : fields.entrySet()) {
            requireName(field.getKey());
            byte[] bytes = Objects.requireNonNull(field.getValue(), "field bytes");
            if (bytes.length < 1 || bytes.length > MAX_FIELD_BYTES)
                throw new IllegalArgumentException("Player state field is outside its finite size bounds");
            size += 70L + bytes.length;
        }
        if (size > MAX_RECORD_BYTES) throw new IllegalArgumentException("Player state record is too large");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(MAGIC);
            output.writeInt(VERSION);
            output.writeLong(owner.getMostSignificantBits());
            output.writeLong(owner.getLeastSignificantBits());
            output.writeUTF(domain);
            output.writeInt(fields.size());
            for (var field : new TreeMap<>(fields).entrySet()) {
                output.writeUTF(field.getKey());
                output.writeInt(field.getValue().length);
                output.write(field.getValue());
            }
            output.flush();
            byte[] payload = bytes.toByteArray();
            output.write(digest(payload));
        }
        return bytes.toByteArray();
    }

    private static Map<String, byte[]> decode(byte[] encoded, UUID owner, String domain) throws IOException {
        if (encoded.length < 60 || encoded.length > MAX_RECORD_BYTES)
            throw new IOException("Invalid player state size");
        byte[] payload = Arrays.copyOf(encoded, encoded.length - 32);
        if (!MessageDigest.isEqual(digest(payload), Arrays.copyOfRange(encoded, payload.length, encoded.length)))
            throw new IOException("Player state checksum mismatch");
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(payload))) {
            if (input.readInt() != MAGIC || input.readInt() != VERSION)
                throw new IOException("Unsupported player state format");
            UUID actualOwner = new UUID(input.readLong(), input.readLong());
            if (!owner.equals(actualOwner) || !domain.equals(input.readUTF()))
                throw new IOException("Player state belongs to another player or feature");
            int count = input.readInt();
            if (count < 0 || count > MAX_FIELDS) throw new IOException("Invalid player state field count");
            Map<String, byte[]> fields = new TreeMap<>();
            for (int i = 0; i < count; i++) {
                String key = input.readUTF();
                requireName(key);
                int length = input.readInt();
                if (length < 1 || length > MAX_FIELD_BYTES || length > input.available())
                    throw new IOException("Invalid player state field length");
                if (fields.put(key, input.readNBytes(length)) != null)
                    throw new IOException("Duplicate player state field");
            }
            if (input.available() != 0) throw new IOException("Trailing player state data");
            return Map.copyOf(fields);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid player state field", invalid);
        }
    }

    private static void requireName(String name) {
        if (name == null || !name.matches("[a-z][a-z0-9-]{0,63}"))
            throw new IllegalArgumentException("Invalid player state name");
    }

    private static byte[] digest(byte[] bytes) {
        try { return MessageDigest.getInstance("SHA-256").digest(bytes); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    @FunctionalInterface interface AtomicReplacer {
        void replace(Path temporary, Path target) throws IOException;
    }
}
