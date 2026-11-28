package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

/** Atomically stores the small server-owned factory roster. */
final class FactoryOrganizationStore {
    private final FactoryStorage storage;
    private final Path checkpointPath;

    FactoryOrganizationStore(Path dataDirectory) {
        this(new FactoryStorage(dataDirectory));
    }

    FactoryOrganizationStore(FactoryStorage storage) {
        this.storage = java.util.Objects.requireNonNull(storage, "storage");
        checkpointPath = storage.dataDirectory().resolve("factory-organization-v1.checkpoint");
    }

    Optional<FactoryOrganization> load() throws IOException {
        if (!storage.checkDirectories(false, false)) return Optional.empty();
        Optional<byte[]> encoded = BoundedFileReader.readIfPresent(checkpointPath, 44,
                FactoryOrganizationCodec.MAX_ENCODED_BYTES, "Organization checkpoint file");
        if (encoded.isEmpty()) return Optional.empty();
        try {
            return Optional.of(FactoryOrganizationCodec.decode(encoded.orElseThrow()));
        } catch (IllegalArgumentException failure) {
            throw new IOException("Organization checkpoint failed validation", failure);
        }
    }

    void save(FactoryOrganization organization) throws IOException {
        byte[] encoded;
        try {
            encoded = FactoryOrganizationCodec.encode(organization);
        } catch (IllegalArgumentException failure) {
            throw new IOException("Organization checkpoint failed validation before save", failure);
        }
        storage.write(checkpointPath, encoded, true);
    }
}
