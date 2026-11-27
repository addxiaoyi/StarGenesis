package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessMode;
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

/** Directory durability and fail-closed fencing for each independent trust registry. */
final class TrustStorage {
    enum Kind {
        PUBLISHER("design-trust", "Publisher"), REVIEWER("arena-review-trust", "Arena reviewer");
        final String directory, label;
        Kind(String directory, String label) { this.directory = directory; this.label = label; }
    }
    private final Path dataDirectory;
    private final Path directory;
    private final Kind kind;
    private final FileOperations operations;
    private CommitUncertainException uncertainCommit;

    TrustStorage(Path dataDirectory, Kind kind) { this(dataDirectory, kind, new FileOperations()); }

    TrustStorage(Path dataDirectory, Kind kind, FileOperations operations) {
        this.kind = Objects.requireNonNull(kind, "kind");
        this.dataDirectory = dataDirectory.toAbsolutePath().normalize();
        directory = this.dataDirectory.resolve(kind.directory);
        this.operations = Objects.requireNonNull(operations, "operations");
    }

    Path directory(Kind expected) {
        if (expected != kind) throw new IllegalArgumentException("Wrong trust registry storage");
        return directory;
    }

    synchronized void requireAvailable() throws CommitUncertainException {
        if (uncertainCommit != null) throw uncertainCommit;
    }

    synchronized boolean check(boolean create) throws IOException {
        requireAvailable();
        for (Path path : List.of(dataDirectory, directory)) {
            if (BoundedFileReader.isAbsent(path)) {
                if (!create) {
                    if (path.getParent() != null && !BoundedFileReader.isAbsent(path.getParent())) {
                        requireDirectory(path.getParent()); operations.forceDirectory(path.getParent());
                    }
                    return false;
                }
                if (path.equals(dataDirectory) && path.getParent() != null) ensureParent(path.getParent());
                createDirectory(path);
            }
            requireDirectory(path);
            if (path.getParent() != null) operations.forceDirectory(path.getParent());
        }
        operations.forceDirectory(directory);
        return true;
    }

    synchronized void write(Path target, byte[] encoded) throws IOException {
        requireAvailable(); requireTarget(target);
        Path temporary = Files.createTempFile(directory, "trust-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(encoded);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            try { operations.move(temporary, target); }
            catch (AtomicMoveNotSupportedException failure) {
                throw new IOException(kind.label + " trust directory does not support atomic replacement", failure);
            } catch (IOException | RuntimeException failure) { throw uncertain("write", failure); }
            try { operations.forceDirectory(directory); }
            catch (IOException | RuntimeException failure) { throw uncertain("write", failure); }
        } catch (IOException | RuntimeException | Error failure) {
            try { Files.deleteIfExists(temporary); }
            catch (IOException | RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    synchronized void remove(Path target) throws IOException {
        requireAvailable(); requireTarget(target);
        directory.getFileSystem().provider().checkAccess(directory, AccessMode.WRITE);
        try { operations.remove(target); }
        catch (IOException | RuntimeException failure) { throw uncertain("revocation", failure); }
        try { operations.forceDirectory(directory); }
        catch (IOException | RuntimeException failure) { throw uncertain("revocation", failure); }
    }

    private void requireTarget(Path target) throws IOException {
        if (!target.getParent().equals(directory)) throw new IOException("Trust record is outside its registry");
        if (!BoundedFileReader.isAbsent(target)
                && !Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile())
            throw new IOException(kind.label + " trust record is not a regular file");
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

    private void requireDirectory(Path path) throws IOException {
        if (!Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory())
            throw new IOException(kind.label + " trust path is not a directory");
    }

    private CommitUncertainException uncertain(String operation, Throwable cause) {
        if (uncertainCommit == null) uncertainCommit = new CommitUncertainException(kind.label, operation, cause);
        return uncertainCommit;
    }

    static class FileOperations {
        void forceDirectory(Path path) throws IOException {
            if (!path.getFileSystem().supportedFileAttributeViews().contains("posix")) return;
            try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                channel.force(true);
            } catch (UnsupportedOperationException failure) {
                throw new IOException("Trust directory sync is unsupported", failure);
            }
        }
        void move(Path temporary, Path target) throws IOException {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
        void remove(Path target) throws IOException { Files.delete(target); }
    }

    static final class CommitUncertainException extends IOException {
        CommitUncertainException(String label, String operation, Throwable cause) {
            super(label + " trust storage is paused; " + operation
                    + " result is uncertain. Repair storage and restart, then verify the original key pin or revocation.", cause);
        }
    }
}
