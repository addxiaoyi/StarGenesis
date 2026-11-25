package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Optional;

/** Distinguishes absent records from unreadable ones and bounds reads even after a size change. */
final class BoundedFileReader {
    private BoundedFileReader() { }

    static boolean isAbsent(Path path) throws IOException {
        return attributes(path).isEmpty();
    }

    static Optional<byte[]> readIfPresent(Path path, int minimumBytes, int maximumBytes, String description)
            throws IOException {
        return readIfPresent(path, minimumBytes, maximumBytes, description, Files::size);
    }

    static Optional<byte[]> readIfPresent(Path path, int minimumBytes, int maximumBytes, String description,
                                         FileSizeReader sizeReader) throws IOException {
        Optional<BasicFileAttributes> attributes = attributes(path);
        if (attributes.isEmpty()) return Optional.empty();
        if (!attributes.orElseThrow().isRegularFile())
            throw new IOException(description + " is not a regular file");
        checkSize(attributes.orElseThrow().size(), minimumBytes, maximumBytes, description);
        checkSize(sizeReader.size(path), minimumBytes, maximumBytes, description);
        // Disappearance after the initial lookup is an error, not an empty store. NOFOLLOW_LINKS
        // also rejects a final-component symlink substituted between lookup and open.
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            checkSize(channel.size(), minimumBytes, maximumBytes, description);
            byte[] encoded = Channels.newInputStream(channel).readNBytes(maximumBytes + 1);
            checkSize(encoded.length, minimumBytes, maximumBytes, description);
            return Optional.of(encoded);
        }
    }

    private static Optional<BasicFileAttributes> attributes(Path path) throws IOException {
        try {
            return Optional.of(Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS));
        } catch (NoSuchFileException absent) {
            return Optional.empty();
        }
    }

    private static void checkSize(long size, int minimumBytes, int maximumBytes, String description)
            throws IOException {
        if (size < minimumBytes || size > maximumBytes)
            throw new IOException(description + " size is outside the finite bounds");
    }

    @FunctionalInterface
    interface FileSizeReader {
        long size(Path path) throws IOException;
    }
}
