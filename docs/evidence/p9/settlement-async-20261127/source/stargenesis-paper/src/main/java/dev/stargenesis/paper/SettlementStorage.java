package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Objects;

/** Shared durable commit boundary for saga cursors and the decisions authorizing recovery. */
final class SettlementStorage {
    private final Path dataDirectory;
    private final FileOperations operations;
    private CommitUncertainException uncertainCommit;

    SettlementStorage(Path dataDirectory) { this(dataDirectory, new FileOperations()); }

    SettlementStorage(Path dataDirectory, FileOperations operations) {
        this.dataDirectory = dataDirectory.toAbsolutePath().normalize();
        this.operations = Objects.requireNonNull(operations, "operations");
        if (this.dataDirectory.getParent() == null)
            throw new IllegalArgumentException("Settlement storage requires an owned directory");
    }

    Path dataDirectory() { return dataDirectory; }

    synchronized void requireAvailable() throws CommitUncertainException {
        if (uncertainCommit != null) throw uncertainCommit;
    }

    synchronized boolean checkDirectory(Path directory, boolean create) throws IOException {
        requireAvailable(); requireDirectoryPath(directory);
        for (Path path : List.of(dataDirectory, directory)) {
            if (BoundedFileReader.isAbsent(path)) {
                if (!create) {
                    if (path.getParent() != null && !BoundedFileReader.isAbsent(path.getParent())) {
                        requireDirectory(path.getParent()); operations.forceDirectory(path.getParent());
                    }
                    return false;
                }
                if (path.equals(dataDirectory)) ensureParent(path.getParent());
                createDirectory(path);
            }
            requireDirectory(path);
            if (path.getParent() != null) operations.forceDirectory(path.getParent());
        }
        operations.forceDirectory(directory);
        return true;
    }

    synchronized void write(Path target, byte[] encoded, boolean replace) throws IOException {
        checkDirectory(target.getParent(), true);
        if (!BoundedFileReader.isAbsent(target)) {
            if (!Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile())
                throw new IOException("Settlement record is not a regular file");
            if (!replace) throw new IOException("Recovery decision already exists");
        }
        Path temporary = Files.createTempFile(target.getParent(), "settlement-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(encoded);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            try { operations.move(temporary, target, replace); }
            catch (AtomicMoveNotSupportedException failure) {
                throw new IOException("Settlement filesystem does not support atomic commit", failure);
            } catch (IOException | RuntimeException failure) { throw uncertain(target, failure); }
            try { operations.forceDirectory(target.getParent()); }
            catch (IOException | RuntimeException failure) { throw uncertain(target, failure); }
        } catch (IOException | RuntimeException | Error failure) {
            try { Files.deleteIfExists(temporary); }
            catch (IOException | RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private void requireDirectoryPath(Path path) {
        if (!List.of(dataDirectory.resolve("settlement-sagas"), dataDirectory.resolve("settlement-recovery")).contains(path))
            throw new IllegalArgumentException("Unknown settlement storage directory");
    }

    private void ensureParent(Path path) throws IOException {
        if (BoundedFileReader.isAbsent(path)) {
            if (path.getParent() != null) ensureParent(path.getParent());
            createDirectory(path);
        }
        requireDirectory(path);
        if (path.getParent() != null) operations.forceDirectory(path.getParent());
    }

    private static void createDirectory(Path path) throws IOException {
        try { Files.createDirectory(path); }
        catch (FileAlreadyExistsException concurrentCreator) { /* Validated without following links below. */ }
    }

    private static void requireDirectory(Path path) throws IOException {
        if (!Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory())
            throw new IOException("Settlement storage path is not a regular directory");
    }

    private CommitUncertainException uncertain(Path target, Throwable cause) {
        if (uncertainCommit == null) uncertainCommit = new CommitUncertainException(dataDirectory.relativize(target), cause);
        return uncertainCommit;
    }

    static class FileOperations {
        void forceDirectory(Path path) throws IOException {
            if (!path.getFileSystem().supportedFileAttributeViews().contains("posix")) return;
            try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                channel.force(true);
            } catch (UnsupportedOperationException failure) {
                throw new IOException("Settlement directory sync is unsupported", failure);
            }
        }

        void move(Path temporary, Path target, boolean replace) throws IOException {
            if (replace) Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            else Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
        }
    }

    static final class CommitUncertainException extends IOException {
        CommitUncertainException(Path target, Throwable cause) {
            super("Settlement storage is paused; commit result is uncertain (" + target + "). Repair storage and restart, "
                    + "then inspect the original saga and recovery decisions before retrying.", cause);
        }
    }
}
