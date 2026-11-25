package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;

/** Checks the relay's owned directory components before outbox operations. */
final class RelayStoragePaths {
    private final List<Path> directories;

    RelayStoragePaths(Path dataDirectory, String relayName) {
        if (!List.of("protocol-relay", "factory-relay", "arena-relay").contains(relayName))
            throw new IllegalArgumentException("Unknown relay storage directory");
        Path data = dataDirectory.toAbsolutePath().normalize();
        Path relay = data.resolve(relayName);
        directories = List.of(data, relay, relay.resolve("outbox"));
    }

    Path outbox() { return directories.getLast(); }

    void ensureDirectories() throws IOException {
        for (Path directory : directories) {
            if (BoundedFileReader.isAbsent(directory)) Files.createDirectories(directory);
            if (!Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory())
                throw new IOException("Relay storage path is not a regular directory");
        }
    }

    static boolean removeRecord(Path path) throws IOException {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException absent) {
            return false;
        }
        if (!attributes.isRegularFile()) throw new IOException("Relay outbox record is not a regular file");
        return Files.deleteIfExists(path);
    }
}
