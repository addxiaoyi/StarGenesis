package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Optional;

/** Atomically stores the small server-owned factory roster. */
final class FactoryOrganizationStore {
    private final Path dataDirectory;
    private final Path checkpointPath;

    FactoryOrganizationStore(Path dataDirectory) {
        this.dataDirectory = dataDirectory.toAbsolutePath().normalize();
        checkpointPath = this.dataDirectory.resolve("factory-organization-v1.checkpoint");
    }

    Optional<FactoryOrganization> load() throws IOException {
        if (!FactoryStoragePaths.checkDirectories(dataDirectory, false, false)) return Optional.empty();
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
        FactoryStoragePaths.checkDirectories(dataDirectory, false, true);
        FactoryStoragePaths.requireReplaceableRecord(checkpointPath);
        Path temporary = Files.createTempFile(checkpointPath.getParent(), "factory-organization-v1-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(encoded);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            try {
                Files.move(temporary, checkpointPath, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException failure) {
                throw new IOException("Organization checkpoint filesystem does not support atomic replacement", failure);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
