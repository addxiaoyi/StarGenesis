package dev.stargenesis.paper.design;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** Administrator-managed Ed25519 publisher trust roots in X.509 PEM format. */
public final class PublisherKeyStore {
    public static final int MAX_KEYS = 32;
    public static final int MAX_REVOKED_KEYS = 4096;
    private static final int MAX_KEY_FILE_BYTES = 4096;
    private static final int MAX_HISTORY_FILE_BYTES = 16 * 1024;
    private static final String HISTORY_FILE = "history-reserve.v2.json";
    private static final String KEY_ID_PATTERN = "[a-z0-9][a-z0-9_.:-]{0,63}";
    private static final String FILE_ALIAS_PATTERN = "[a-z0-9][a-z0-9_.-]{0,63}";
    private static final String REVOCATION_SUFFIX = ".revoked.json";
    private static final ThreadLocal<String> ACTIVE_LOCK = new ThreadLocal<>();
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(8)
                    .maxStringLength(MAX_KEY_FILE_BYTES).maxNumberLength(20).build()).build())
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS);
    static {
        JSON.coercionConfigFor(LogicalType.Textual)
                .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
    }

    private final Path directory;
    private final Path inbox;
    private final Path canonicalDirectory;
    private final String identity;
    private final String processKey;
    private final Object monitor;
    private final EntryWriter entryWriter;

    public PublisherKeyStore(Path directory) throws IOException {
        this(directory, PublisherKeyStore::writeNewAtomic);
    }

    PublisherKeyStore(Path directory, EntryWriter entryWriter) throws IOException {
        this.entryWriter = java.util.Objects.requireNonNull(entryWriter, "entryWriter");
        this.directory = directory.toAbsolutePath().normalize();
        Path parent = this.directory.getParent();
        if (parent == null) throw new IOException("Publisher trust directory must have a parent");
        inbox = parent.resolve("publisher-inbox");
        Files.createDirectories(this.directory);
        Files.createDirectories(inbox);
        checkDirectories();
        canonicalDirectory = this.directory.toRealPath();
        String canonicalName = canonicalDirectory.toString();
        if (java.io.File.separatorChar == '\\') canonicalName = canonicalName.toLowerCase(Locale.ROOT);
        identity = canonicalName;
        processKey = "dev.stargenesis.publishers.active:" + identity;
        monitor = ("dev.stargenesis.publishers.directory:" + identity).intern();
    }

    public Map<String, PublicKey> loadAll() throws IOException {
        return withTrustLock(() -> loadState().active());
    }

    private TrustState loadState() throws IOException {
        checkDirectories();
        HistoryMigration history = readHistory();
        var snapshot = loadRevocations(history);
        Map<String, RevocationRecord> revoked = snapshot.records();
        List<Path> files = listFiles("*.pub", MAX_KEYS + MAX_REVOKED_KEYS + 1);
        Map<String, PublicKey> keys = new TreeMap<>();
        java.util.Set<String> seenIds = new java.util.HashSet<>();
        for (Path file : files) {
            String filename = file.getFileName().toString();
            String keyId = keyIdFromFilename(filename.substring(0, filename.length() - ".pub".length()));
            if (!seenIds.add(keyId)) throw new IOException("Duplicate publisher key ID " + keyId);
            RevocationRecord revocation = revoked.get(keyId);
            if (revocation != null) continue;
            PublicKey key = readPublicKey(file, keyId);
            if (keys.putIfAbsent(keyId, key) != null) throw new IOException("Duplicate publisher key ID " + keyId);
            if (keys.size() > MAX_KEYS) throw new IOException("Publisher key count exceeds its 32-key budget");
        }
        if (history != null) {
            var reserved = new TreeMap<String, ReservedKey>();
            for (var key : history.reservedKeys()) reserved.put(key.keyId(), key);
            if (!reserved.keySet().containsAll(keys.keySet()))
                throw new IOException("Migrated publisher history contains an unreserved active identity");
            for (var key : reserved.values()) {
                PublicKey active = keys.get(key.keyId());
                RevocationRecord retired = revoked.get(key.keyId());
                String actual = active != null ? fingerprint(active) : retired == null ? null : retired.fingerprint();
                if (!key.fingerprint().equals(actual))
                    throw new IOException("Migrated publisher identity is missing or its key material changed");
            }
        }
        return new TrustState(Map.copyOf(keys), revoked, history, snapshot.baselineHash());
    }

    public PublisherEntry addFromInbox(String keyId, String fileAlias) throws IOException {
        return withTrustLock(() -> addFromInboxLocked(keyId, fileAlias));
    }

    private PublisherEntry addFromInboxLocked(String keyId, String fileAlias) throws IOException {
        requireKeyId(keyId);
        requireFileAlias(fileAlias);
        var state = loadState();
        Map<String, RevocationRecord> revoked = state.revoked();
        if (revoked.containsKey(keyId)) throw new IOException("Revoked publisher key IDs cannot be reused");

        Path staged = inbox.resolve(fileAlias + ".pub");
        PublicKey candidate = readPublicKey(staged, keyId);
        Map<String, PublicKey> active = state.active();
        PublicKey existing = active.get(keyId);
        if (existing != null) {
            if (!MessageDigest.isEqual(existing.getEncoded(), candidate.getEncoded()))
                throw new IOException("Publisher key ID is already trusted with different key material");
            return new PublisherEntry(keyId, true, fingerprint(existing), "", "");
        }
        if (active.size() >= MAX_KEYS) throw new IOException("Publisher key count exceeds its 32-key budget");
        if (active.size() + revoked.size() >= MAX_REVOKED_KEYS)
            throw new IOException("Publisher history has no reserved revocation capacity for another key");

        Path target = directory.resolve(keyFileStem(keyId) + ".pub");
        entryWriter.write(target, pem(candidate.getEncoded()).getBytes(StandardCharsets.US_ASCII));
        return new PublisherEntry(keyId, true, fingerprint(candidate), "", "");
    }

    public PublisherEntry revoke(String keyId, String reason) throws IOException {
        return withTrustLock(() -> revokeLocked(keyId, reason));
    }

    private PublisherEntry revokeLocked(String keyId, String reason) throws IOException {
        requireKeyId(keyId);
        String checkedReason = validateReason(reason);
        var state = loadState();
        Map<String, RevocationRecord> revoked = state.revoked();
        RevocationRecord existingRevocation = revoked.get(keyId);
        if (existingRevocation != null) {
            removeKeyFiles(keyId);
            return entry(existingRevocation);
        }
        int capacity = state.history() == null ? MAX_REVOKED_KEYS : state.history().capacity();
        if (revoked.size() >= capacity)
            throw new IOException("Publisher revocation history has reached its reserved budget");

        PublicKey key = state.active().get(keyId);
        if (key == null) throw new IOException("Publisher key is not currently trusted");
        RevocationRecord record = new RevocationRecord(1, keyId, fingerprint(key), Instant.now().toString(), checkedReason);
        Path target = directory.resolve(keyFileStem(keyId) + REVOCATION_SUFFIX);
        entryWriter.write(target, JSON.writeValueAsBytes(record));
        removeKeyFiles(keyId);
        return entry(record);
    }

    public List<PublisherEntry> listEntries() throws IOException {
        return withTrustLock(this::listEntriesLocked);
    }

    private List<PublisherEntry> listEntriesLocked() throws IOException {
        var state = loadState();
        Map<String, PublicKey> active = state.active();
        Map<String, RevocationRecord> revoked = state.revoked();
        List<PublisherEntry> entries = new ArrayList<>();
        active.forEach((keyId, key) -> entries.add(new PublisherEntry(keyId, true, fingerprint(key), "", "")));
        revoked.values().forEach(record -> entries.add(entry(record)));
        return entries.stream().sorted(java.util.Comparator.comparing(PublisherEntry::keyId)).toList();
    }

    /** Explicitly reserves enough room to retire the already trusted identities in an overfull legacy store. */
    public HistoryCapacity migrateLegacyHistory() throws IOException {
        return withTrustLock(() -> {
            var state = loadState();
            if (state.history() != null) return capacity(state.history());
            int identities = state.active().size() + state.revoked().size();
            if (identities <= MAX_REVOKED_KEYS) return new HistoryCapacity(false, MAX_REVOKED_KEYS, 0);
            var reserved = state.active().entrySet().stream().sorted(Map.Entry.comparingByKey())
                    .map(key -> new ReservedKey(key.getKey(), fingerprint(key.getValue()))).toList();
            var history = new HistoryMigration(2, state.revoked().size(), state.baselineHash(),
                    Instant.now().toString(), reserved);
            byte[] encoded = JSON.writeValueAsBytes(history);
            if (encoded.length > MAX_HISTORY_FILE_BYTES) throw new IOException("Publisher history migration exceeds its byte budget");
            entryWriter.write(directory.resolve(HISTORY_FILE), encoded);
            return capacity(history);
        });
    }

    private static HistoryCapacity capacity(HistoryMigration history) {
        return new HistoryCapacity(true, history.capacity(), history.reservedKeys().size());
    }

    private HistoryMigration readHistory() throws IOException {
        Path file = directory.resolve(HISTORY_FILE);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        var history = JSON.readValue(readSmallFile(file, MAX_HISTORY_FILE_BYTES), HistoryMigration.class);
        if (history == null || history.schemaVersion() != 2 || history.legacyRevocationCount() < 1
                || history.legacyRevocationCount() > MAX_REVOKED_KEYS || history.legacyRevocationsHash() == null
                || !history.legacyRevocationsHash().matches("[0-9a-f]{64}") || history.migratedAt() == null
                || history.reservedKeys() == null || history.reservedKeys().isEmpty() || history.reservedKeys().size() > MAX_KEYS
                || history.capacity() <= MAX_REVOKED_KEYS)
            throw new IOException("Invalid publisher history migration");
        try { Instant.parse(history.migratedAt()); }
        catch (DateTimeParseException invalid) { throw new IOException("Invalid publisher migration timestamp", invalid); }
        String previous = null;
        for (var key : history.reservedKeys()) {
            if (key == null || key.keyId() == null || !key.keyId().matches(KEY_ID_PATTERN)
                    || key.fingerprint() == null || !key.fingerprint().matches("[0-9a-f]{64}")
                    || previous != null && previous.compareTo(key.keyId()) >= 0)
                throw new IOException("Invalid publisher migration reserved identity");
            previous = key.keyId();
        }
        return history;
    }

    private Revocations loadRevocations(HistoryMigration history) throws IOException {
        int capacity = history == null ? MAX_REVOKED_KEYS : history.capacity();
        List<Path> files = listFiles("*" + REVOCATION_SUFFIX, capacity + 1);
        if (files.size() > capacity) throw new IOException("Publisher revocation history exceeds its reserved budget");
        var reserved = new TreeMap<String, ReservedKey>();
        if (history != null) for (var key : history.reservedKeys()) reserved.put(key.keyId(), key);
        var hash = sha256();
        hash.update("StarGenesis publisher history v2\0".getBytes(StandardCharsets.US_ASCII));
        int legacyCount = 0;
        Map<String, RevocationRecord> records = new TreeMap<>();
        for (Path file : files) {
            String filename = file.getFileName().toString();
            String stem = filename.substring(0, filename.length() - REVOCATION_SUFFIX.length());
            String fileKeyId = keyIdFromFilename(stem);
            byte[] bytes = readSmallFile(file);
            RevocationRecord record = JSON.readValue(bytes, RevocationRecord.class);
            validateRevocation(record, fileKeyId);
            if (records.putIfAbsent(record.keyId(), record) != null)
                throw new IOException("Duplicate publisher revocation record " + record.keyId());
            var reservation = reserved.get(fileKeyId);
            if (reservation != null) {
                if (!reservation.fingerprint().equals(record.fingerprint()))
                    throw new IOException("Publisher migrated revocation changes reserved key material");
            } else {
                legacyCount++;
                hashField(hash, filename.getBytes(StandardCharsets.US_ASCII));
                hashField(hash, bytes);
            }
        }
        String baselineHash = HexFormat.of().formatHex(hash.digest());
        if (history != null && (legacyCount != history.legacyRevocationCount()
                || !baselineHash.equals(history.legacyRevocationsHash())))
            throw new IOException("Publisher legacy revocation history changed after migration");
        return new Revocations(Map.copyOf(records), baselineHash);
    }

    private static void hashField(MessageDigest hash, byte[] bytes) {
        hash.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        hash.update(bytes);
    }

    private List<Path> listFiles(String glob, int maximum) throws IOException {
        try (var stream = Files.newDirectoryStream(directory, glob)) {
            List<Path> files = new ArrayList<>();
            for (Path file : stream) {
                files.add(file);
                if (files.size() >= maximum) break;
            }
            return files.stream().sorted().toList();
        }
    }

    private PublicKey readPublicKey(Path file, String keyId) throws IOException {
        String pem = new String(readSmallFile(file), StandardCharsets.US_ASCII);
        byte[] encoded = decodePem(pem);
        try {
            PublicKey key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(encoded));
            if (!key.getAlgorithm().equalsIgnoreCase("Ed25519") && !key.getAlgorithm().equalsIgnoreCase("EdDSA"))
                throw new IOException("Publisher key is not Ed25519 " + keyId);
            return key;
        } catch (java.security.GeneralSecurityException invalid) {
            throw new IOException("Invalid Ed25519 public key " + keyId, invalid);
        }
    }

    private byte[] decodePem(String pem) throws IOException {
        String first = "-----BEGIN PUBLIC KEY-----";
        String last = "-----END PUBLIC KEY-----";
        String normalized = pem.replace("\r\n", "\n");
        if (!normalized.startsWith(first + "\n") || !normalized.endsWith("\n" + last + "\n"))
            throw new IOException("Publisher key must be a single X.509 PUBLIC KEY PEM block");
        String body = normalized.substring(first.length() + 1, normalized.length() - last.length() - 1)
                .replace("\n", "");
        try {
            byte[] result = Base64.getDecoder().decode(body);
            if (result.length < 32 || result.length > 128) throw new IOException("Publisher key DER size outside its bound");
            return result;
        } catch (IllegalArgumentException malformed) {
            throw new IOException("Malformed publisher key PEM", malformed);
        }
    }

    private void removeKeyFiles(String keyId) throws IOException {
        for (Path file : listFiles("*.pub", MAX_KEYS + MAX_REVOKED_KEYS + 1)) {
            String filename = file.getFileName().toString();
            if (keyId.equals(keyIdFromFilename(filename.substring(0, filename.length() - ".pub".length()))))
                Files.deleteIfExists(file);
        }
    }

    private void validateRevocation(RevocationRecord record, String fileKeyId) throws IOException {
        if (record == null || record.schemaVersion() != 1 || !fileKeyId.equals(record.keyId())
                || !record.keyId().matches(KEY_ID_PATTERN) || record.fingerprint() == null
                || !record.fingerprint().matches("[0-9a-f]{64}") || record.revokedAt() == null)
            throw new IOException("Invalid publisher revocation record " + fileKeyId);
        try { Instant.parse(record.revokedAt()); }
        catch (DateTimeParseException invalid) { throw new IOException("Invalid publisher revocation timestamp " + fileKeyId, invalid); }
        try { validateReason(record.reason()); }
        catch (IllegalArgumentException invalid) { throw new IOException("Invalid publisher revocation reason " + fileKeyId, invalid); }
    }

    private String keyIdFromFilename(String stem) throws IOException {
        String keyId;
        if (stem.contains("%")) {
            if (!stem.matches("(?:[a-z0-9_.-]|%3A)+")) throw new IOException("Invalid encoded publisher key filename " + stem);
            keyId = stem.replace("%3A", ":");
            if (!keyFileStem(keyId).equals(stem)) throw new IOException("Non-canonical publisher key filename " + stem);
        } else {
            keyId = stem;
        }
        if (!keyId.matches(KEY_ID_PATTERN)) throw new IOException("Invalid publisher key ID " + keyId);
        return keyId;
    }

    private String keyFileStem(String keyId) {
        return keyId.replace(":", "%3A");
    }

    private void requireKeyId(String keyId) {
        if (keyId == null || !keyId.matches(KEY_ID_PATTERN)) throw new IllegalArgumentException("Invalid publisher key ID");
    }

    private void requireFileAlias(String fileAlias) {
        if (fileAlias == null || !fileAlias.matches(FILE_ALIAS_PATTERN))
            throw new IllegalArgumentException("Public key file alias must be a bounded lowercase ID");
    }

    private String validateReason(String reason) {
        if (reason == null) throw new IllegalArgumentException("A revocation reason is required");
        String normalized = reason.strip();
        if (normalized.isEmpty() || normalized.length() > 256
                || normalized.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Revocation reason must contain 1..256 printable characters");
        return normalized;
    }

    private String fingerprint(PublicKey key) {
        return HexFormat.of().formatHex(sha256().digest(key.getEncoded()));
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 unavailable", impossible); }
    }

    private String pem(byte[] encoded) {
        String body = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(encoded);
        return "-----BEGIN PUBLIC KEY-----\n" + body + "\n-----END PUBLIC KEY-----\n";
    }

    static void writeNewAtomic(Path target, byte[] bytes) throws IOException {
        Path temporary = target.resolveSibling(target.getFileName() + "." + UUID.randomUUID() + ".tmp");
        rejectSymbolicOrMissingParent(target);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Publisher trust entry already exists");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
        }
        catch (AtomicMoveNotSupportedException failure) {
            try { Files.deleteIfExists(temporary); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw new IOException("Atomic publisher trust update unavailable", failure);
        } catch (IOException failure) {
            try { Files.deleteIfExists(temporary); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private static void rejectSymbolicOrMissingParent(Path file) throws IOException {
        if (Files.isSymbolicLink(file.getParent()) || Files.isSymbolicLink(file))
            throw new IOException("Publisher trust symlink rejected");
    }

    private void rejectSymbolicOrLargeFile(Path file, long maximumBytes) throws IOException {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || Files.size(file) > maximumBytes)
            throw new IOException("Publisher key or revocation file is missing, symbolic, or exceeds its size limit");
    }

    private byte[] readSmallFile(Path file) throws IOException {
        return readSmallFile(file, MAX_KEY_FILE_BYTES);
    }

    private byte[] readSmallFile(Path file, int maximumBytes) throws IOException {
        rejectSymbolicOrLargeFile(file, maximumBytes);
        try (var input = Files.newInputStream(file)) {
            byte[] bytes = input.readNBytes(maximumBytes + 1);
            if (bytes.length > maximumBytes) throw new IOException("Publisher trust file exceeds its size limit");
            return bytes;
        }
    }

    private <T> T withTrustLock(TrustAction<T> action) throws IOException {
        checkDirectoryIdentity();
        String active = ACTIVE_LOCK.get();
        if (active != null) {
            if (!active.equals(identity)) throw new IOException("Cannot nest a different publisher trust directory lock");
            return action.run();
        }
        // Share ownership across plugin classloaders. Reject foreign same-thread nesting before
        // opening another descriptor; closing it could release this JVM's existing POSIX lock.
        String threadKey = "dev.stargenesis.publishers.thread:" + Thread.currentThread().threadId();
        String token = UUID.randomUUID().toString();
        if (System.getProperties().putIfAbsent(threadKey, token) != null)
            throw new IOException("Cannot nest publisher trust access from another runtime");
        try {
            synchronized (monitor) {
                if (System.getProperties().putIfAbsent(processKey, token) != null)
                    throw new IOException("Publisher trust directory is already owned by another runtime in this JVM");
                try {
                    checkDirectoryIdentity();
                    Path lockFile = canonicalDirectory.resolve(".publisher.lock");
                    if (Files.exists(lockFile, LinkOption.NOFOLLOW_LINKS)
                            && !Files.isRegularFile(lockFile, LinkOption.NOFOLLOW_LINKS))
                        throw new IOException("Publisher trust lock must be a regular file");
                    try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE,
                            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                         FileLock ignored = channel.lock()) {
                        checkDirectoryIdentity();
                        ACTIVE_LOCK.set(identity);
                        try { return action.run(); }
                        finally { ACTIVE_LOCK.remove(); }
                    } catch (OverlappingFileLockException overlap) {
                        throw new IOException("Publisher trust directory is already locked", overlap);
                    }
                } finally { System.getProperties().remove(processKey, token); }
            }
        } finally { System.getProperties().remove(threadKey, token); }
    }

    private void checkDirectoryIdentity() throws IOException {
        checkDirectories();
        if (!canonicalDirectory.equals(directory.toRealPath()))
            throw new IOException("Publisher trust directory identity changed");
    }

    @FunctionalInterface
    private interface TrustAction<T> { T run() throws IOException; }

    private void checkDirectories() throws IOException {
        if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(inbox) || !Files.isDirectory(inbox, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Publisher trust directories must be regular directories");
    }

    private PublisherEntry entry(RevocationRecord record) {
        return new PublisherEntry(record.keyId(), false, record.fingerprint(), record.revokedAt(), record.reason());
    }

    private record RevocationRecord(int schemaVersion, String keyId, String fingerprint, String revokedAt, String reason) { }
    private record ReservedKey(String keyId, String fingerprint) { }
    private record HistoryMigration(int schemaVersion, int legacyRevocationCount, String legacyRevocationsHash,
                                    String migratedAt, List<ReservedKey> reservedKeys) {
        int capacity() { return legacyRevocationCount + reservedKeys.size(); }
    }
    private record Revocations(Map<String, RevocationRecord> records, String baselineHash) { }
    private record TrustState(Map<String, PublicKey> active, Map<String, RevocationRecord> revoked,
                              HistoryMigration history, String baselineHash) { }

    public record HistoryCapacity(boolean migrated, int revocationCapacity, int reservedKeys) { }

    @FunctionalInterface
    interface EntryWriter { void write(Path target, byte[] bytes) throws IOException; }

    public record PublisherEntry(String keyId, boolean trusted, String fingerprint, String revokedAt, String reason) { }
}
