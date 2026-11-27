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

/** One durable commit boundary for the factory ledger, roster, receipts and transaction journal. */
final class FactoryStorage {
    private final Path dataDirectory;
    private final FileOperations operations;
    private CommitUncertainException uncertainCommit;

    FactoryStorage(Path dataDirectory) { this(dataDirectory, new FileOperations()); }

    FactoryStorage(Path dataDirectory, FileOperations operations) {
        this.dataDirectory = dataDirectory.toAbsolutePath().normalize();
        this.operations = Objects.requireNonNull(operations, "operations");
    }

    Path dataDirectory() { return dataDirectory; }

    synchronized void requireAvailable() throws CommitUncertainException {
        if (uncertainCommit != null) throw uncertainCommit;
    }

    synchronized boolean checkDirectories(boolean relay, boolean create) throws IOException {
        requireAvailable();
        List<Path> directories = relay ? List.of(dataDirectory, dataDirectory.resolve("factory-relay"))
                : List.of(dataDirectory);
        for (Path directory : directories) {
            if (BoundedFileReader.isAbsent(directory)) {
                if (!create) {
                    // Confirm visible absence without creating a storage namespace during a read.
                    if (directory.getParent() != null && !BoundedFileReader.isAbsent(directory.getParent())) {
                        requireDirectory(directory.getParent());
                        operations.forceDirectory(directory.getParent());
                    }
                    return false;
                }
                if (directory.equals(dataDirectory) && directory.getParent() != null)
                    ensureParent(directory.getParent());
                createDirectory(directory);
            }
            requireDirectory(directory);
            if (directory.getParent() != null) operations.forceDirectory(directory.getParent());
        }
        operations.forceDirectory(directories.getLast());
        return true;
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
        catch (FileAlreadyExistsException concurrentCreator) { /* Validate without following links below. */ }
    }

    private static void requireDirectory(Path directory) throws IOException {
        if (!Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory())
            throw new IOException("Factory storage path is not a regular directory");
    }

    synchronized void write(Path path, byte[] bytes, boolean replace) throws IOException {
        requireRecordPath(path);
        checkDirectories(!path.getParent().equals(dataDirectory), true);
        FactoryStoragePaths.requireReplaceableRecord(path);
        if (!replace && !BoundedFileReader.isAbsent(path))
            throw new IOException("A factory relay transaction still requires recovery");
        Path temporary = Files.createTempFile(path.getParent(), path.getFileName() + ".", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            try { operations.move(temporary, path, replace); }
            catch (AtomicMoveNotSupportedException unsupported) {
                throw new IOException("Factory storage filesystem does not support atomic commit", unsupported);
            } catch (IOException | RuntimeException failure) { throw uncertain(path, "write", failure); }
            try { operations.forceDirectory(path.getParent()); }
            catch (IOException | RuntimeException failure) { throw uncertain(path, "write", failure); }
        } catch (IOException | RuntimeException | Error failure) {
            try { Files.deleteIfExists(temporary); }
            catch (IOException | RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    synchronized void removeJournal(Path path) throws IOException {
        requireRecordPath(path);
        if (!path.equals(dataDirectory.resolve("factory-relay/transaction-v1.checkpoint")))
            throw new IllegalArgumentException("Only the completed transaction journal can be removed");
        checkDirectories(true, false);
        FactoryStoragePaths.requireReplaceableRecord(path);
        try { operations.remove(path); }
        catch (IOException | RuntimeException failure) { throw uncertain(path, "journal deletion", failure); }
        try { operations.forceDirectory(path.getParent()); }
        catch (IOException | RuntimeException failure) { throw uncertain(path, "journal deletion", failure); }
    }

    private void requireRecordPath(Path path) {
        if (!List.of(dataDirectory.resolve("factory-v1.checkpoint"),
                dataDirectory.resolve("factory-organization-v1.checkpoint"),
                dataDirectory.resolve("factory-relay/inbox-v1.checkpoint"),
                dataDirectory.resolve("factory-relay/transaction-v1.checkpoint")).contains(path))
            throw new IllegalArgumentException("Unknown factory storage record");
    }

    private CommitUncertainException uncertain(Path path, String operation, Throwable failure) {
        if (uncertainCommit == null) uncertainCommit = new CommitUncertainException(
                operation + " " + dataDirectory.relativize(path), failure);
        return uncertainCommit;
    }

    static String failureMessage(IOException failure) {
        return failure instanceof CommitUncertainException
                ? "工厂存储已暂停，操作结果待确认；请联系管理员修复存储并重启服务器，恢复后先核对原请求状态。"
                : "工厂操作等待持久化恢复，请稍后重试：" + failure.getMessage();
    }

    static class FileOperations {
        void forceDirectory(Path path) throws IOException {
            if (!path.getFileSystem().supportedFileAttributeViews().contains("posix")) return;
            try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                channel.force(true);
            } catch (UnsupportedOperationException unsupported) {
                throw new IOException("Factory directory sync is unsupported", unsupported);
            }
        }

        void move(Path temporary, Path target, boolean replace) throws IOException {
            if (replace) Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            else Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
        }

        void remove(Path path) throws IOException { Files.delete(path); }
    }

    static final class CommitUncertainException extends IOException {
        CommitUncertainException(String operation, Throwable cause) {
            super("Factory storage commit is uncertain (" + operation + "); all factory state is fenced until restart", cause);
        }
    }
}
