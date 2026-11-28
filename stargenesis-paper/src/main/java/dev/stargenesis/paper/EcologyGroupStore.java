package dev.stargenesis.paper;

import java.io.IOException;
import java.io.UncheckedIOException;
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
import java.util.Comparator;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

final class EcologyGroupStore {
    private final Path dataDirectory;
    private final Path directory;
    private final FileOperations operations;
    private volatile CommitUncertainException uncertainCommit;

    EcologyGroupStore(Path dataDirectory) {
        this(dataDirectory, new FileOperations());
    }

    EcologyGroupStore(Path dataDirectory, FileOperations operations) {
        this.dataDirectory = dataDirectory.toAbsolutePath().normalize();
        directory = this.dataDirectory.resolve("ecology-groups");
        this.operations = Objects.requireNonNull(operations, "operations");
    }

    void requireAvailable() throws CommitUncertainException {
        // Menu checks must not wait for a worker holding the storage monitor during a slow commit.
        CommitUncertainException failure = uncertainCommit;
        if (failure != null) throw failure;
    }

    synchronized List<EcologyGroupRecord> loadAll() throws IOException {
        if (!checkDirectories(false)) return List.of();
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
        checkDirectories(true);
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
                    StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(encoded);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            try { operations.move(temporary, target); }
            catch (AtomicMoveNotSupportedException failure) {
                throw new IOException("Ecology group filesystem does not support atomic replacement", failure);
            } catch (IOException | RuntimeException failure) { throw uncertain(group.id(), "write", failure); }
            try { operations.forceDirectory(directory); }
            catch (IOException | RuntimeException failure) { throw uncertain(group.id(), "write", failure); }
        } catch (IOException | RuntimeException | Error failure) {
            try { Files.deleteIfExists(temporary); }
            catch (IOException | RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    synchronized void delete(UUID id) throws IOException {
        if (!checkDirectories(false)) return;
        Path target = path(id);
        if (BoundedFileReader.isAbsent(target)) return;
        requireRegularFile(target);
        // A known permission failure before attempting deletion leaves the cached group retryable.
        directory.getFileSystem().provider().checkAccess(directory, AccessMode.WRITE);
        try { operations.remove(target); }
        catch (IOException | RuntimeException failure) { throw uncertain(id, "deletion", failure); }
        try { operations.forceDirectory(directory); }
        catch (IOException | RuntimeException failure) { throw uncertain(id, "deletion", failure); }
    }

    synchronized Optional<EcologyGroupRecord> load(UUID id) throws IOException {
        if (!checkDirectories(false)) return Optional.empty();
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

    private boolean checkDirectories(boolean create) throws IOException {
        requireAvailable();
        for (Path path : List.of(dataDirectory, directory)) {
            if (BoundedFileReader.isAbsent(path)) {
                if (!create) {
                    if (path.getParent() != null && !BoundedFileReader.isAbsent(path.getParent())) {
                        requireDirectory(path.getParent());
                        operations.forceDirectory(path.getParent());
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
            throw new IOException("Ecology group checkpoint path is not a directory");
    }

    private static void requireRegularFile(Path path) throws IOException {
        if (!Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile())
            throw new IOException("Ecology group checkpoint is not a regular file");
    }

    private Path path(UUID id) {
        return directory.resolve(id + ".eco").normalize();
    }

    private CommitUncertainException uncertain(UUID id, String operation, Throwable cause) {
        if (uncertainCommit == null) uncertainCommit = new CommitUncertainException(id, operation, cause);
        return uncertainCommit;
    }

    static String failureMessage(IOException failure) {
        return failure instanceof CommitUncertainException
                ? "共享生态存储已暂停，操作结果待确认；请联系管理员修复存储并重启服务器，恢复后先核对原组状态。"
                : "共享生态未保存，旧状态仍有效：" + failure.getMessage();
    }

    static class FileOperations {
        void forceDirectory(Path path) throws IOException {
            if (!path.getFileSystem().supportedFileAttributeViews().contains("posix")) return;
            try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                channel.force(true);
            } catch (UnsupportedOperationException failure) {
                throw new IOException("Ecology group directory sync is unsupported", failure);
            }
        }

        void move(Path temporary, Path target) throws IOException {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }

        void remove(Path path) throws IOException { Files.delete(path); }
    }

    static final class CommitUncertainException extends IOException {
        CommitUncertainException(UUID id, String operation, Throwable cause) {
            super("Ecology group commit is uncertain (" + operation + " " + id
                    + "); all shared ecology state is fenced until restart", cause);
        }
    }
}
