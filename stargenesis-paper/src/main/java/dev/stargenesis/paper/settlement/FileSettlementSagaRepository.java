package dev.stargenesis.paper.settlement;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.stargenesis.integrations.SettlementSaga;
import dev.stargenesis.integrations.SettlementSagaRepository;
import dev.stargenesis.integrations.SettlementReview;
import dev.stargenesis.integrations.SettlementAuthorityBinding;
import dev.stargenesis.integrations.SettlementBindingMigration;
import dev.stargenesis.integrations.SettlementBindingMigrationSource;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.Objects;
import java.util.UUID;
import java.util.List;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;
import java.util.HexFormat;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.function.Supplier;

/** Durable player-saga snapshots using UUID-derived paths, strict JSON and optimistic revisions. */
public final class FileSettlementSagaRepository implements SettlementSagaRepository {
    public static final int SCHEMA_VERSION = 1;
    public static final int REVIEW_SCHEMA_VERSION = 2;
    public static final int AUTHORITY_SCHEMA_VERSION = 3;
    public static final int MIGRATION_SCHEMA_VERSION = 4;
    public static final long MAX_FILE_BYTES = 64 * 1024;
    private static final ThreadLocal<String> ACTIVE_LOCK = new ThreadLocal<>();

    private final Path directory;
    private final Path canonicalDirectory;
    private final String directoryIdentity;
    private final ObjectMapper mapper;
    private final SnapshotReader reader;

    public FileSettlementSagaRepository(Path directory) throws IOException {
        this(directory, FileSettlementSagaRepository::readSnapshot);
    }

