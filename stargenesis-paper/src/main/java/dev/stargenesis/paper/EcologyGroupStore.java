package dev.stargenesis.paper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

final class EcologyGroupStore {
    private final Path directory;

    EcologyGroupStore(Path dataDirectory) {
        directory = dataDirectory.resolve("ecology-groups").toAbsolutePath().normalize();
    }

    synchronized List<EcologyGroupRecord> loadAll() throws IOException {
        if (BoundedFileReader.isAbsent(directory)) return List.of();
        requireDirectory();
        List<Path> paths;
        try (Stream<Path> files = Files.list(directory)) {
            paths = files.filter(path -> path.getFileName().toString().matches(
                            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.eco"))
                    .limit(EcologyGroupCodec.MAX_GROUPS + 1L)
                    .sorted(Comparator.comparing(path -> path.getFileName().toString())).toList();
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        }
        if (paths.size() > EcologyGroupCodec.MAX_GROUPS)
            throw new IOException("Ecology group directory exceeds its finite group limit");
        List<EcologyGroupRecord> groups = new ArrayList<>();
        for (Path path : paths) groups.add(read(path));
        return List.copyOf(groups);
    }

    synchronized void save(EcologyGroupRecord group) throws IOException {
        Files.createDirectories(directory);
        requireDirectory();
        Path target = path(group.id());
        if (BoundedFileReader.isAbsent(target)) {
            try (Stream<Path> files = Files.list(directory)) {
                long count = files.filter(candidate -> candidate.getFileName().toString().endsWith(".eco"))
                        .limit(EcologyGroupCodec.MAX_GROUPS + 1L).count();
                if (count >= EcologyGroupCodec.MAX_GROUPS)
                    throw new IOException("Ecology server group limit reached");
            } catch (UncheckedIOException failure) {
                throw failure.getCause();
            }
        } else requireRegularFile(target);
        byte[] encoded;
        try {
            encoded = EcologyGroupCodec.encode(group);
        } catch (IllegalArgumentException failure) {
            throw new IOException("Ecology group checkpoint failed validation before save", failure);
        }
        Path temporary = Files.createTempFile(directory, "ecology-group-v1-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(encoded);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException failure) {
                throw new IOException("Ecology group filesystem does not support atomic replacement", failure);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    synchronized void delete(UUID id) throws IOException {
        if (BoundedFileReader.isAbsent(directory)) return;
        requireDirectory();
        Path target = path(id);
        if (BoundedFileReader.isAbsent(target)) return;
        requireRegularFile(target);
        Files.delete(target);
    }

    synchronized Optional<EcologyGroupRecord> load(UUID id) throws IOException {
        if (BoundedFileReader.isAbsent(directory)) return Optional.empty();
        requireDirectory();
        Path target = path(id);
        if (BoundedFileReader.isAbsent(target)) return Optional.empty();
        return Optional.of(read(target));
    }

    private EcologyGroupRecord read(Path path) throws IOException {
        try {
            byte[] encoded = BoundedFileReader.readIfPresent(path, 73, EcologyGroupCodec.MAX_ENCODED_BYTES,
                    "Ecology group checkpoint").orElseThrow(() -> new IOException("Ecology group checkpoint disappeared"));
            EcologyGroupRecord group = EcologyGroupCodec.decode(encoded);
            if (!path.getFileName().toString().equals(group.id() + ".eco"))
                throw new IOException("Ecology group checkpoint identity does not match its path");
            return group;
        } catch (IllegalArgumentException failure) {
            throw new IOException("Cannot restore ecology group checkpoint " + path.getFileName(), failure);
        }
    }

    private void requireDirectory() throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Ecology group checkpoint path is not a directory");
    }

    private static void requireRegularFile(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Ecology group checkpoint is not a regular file");
    }

    private Path path(UUID id) {
        return directory.resolve(id + ".eco").normalize();
    }
}
