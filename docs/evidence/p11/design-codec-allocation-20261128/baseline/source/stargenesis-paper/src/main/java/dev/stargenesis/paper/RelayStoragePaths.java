package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Objects;

/** Durable namespace and commit boundaries shared by the three relay outboxes. */
final class RelayStoragePaths {
    private final List<Path> directories;
    private final String relayName;
    private final FileOperations operations;
    private volatile CommitUncertainException uncertainCommit;

    RelayStoragePaths(Path dataDirectory, String relayName) {
        this(dataDirectory, relayName, new FileOperations());
    }

    RelayStoragePaths(Path dataDirectory, String relayName, FileOperations operations) {
        if (!List.of("protocol-relay", "factory-relay", "arena-relay").contains(relayName))
            throw new IllegalArgumentException("Unknown relay storage directory");
        this.relayName = relayName;
        this.operations = Objects.requireNonNull(operations, "operations");
        Path data = dataDirectory.toAbsolutePath().normalize();
        Path relay = data.resolve(relayName);
        directories = List.of(data, relay, relay.resolve("outbox"));
    }

    Path outbox() { return directories.getLast(); }

    boolean isPaused() { return uncertainCommit != null; }

    void ensureDirectories() throws IOException {
        requireAvailable();
        for (Path directory : directories) {
            if (BoundedFileReader.isAbsent(directory)) {
                // Preserve support for a data root whose parents do not yet exist. A failed parent
                // barrier must complete on retry before creating its next child.
                if (directory.equals(directories.getFirst()) && directory.getParent() != null)
                    ensureParent(directory.getParent());
                createDirectory(directory);
            }
            requireDirectory(directory);
            if (directory.getParent() != null) operations.forceDirectory(directory.getParent());
        }
        // Also completes an earlier process's visible rename/deletion before reads or exact retries.
        operations.forceDirectory(outbox());
    }

    private void ensureParent(Path directory) throws IOException {
        if (BoundedFileReader.isAbsent(directory)) {
            if (directory.getParent() != null) ensureParent(directory.getParent());
            createDirectory(directory);
        }
        requireDirectory(directory);
        if (directory.getParent() != null) operations.forceDirectory(directory.getParent());
    }

    private static void createDirectory(Path directory) throws IOException {
        try { Files.createDirectory(directory); }
        catch (FileAlreadyExistsException concurrentCreator) { /* Checked below without following links. */ }
    }

    private static void requireDirectory(Path directory) throws IOException {
        if (!Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory())
            throw new IOException("Relay storage path is not a regular directory");
    }

    void writeRecord(Path target, byte[] packet) throws IOException {
        requireRecordPath(target);
        requireAvailable();
        Path temporary = Files.createTempFile(outbox(), target.getFileName() + ".", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(packet);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            try {
                operations.move(temporary, target);
            } catch (AtomicMoveNotSupportedException unsupported) {
                throw new IOException("Relay outbox filesystem does not support atomic creation", unsupported);
            } catch (IOException | RuntimeException failure) {
                throw uncertain(target, "creation", failure);
            }
            try { operations.forceDirectory(outbox()); }
            catch (IOException | RuntimeException failure) { throw uncertain(target, "creation", failure); }
            // The move consumed the temporary file; no fallible cleanup after confirmed success.
        } catch (IOException | RuntimeException | Error failure) {
            try { Files.deleteIfExists(temporary); }
            catch (IOException | RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    boolean removeRecord(Path path) throws IOException {
        requireRecordPath(path);
        requireAvailable();
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException absent) {
            return false;
        }
        if (!attributes.isRegularFile()) throw new IOException("Relay outbox record is not a regular file");
        boolean removed;
        try { removed = operations.remove(path); }
        catch (IOException | RuntimeException failure) { throw uncertain(path, "deletion", failure); }
        try { operations.forceDirectory(outbox()); }
        catch (IOException | RuntimeException failure) { throw uncertain(path, "deletion", failure); }
        return removed;
    }

    private void requireRecordPath(Path path) {
        if (!path.getParent().equals(outbox())) throw new IllegalArgumentException("Record is outside the relay outbox");
    }

    private void requireAvailable() throws CommitUncertainException {
        if (uncertainCommit != null) throw uncertainCommit;
    }

    private CommitUncertainException uncertain(Path path, String operation, Throwable failure) {
        // The owning outbox serializes every operation. Keep one failure per outbox, independent of
        // its request count. No dispatch, exact retry or cleanup can proceed until restart.
        if (uncertainCommit == null) uncertainCommit = new CommitUncertainException(
                relayName + " " + operation + " " + path.getFileName(), failure);
        return uncertainCommit;
    }

    static String failureMessage(String prefix, Throwable failure) {
        return failure instanceof CommitUncertainException
                ? "跨服发件箱已暂停，存储结果待确认；请联系管理员检查存储并重启服务器，恢复后先核对原请求状态。"
                : prefix + failure.getMessage();
    }

    static class FileOperations {
        void forceDirectory(Path directory) throws IOException {
            if (!directory.getFileSystem().supportedFileAttributeViews().contains("posix")) return;
            try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                channel.force(true);
            } catch (UnsupportedOperationException unsupported) {
                throw new IOException("Relay outbox directory sync is unsupported", unsupported);
            }
        }

        void move(Path temporary, Path target) throws IOException {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
        }

        boolean remove(Path path) throws IOException { return Files.deleteIfExists(path); }
    }

    static final class CommitUncertainException extends IOException {
        CommitUncertainException(String operation, Throwable cause) {
            super("Relay outbox commit is uncertain (" + operation + "); this outbox is fenced until restart", cause);
        }
    }
}
