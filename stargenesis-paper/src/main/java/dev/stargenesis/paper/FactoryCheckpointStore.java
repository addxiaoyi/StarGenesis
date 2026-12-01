package dev.stargenesis.paper;

import dev.stargenesis.sim.FactoryCheckpoint;
import dev.stargenesis.sim.FactoryCheckpointCodec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.function.Function;

/** Bounded server checkpoint storage that only exposes complete atomic replacements. */
final class FactoryCheckpointStore {
    private final FactoryStorage storage;
    private final Path checkpointPath;
    private final FileSizeReader fileSizeReader;

    FactoryCheckpointStore(Path dataDirectory) {
        this(new FactoryStorage(dataDirectory), Files::size);
    }

    FactoryCheckpointStore(Path dataDirectory, AtomicFileReplacer fileReplacer) {
        this(dataDirectory, Files::size, fileReplacer);
    }

    FactoryCheckpointStore(Path dataDirectory, FileSizeReader fileSizeReader) {
        this(new FactoryStorage(dataDirectory), fileSizeReader);
    }

    FactoryCheckpointStore(Path dataDirectory, FileSizeReader fileSizeReader, AtomicFileReplacer fileReplacer) {
        this(new FactoryStorage(dataDirectory, replacing(fileReplacer)), fileSizeReader);
    }

    FactoryCheckpointStore(FactoryStorage storage) {
        this(storage, Files::size);
    }

    private FactoryCheckpointStore(FactoryStorage storage, FileSizeReader fileSizeReader) {
        this.storage = java.util.Objects.requireNonNull(storage, "storage");
        checkpointPath = storage.dataDirectory().resolve("factory-v1.checkpoint");
        this.fileSizeReader = java.util.Objects.requireNonNull(fileSizeReader, "fileSizeReader");
    }

    Optional<FactoryCheckpoint> load() throws IOException {
        return load(FactoryCheckpointCodec::decode);
    }

    Optional<FactoryCheckpointCodec.DecodedCheckpoint> loadForEncoding() throws IOException {
        return load(FactoryCheckpointCodec::decodeForEncoding);
    }

    private <T> Optional<T> load(Function<byte[], T> decoder) throws IOException {
        if (!storage.checkDirectories(false, false)) return Optional.empty();
        Optional<byte[]> encoded = BoundedFileReader.readIfPresent(checkpointPath, 8,
                FactoryCheckpointCodec.MAX_ENCODED_BYTES, "Factory checkpoint file", fileSizeReader::size);
        if (encoded.isEmpty()) return Optional.empty();
        try {
            return Optional.of(decoder.apply(encoded.orElseThrow()));
        } catch (IllegalArgumentException failure) {
            throw new IOException("Factory checkpoint failed validation", failure);
        }
    }

    void save(FactoryCheckpoint checkpoint) throws IOException {
        byte[] encoded;
        try {
            encoded = FactoryCheckpointCodec.encode(checkpoint);
        } catch (IllegalArgumentException failure) {
            throw new IOException("Factory checkpoint failed validation before save", failure);
        }
        saveEncoded(encoded);
    }

    /** Saves the complete encoding produced by the current command transaction. */
    void saveEncoded(byte[] encoded) throws IOException {
        storage.write(checkpointPath, encoded, true);
    }

    static FactoryStorage.FileOperations replacing(AtomicFileReplacer replacer) {
        java.util.Objects.requireNonNull(replacer, "replacer");
        return new FactoryStorage.FileOperations() {
            @Override void move(Path temporary, Path target, boolean replace) throws IOException {
                replacer.replace(temporary, target);
            }
        };
    }

    @FunctionalInterface
    interface AtomicFileReplacer {
        void replace(Path temporary, Path target) throws IOException;
    }

    @FunctionalInterface
    interface FileSizeReader {
        long size(Path path) throws IOException;
    }
}
