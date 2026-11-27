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
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Durable immutable design records; each catalog or review queue owns its independent pause. */
final class DesignStorage {
    private final Path root;
    private final String label;
    private final FileOperations operations;
    private CommitUncertainException uncertainCommit;

    DesignStorage(Path root, String label) { this(root, label, new FileOperations()); }

    DesignStorage(Path root, String label, FileOperations operations) {
        this.root = root.toAbsolutePath().normalize();
        this.label = Objects.requireNonNull(label, "label");
        this.operations = Objects.requireNonNull(operations, "operations");
        if (this.root.getParent() == null) throw new IllegalArgumentException("Design storage requires an owned directory");
    }

    Path root() { return root; }

    synchronized void requireAvailable() throws CommitUncertainException {
        if (uncertainCommit != null) throw uncertainCommit;
    }

    synchronized boolean check(Path leaf, boolean create) throws IOException {
        requireAvailable(); requireWithinRoot(leaf);
        List<Path> paths = new ArrayList<>(List.of(root.getParent(), root));
        if (!root.equals(leaf)) {
            Path path = root;
            for (Path component : root.relativize(leaf)) { path = path.resolve(component); paths.add(path); }
        }
        for (Path path : paths) {
            if (BoundedFileReader.isAbsent(path)) {
                if (!create) {
                    if (path.getParent() != null && !BoundedFileReader.isAbsent(path.getParent())) {
                        requireDirectory(path.getParent()); operations.forceDirectory(path.getParent());
                    }
                    return false;
                }
                if (path.equals(root.getParent()) && path.getParent() != null) ensureParent(path.getParent());
                createDirectory(path);
            }
            requireDirectory(path);
            if (path.getParent() != null) operations.forceDirectory(path.getParent());
        }
        operations.forceDirectory(leaf);
        return true;
    }

    synchronized void writeImmutable(Path target, byte[] encoded) throws IOException {
        requireAvailable(); requireWithinRoot(target.getParent());
        check(target.getParent(), true);
        if (!BoundedFileReader.isAbsent(target)) throw new IOException(label + " record already exists");
        Path temporary = Files.createTempFile(target.getParent(), "design-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(encoded);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            try { operations.move(temporary, target); }
            catch (AtomicMoveNotSupportedException failure) {
                throw new IOException(label + " filesystem does not support atomic publication", failure);
            } catch (IOException | RuntimeException failure) { throw uncertain("publication", failure); }
            try { operations.forceDirectory(target.getParent()); }
            catch (IOException | RuntimeException failure) { throw uncertain("publication", failure); }
        } catch (IOException | RuntimeException | Error failure) {
            try { Files.deleteIfExists(temporary); }
            catch (IOException | RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    synchronized void remove(Path target) throws IOException {
        requireAvailable(); requireWithinRoot(target.getParent());
        if (!check(target.getParent(), false) || BoundedFileReader.isAbsent(target)) return;
        if (!Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile())
            throw new IOException(label + " record is not a regular file");
        target.getFileSystem().provider().checkAccess(target.getParent(), AccessMode.WRITE);
        try { operations.remove(target); }
        catch (IOException | RuntimeException failure) { throw uncertain("pending cleanup", failure); }
        try { operations.forceDirectory(target.getParent()); }
        catch (IOException | RuntimeException failure) { throw uncertain("pending cleanup", failure); }
    }

    private void requireWithinRoot(Path path) throws IOException {
        if (!path.isAbsolute() || !path.normalize().equals(path) || !path.startsWith(root))
            throw new IOException("Design record is outside its storage directory");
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
            throw new IOException(label + " path is not a regular directory");
    }

    private CommitUncertainException uncertain(String operation, Throwable cause) {
        if (uncertainCommit == null) uncertainCommit = new CommitUncertainException(label, operation, cause);
        return uncertainCommit;
    }

    static class FileOperations {
        void forceDirectory(Path path) throws IOException {
            if (!path.getFileSystem().supportedFileAttributeViews().contains("posix")) return;
            try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                channel.force(true);
            } catch (UnsupportedOperationException failure) {
                throw new IOException("Design directory sync is unsupported", failure);
            }
        }
        void move(Path temporary, Path target) throws IOException { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE); }
        void remove(Path target) throws IOException { Files.delete(target); }
    }

    static final class CommitUncertainException extends IOException {
        CommitUncertainException(String label, String operation, Throwable cause) {
            super(label + " storage is paused; " + operation + " result is uncertain. Repair storage and restart, "
                    + "then inspect the original candidate, decision or artifact before retrying.", cause);
        }
    }
}
