package dev.stargenesis.paper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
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
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/** Per-player, per-feature atomic records; independent of the platform's player save cycle. */
final class PlayerStateFileStore {
    private static final int MAGIC = 0x53475053; // SGPS
    private static final int VERSION = 1;
    static final int MAX_FIELDS = 8;
    static final int MAX_FIELD_BYTES = 1_048_576;
    static final int MAX_RECORD_BYTES = 4 * MAX_FIELD_BYTES;
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,63}");
    private final Path dataDirectory;
    private final AtomicReplacer replacer;
    private final DirectoryForcer directoryForcer;
    private final AtomicReference<Throwable> uncertainCommit = new AtomicReference<>();

    PlayerStateFileStore(Path dataDirectory) {
        this(dataDirectory, (temporary, target) -> Files.move(temporary, target,
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING));
    }

    PlayerStateFileStore(Path dataDirectory, AtomicReplacer replacer) {
        this(dataDirectory, replacer, PlayerStateFileStore::forceDirectory);
    }

    PlayerStateFileStore(Path dataDirectory, AtomicReplacer replacer, DirectoryForcer directoryForcer) {
        this.dataDirectory = dataDirectory.toAbsolutePath().normalize();
        this.replacer = Objects.requireNonNull(replacer, "replacer");
        this.directoryForcer = Objects.requireNonNull(directoryForcer, "directoryForcer");
    }

    Optional<Map<String, byte[]>> load(UUID owner, String domain) throws IOException {
        requireAvailable();
        Path path = path(owner, domain);
        if (!checkDirectories(owner, false)) return Optional.empty();
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
        requireRegularFile(path);
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            if (channel.size() < 60 || channel.size() > MAX_RECORD_BYTES)
                throw new IOException("Player state record is outside its finite size bounds");
            byte[] encoded = Channels.newInputStream(channel).readNBytes(MAX_RECORD_BYTES + 1);
            Map<String, byte[]> decoded = decode(encoded, owner, domain);
            // A previous process may have exited after rename but before its directory barrier.
            directoryForcer.force(path.getParent());
            requireAvailable();
            return Optional.of(decoded);
        }
    }

    void save(UUID owner, String domain, Map<String, byte[]> fields) throws IOException {
        requireAvailable();
        byte[] encoded = encode(owner, domain, fields);
        checkDirectories(owner, true);
        Path target = path(owner, domain);
        if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) requireRegularFile(target);
        // Check directory-sync support before attempting a commit, including on existing directories.
        directoryForcer.force(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), domain + "-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(encoded);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            // An unsupported atomic move is an error, never a non-atomic fallback.
            requireAvailable();
            try {
                replacer.replace(temporary, target);
            } catch (AtomicMoveNotSupportedException unsupported) {
                throw unsupported; // This exception explicitly guarantees that no atomic move occurred.
            } catch (IOException | RuntimeException failure) {
                throw uncertain(failure);
            }
            try {
                directoryForcer.force(target.getParent());
            } catch (IOException | RuntimeException failure) {
                throw uncertain(failure);
            }
            // A successful rename consumed the temporary file. Do not turn cleanup into a post-commit error.
        } catch (IOException | RuntimeException | Error failure) {
            try { Files.deleteIfExists(temporary); }
            catch (IOException | RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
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
            // Also flush existing entries: an earlier failure or another player may have created them.
            if (directory.getParent() != null) directoryForcer.force(directory.getParent());
        }
        return true;
    }

    private void requireAvailable() throws CommitUncertainException {
        Throwable failure = uncertainCommit.get();
        if (failure != null) throw new CommitUncertainException(failure);
    }

    private CommitUncertainException uncertain(Throwable failure) {
        // A caller may restore an old in-memory session after an exception. Fence all personal state
        // access until restart so no such session can overwrite a possibly committed checkpoint.
        // One shared failure keeps the fence bounded across player UUIDs and feature domains.
        uncertainCommit.compareAndSet(null, failure);
        return new CommitUncertainException(uncertainCommit.get());
    }

    static void forceDirectory(Path directory) throws IOException {
        // The Windows provider does not expose directory fsync via FileChannel.
        if (!directory.getFileSystem().supportedFileAttributeViews().contains("posix")) return;
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        } catch (UnsupportedOperationException unsupported) {
            throw new IOException("Player state directory sync is unsupported", unsupported);
        }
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
        RecordBuffer bytes = new RecordBuffer((int) size);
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
            output.write(bytes.checksum());
        }
        return bytes.toByteArray();
    }

    private static Map<String, byte[]> decode(byte[] encoded, UUID owner, String domain) throws IOException {
        if (encoded.length < 60 || encoded.length > MAX_RECORD_BYTES)
            throw new IOException("Invalid player state size");
        int payloadLength = encoded.length - 32;
        if (!MessageDigest.isEqual(digest(encoded, payloadLength), Arrays.copyOfRange(encoded, payloadLength, encoded.length)))
            throw new IOException("Player state checksum mismatch");
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(encoded, 0, payloadLength))) {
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
                byte[] value = new byte[length];
                input.readFully(value);
                if (fields.put(key, value) != null)
                    throw new IOException("Duplicate player state field");
            }
            if (input.available() != 0) throw new IOException("Trailing player state data");
            return Map.copyOf(fields);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid player state field", invalid);
        }
    }

    private static void requireName(String name) {
        if (name == null || !NAME.matcher(name).matches())
            throw new IllegalArgumentException("Invalid player state name");
    }

    private static byte[] digest(byte[] bytes, int length) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(bytes, 0, length);
            return digest.digest();
        }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    /** Hash the bounded payload in place; only the finished record is copied out. */
    private static final class RecordBuffer extends ByteArrayOutputStream {
        RecordBuffer(int capacity) { super(capacity); }
        byte[] checksum() { return digest(buf, count); }
    }

    @FunctionalInterface interface AtomicReplacer {
        void replace(Path temporary, Path target) throws IOException;
    }

    @FunctionalInterface interface DirectoryForcer {
        void force(Path directory) throws IOException;
    }

    static final class CommitUncertainException extends IOException {
        CommitUncertainException(Throwable cause) {
            super("Player state commit is uncertain; personal storage is fenced until restart", cause);
        }
    }
}