    FileSettlementSagaRepository(Path directory, SnapshotReader reader) throws IOException {
        this.directory = directory.toAbsolutePath().normalize();
        this.reader = Objects.requireNonNull(reader, "reader");
        Files.createDirectories(this.directory);
        requireDirectory(this.directory);
        canonicalDirectory = this.directory.toRealPath();
        String name = canonicalDirectory.toString();
        directoryIdentity = java.io.File.separatorChar == '\\' ? name.toLowerCase(Locale.ROOT) : name;
        mapper = new ObjectMapper(JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(24)
                        .maxStringLength(4096).maxNumberLength(20).build()).build());
        mapper.enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS);
        mapper.disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
        mapper.disable(MapperFeature.ALLOW_COERCION_OF_SCALARS);
    }

    @Override public Optional<SettlementSaga> load(UUID sagaId) {
        return loadStored(sagaId).map(StoredState::saga);
    }

    @Override public List<SettlementReview> reviews(UUID sagaId) {
        return loadStored(sagaId).map(StoredState::reviews).orElse(List.of());
    }

    @Override public Optional<SettlementAuthorityBinding> authorityBinding(UUID sagaId) {
        return loadStored(sagaId).map(StoredState::authorityBinding);
    }

    @Override public Optional<SettlementBindingMigration> bindingMigration(UUID sagaId) {
        return loadStored(sagaId).map(StoredState::migration);
    }

    @Override public Optional<SettlementBindingMigrationSource> bindingMigrationSource(UUID sagaId) {
        return loadEnvelope(sagaId).map(FileSettlementSagaRepository::migrationSource);
    }

    /** One validated atomic envelope; does not acquire/create a saga lock or contact an asset provider. */
    public Optional<Inspection> inspect(UUID sagaId) {
        return loadStored(sagaId).map(stored -> new Inspection(stored.saga(), stored.reviews(),
                Optional.ofNullable(stored.authorityBinding()), Optional.ofNullable(stored.migration())));
    }

    public record Inspection(SettlementSaga saga, List<SettlementReview> reviews,
                             Optional<SettlementAuthorityBinding> authorityBinding,
                             Optional<SettlementBindingMigration> bindingMigration) {
        public Inspection(SettlementSaga saga, List<SettlementReview> reviews,
                          Optional<SettlementAuthorityBinding> authorityBinding) {
            this(saga, reviews, authorityBinding, Optional.empty());
        }

        public Inspection {
            Objects.requireNonNull(saga, "saga");
            reviews = List.copyOf(reviews);
            Objects.requireNonNull(authorityBinding, "authorityBinding");
            Objects.requireNonNull(bindingMigration, "bindingMigration");
            if (reviews.size() > SettlementReview.MAX_REVIEWS)
                throw new IllegalArgumentException("Settlement review history budget exhausted");
            if (bindingMigration.isPresent())
                new StoredState(saga, reviews, authorityBinding.orElse(null), bindingMigration.orElseThrow());
        }
    }

    private Optional<StoredState> loadStored(UUID sagaId) {
        return loadEnvelope(sagaId).map(LoadedState::stored);
    }

    private Optional<LoadedState> loadEnvelope(UUID sagaId) {
        Path file = path(sagaId);
        try {
            requireDirectoryIdentity();
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
            if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(file) > MAX_FILE_BYTES) throw new IOException("Saga file exceeds its regular-file budget");
            byte[] data = reader.read(file);
            if (data.length > MAX_FILE_BYTES) throw new IOException("Saga file exceeds its byte budget");
            var json = mapper.readTree(data);
            if (json == null || !json.isObject() || !json.path("schemaVersion").isIntegralNumber()
                    || !json.path("schemaVersion").canConvertToInt()) throw new IOException("Invalid saga schema");
            StoredState stored;
            if (json.path("schemaVersion").intValue() == SCHEMA_VERSION) {
                StoredSaga legacy = mapper.treeToValue(json, StoredSaga.class);
                stored = new StoredState(legacy.saga(), List.of(), null);
            } else if (json.path("schemaVersion").intValue() == REVIEW_SCHEMA_VERSION) {
                ReviewedSaga reviewed = mapper.treeToValue(json, ReviewedSaga.class);
                if (reviewed.reviews() == null || reviewed.reviews().isEmpty()) throw new IOException("Missing settlement review history");
                stored = new StoredState(reviewed.saga(), reviewed.reviews(), null);
            } else if (json.path("schemaVersion").intValue() == AUTHORITY_SCHEMA_VERSION) {
                requireAuthorityBindingTypes(json.path("authorityBinding"));
                BoundSaga bound = mapper.treeToValue(json, BoundSaga.class);
                if (bound.authorityBinding() == null) throw new IOException("Missing settlement authority binding");
                stored = new StoredState(bound.saga(), bound.reviews(), bound.authorityBinding());
            } else if (json.path("schemaVersion").intValue() == MIGRATION_SCHEMA_VERSION) {
                requireAuthorityBindingTypes(json.path("authorityBinding"));
                requireMigrationTypes(json.path("migration"));
                MigratedSaga migrated = mapper.treeToValue(json, MigratedSaga.class);
                stored = new StoredState(migrated.saga(), migrated.reviews(), migrated.authorityBinding(), migrated.migration());
            } else throw new IOException("Unsupported settlement schema");
            if (!sagaId.equals(stored.saga().request().sagaId())) throw new IOException("Saga file identity mismatch");
            return Optional.of(new LoadedState(stored, json.path("schemaVersion").intValue(), data));
        } catch (IOException | RuntimeException failure) {
            throw new SagaStorageException("Settlement saga failed integrity validation", failure);
        }
    }

    static byte[] readSnapshot(Path file) throws IOException {
        try (var input = Files.newInputStream(file)) { return input.readNBytes((int) MAX_FILE_BYTES + 1); }
    }

    @FunctionalInterface interface SnapshotReader { byte[] read(Path file) throws IOException; }

    private record LoadedState(StoredState stored, int schemaVersion, byte[] data) { }

    private static SettlementBindingMigrationSource migrationSource(LoadedState loaded) {
        var stored = loaded.stored();
        if (stored.authorityBinding() != null) throw new SagaStorageException("Settlement is already bound");
        try {
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(loaded.data()));
            return new SettlementBindingMigrationSource(loaded.schemaVersion(), hash, stored.saga(), stored.reviews());
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static void requireMigrationTypes(JsonNode migration) throws IOException {
        requireTextFields(migration.path("request"), "migrationId", "sagaId", "reviewer", "sourceSha256", "caseReference");
        requireAuthorityBindingTypes(migration.path("request").path("authorityBinding"));
        requireTextFields(migration.path("source"), "sha256");
        requireTextFields(migration.path("authorization"), "policyId", "evidenceId");
    }

    private static void requireTextFields(JsonNode node, String... fields) throws IOException {
        for (String field : fields) if (!node.path(field).isTextual())
            throw new IOException("Settlement migration " + field + " must be a JSON string");
    }

    private static void requireAuthorityBindingTypes(JsonNode binding) throws IOException {
        if (!binding.isObject()) throw new IOException("Invalid settlement authority binding");
        for (String asset : List.of("credits", "item")) {
            JsonNode domain = binding.path(asset);
            // Jackson can coerce numeric tokens to strings even with scalar coercion disabled.
            // An exact authority identifier must have been stored as a JSON string originally.
            if (!domain.isObject() || !domain.path("assetAuthorityId").isTextual()
                    || !domain.path("idempotencyHistoryId").isTextual())
                throw new IOException("Settlement authority identifiers must be JSON strings");
        }
    }

    @Override public SettlementSaga create(SettlementSaga saga) {
        saga.requireInitial();
        UUID sagaId = saga.request().sagaId();
        return withExclusiveSaga(sagaId, () -> {
            if (load(sagaId).isPresent()) throw new SagaStorageException("Settlement saga already exists");
            write(new StoredState(saga, List.of(), null));
            return saga;
        });
    }

    @Override public SettlementSaga createBound(SettlementSaga saga, SettlementAuthorityBinding authorityBinding) {
        Objects.requireNonNull(authorityBinding, "authorityBinding");
        saga.requireInitial();
        UUID sagaId = saga.request().sagaId();
        return withExclusiveSaga(sagaId, () -> {
            // Never adopt a binding for an old record or replace a different original binding.
            if (loadStored(sagaId).isPresent()) throw new SagaStorageException("Settlement saga already exists");
            write(new StoredState(saga, List.of(), authorityBinding));
            return saga;
        });
    }

    @Override public SettlementSaga replace(SettlementSaga updated, long expectedRevision) {
        UUID sagaId = updated.request().sagaId();
        return withExclusiveSaga(sagaId, () -> {
            StoredState stored = loadStored(sagaId)
                    .orElseThrow(() -> new SagaStorageException("Settlement saga does not exist"));
            SettlementSaga previous = stored.saga();
            if (previous.revision() != expectedRevision || updated.revision() != Math.addExact(expectedRevision, 1))
                throw new SagaStorageException("Settlement saga revision conflict");
            updated.requireSuccessorOf(previous);
            write(new StoredState(updated, stored.reviews(), stored.authorityBinding(), stored.migration()));
            return updated;
        });
    }

    @Override public SettlementReview commitReview(SettlementReview review) {
        Objects.requireNonNull(review, "review");
        return withExclusiveSaga(review.request().sagaId(), () -> {
            var stored = loadStored(review.request().sagaId())
                    .orElseThrow(() -> new SagaStorageException("Settlement saga does not exist"));
            for (var existing : stored.reviews()) {
                if (!existing.request().reviewId().equals(review.request().reviewId())) continue;
                if (!existing.equals(review)) throw new SagaStorageException("Settlement review ID conflict");
                return existing;
            }
            if (!stored.saga().equals(review.before())) throw new SagaStorageException("Settlement review snapshot conflict");
            var history = new ArrayList<>(stored.reviews());
            history.add(review);
            write(new StoredState(review.after(), history, stored.authorityBinding(), stored.migration()));
            return review;
        });
    }

    @Override public SettlementBindingMigration commitBindingMigration(SettlementBindingMigration migration) {
        Objects.requireNonNull(migration, "migration");
        UUID sagaId = migration.request().sagaId();
        return withExclusiveSaga(sagaId, () -> {
            var loaded = loadEnvelope(sagaId).orElseThrow(() -> new SagaStorageException("Settlement saga does not exist"));
            var stored = loaded.stored();
            if (stored.migration() != null) {
                if (!stored.migration().equals(migration)) throw new SagaStorageException("Settlement binding migration conflict");
                return stored.migration();
            }
            if (!migrationSource(loaded).equals(migration.source()))
                throw new SagaStorageException("Settlement migration source changed");
            write(new StoredState(stored.saga(), stored.reviews(), migration.request().authorityBinding(), migration));
            return migration;
        });
    }

    @Override public <T> T withExclusiveSaga(UUID sagaId, Supplier<T> action) {
        Objects.requireNonNull(sagaId, "sagaId");
        Objects.requireNonNull(action, "action");
        try { requireDirectoryIdentity(); }
        catch (IOException failure) { throw new SagaStorageException("Could not lock settlement saga", failure); }
        String identity = directoryIdentity + ":" + sagaId;
        String active = ACTIVE_LOCK.get();
        if (active != null) {
            if (!active.equals(identity)) throw new IllegalStateException("Cannot nest a different settlement saga lock");
            return action.get();
        }
        // The thread reservation is visible across plugin classloaders. Reject foreign reentry before
        // taking any other monitor or opening a descriptor (closing it can drop an existing POSIX lock).
        var reservations = System.getProperties();
        String threadKey = "dev.stargenesis.settlement.activeThread:" + Thread.currentThread().threadId();
        String token = UUID.randomUUID().toString();
        if (reservations.putIfAbsent(threadKey, token) != null)
            throw new SagaStorageException("Cannot nest settlement execution from another runtime");
        try {
            // Share the exact saga monitor across classloaders without retaining a map of historical
            // UUIDs. Different directories/sagas remain independent even when hashes collide.
            Object monitor = ("dev.stargenesis.settlement.saga:" + identity).intern();
            synchronized (monitor) {
                requireDirectoryIdentity();
                Path lockFile = canonicalDirectory.resolve(sagaId + ".lock");
                if (Files.exists(lockFile, LinkOption.NOFOLLOW_LINKS)
                        && !Files.isRegularFile(lockFile, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Settlement saga lock is not a regular file");
                try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                     FileLock ignored = channel.lock()) {
                    ACTIVE_LOCK.set(identity);
                    try { return action.get(); }
                    finally { ACTIVE_LOCK.remove(); }
                } catch (OverlappingFileLockException overlap) {
                    throw new IOException("Settlement saga is already locked", overlap);
                }
            }
        } catch (IOException failure) {
            throw new SagaStorageException("Could not lock settlement saga", failure);
        } finally { reservations.remove(threadKey, token); }
    }

    private void requireDirectoryIdentity() throws IOException {
        requireDirectory(directory);
        if (!canonicalDirectory.equals(directory.toRealPath()))
            throw new IOException("Settlement saga directory identity changed");
    }

    private static void requireDirectory(Path path) throws IOException {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path))
            throw new IOException("Settlement saga root is not a regular directory");
    }

    private void write(StoredState stored) {
        SettlementSaga saga = stored.saga();
        Path file = path(saga.request().sagaId());
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Object envelope = stored.migration() != null
                    ? new MigratedSaga(MIGRATION_SCHEMA_VERSION, saga, stored.authorityBinding(), stored.reviews().size(), stored.reviews(), stored.migration())
                    : stored.authorityBinding() != null
                    ? new BoundSaga(AUTHORITY_SCHEMA_VERSION, saga, stored.authorityBinding(), stored.reviews().size(), stored.reviews())
                    : stored.reviews().isEmpty() ? new StoredSaga(SCHEMA_VERSION, saga)
                    : new ReviewedSaga(REVIEW_SCHEMA_VERSION, saga, stored.reviews());
            byte[] data = mapper.writeValueAsBytes(envelope);
            if (data.length > MAX_FILE_BYTES) throw new IOException("Settlement saga exceeds 64 KiB");
            if (Files.isSymbolicLink(file) || Files.isSymbolicLink(temporary))
                throw new IOException("Settlement saga symlink path rejected");
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                var buffer = java.nio.ByteBuffer.wrap(data);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException failure) {
            try { Files.deleteIfExists(temporary); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw new SagaStorageException("Atomic settlement saga persistence unavailable", failure);
        } catch (IOException failure) {
            throw new SagaStorageException("Could not persist settlement saga", failure);
        }
    }

    private Path path(UUID sagaId) {
        if (sagaId == null) throw new IllegalArgumentException("Missing settlement saga ID");
        return canonicalDirectory.resolve(sagaId + ".settlement.json");
    }

    public record StoredSaga(int schemaVersion, SettlementSaga saga) { }
    public record ReviewedSaga(int schemaVersion, SettlementSaga saga, List<SettlementReview> reviews) { }
    public record BoundSaga(int schemaVersion, SettlementSaga saga, SettlementAuthorityBinding authorityBinding,
                            int reviewCount, List<SettlementReview> reviews) {
        public BoundSaga {
            Objects.requireNonNull(saga, "saga");
            Objects.requireNonNull(authorityBinding, "authorityBinding");
            reviews = List.copyOf(reviews);
            if (schemaVersion != AUTHORITY_SCHEMA_VERSION || reviewCount < 0 || reviewCount > SettlementReview.MAX_REVIEWS
                    || reviewCount != reviews.size() || reviewCount == 0
                    && (saga.reason().equals("REVIEW_UNRESOLVED") || saga.reason().equals("RECONCILED_BY_REVIEW")))
                throw new IllegalArgumentException("Bound settlement review history is incomplete");
        }
    }

    public record MigratedSaga(int schemaVersion, SettlementSaga saga, SettlementAuthorityBinding authorityBinding,
                               int reviewCount, List<SettlementReview> reviews, SettlementBindingMigration migration) {
        public MigratedSaga {
            if (schemaVersion != MIGRATION_SCHEMA_VERSION) throw new IllegalArgumentException("Invalid migration envelope schema");
            Objects.requireNonNull(migration, "migration");
            reviews = List.copyOf(reviews);
            new BoundSaga(AUTHORITY_SCHEMA_VERSION, saga, authorityBinding, reviewCount, reviews);
        }
    }

    private record StoredState(SettlementSaga saga, List<SettlementReview> reviews,
                               SettlementAuthorityBinding authorityBinding, SettlementBindingMigration migration) {
        private StoredState(SettlementSaga saga, List<SettlementReview> reviews, SettlementAuthorityBinding authorityBinding) {
            this(saga, reviews, authorityBinding, null);
        }

        private StoredState {
            Objects.requireNonNull(saga, "saga");
            reviews = List.copyOf(reviews);
            if (reviews.size() > SettlementReview.MAX_REVIEWS) throw new IllegalArgumentException("Settlement review history budget exhausted");
            var identifiers = new HashSet<UUID>();
            var earlier = new ArrayList<SettlementReview>();
            SettlementReview previous = null;
            for (var review : reviews) {
                if (!review.before().request().equals(saga.request()) || !review.before().permit().equals(saga.permit())
                        || !identifiers.add(review.request().reviewId())) throw new IllegalArgumentException("Settlement review identity mismatch");
                if (!review.previouslyApplied().equals(SettlementReview.previouslyApplied(review.before(), earlier)))
                    throw new IllegalArgumentException("Settlement review discards previously applied operation evidence");
                if (previous != null) {
                    if (review.logicalTick() < previous.logicalTick()) throw new IllegalArgumentException("Settlement review clock moved backwards");
                    requireSameOrSuccessor(review.before(), previous.after());
                }
                previous = review;
                earlier.add(review);
            }
            if (previous != null) requireSameOrSuccessor(saga, previous.after());
            if (migration != null) {
                var source = migration.source();
                new StoredState(source.saga(), source.reviews(), null);
                if (!migration.request().authorityBinding().equals(authorityBinding)
                        || reviews.size() < source.reviews().size()
                        || !reviews.subList(0, source.reviews().size()).equals(source.reviews()))
                    throw new IllegalArgumentException("Settlement migration binding or original review history changed");
                var checkpoint = source.saga();
                for (var review : reviews.subList(source.reviews().size(), reviews.size())) {
                    requireOrdinaryProgress(review.before(), checkpoint);
                    if (review.logicalTick() < migration.logicalTick())
                        throw new IllegalArgumentException("Settlement review predates binding migration");
                    checkpoint = review.after();
                }
                requireOrdinaryProgress(saga, checkpoint);
            }
        }

        /** At most three ordinary transitions exist between checkpoints; reviews are validated separately. */
        private static void requireOrdinaryProgress(SettlementSaga next, SettlementSaga previous) {
            if (!ordinaryProgress(next, previous))
                throw new IllegalArgumentException("Settlement state does not descend from the migration source");
        }

        private static boolean ordinaryProgress(SettlementSaga next, SettlementSaga previous) {
            if (next.equals(previous)) return true;
            if (!next.request().equals(previous.request()) || !next.permit().equals(previous.permit())
                    || next.schemaVersion() != previous.schemaVersion() || next.revision() <= previous.revision()
                    || next.revision() - previous.revision() > 3) return false;
            if (next.revision() - previous.revision() == 1) {
                try { next.requireSuccessorOf(previous); return true; }
                catch (IllegalArgumentException invalid) { return false; }
            }
            for (var state : SettlementSaga.State.values()) {
                var step = new SettlementSaga(previous.schemaVersion(), previous.request(), previous.permit(), state,
                        previous.revision() + 1, "");
                try { step.requireSuccessorOf(previous); }
                catch (IllegalArgumentException invalid) { continue; }
                if (ordinaryProgress(next, step)) return true;
            }
            return false;
        }

        private static void requireSameOrSuccessor(SettlementSaga next, SettlementSaga previous) {
            if (!next.equals(previous)) next.requireSuccessorOf(previous);
        }
    }

    public static final class SagaStorageException extends RuntimeException {
        public SagaStorageException(String message) { super(message); }
        public SagaStorageException(String message, Throwable cause) { super(message, cause); }
    }
}
