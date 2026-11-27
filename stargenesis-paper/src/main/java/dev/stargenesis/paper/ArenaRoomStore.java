package dev.stargenesis.paper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.AccessMode;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

final class ArenaRoomStore {
    static final int MAX_ROOMS = 256;
    private static final long MAX_FILE_COUNT = MAX_ROOMS + 1L;
    private final Path dataDirectory;
    private final Path directory;
    private final FileOperations operations;
    private CommitUncertainException uncertainCommit;

    ArenaRoomStore(Path dataDirectory) {
        this(dataDirectory, new FileOperations());
    }

    ArenaRoomStore(Path dataDirectory, FileOperations operations) {
        this.dataDirectory = dataDirectory.toAbsolutePath().normalize();
        directory = this.dataDirectory.resolve("arena-matches");
        this.operations = Objects.requireNonNull(operations, "operations");
    }

    synchronized void requireAvailable() throws CommitUncertainException {
        if (uncertainCommit != null) throw uncertainCommit;
    }

    synchronized List<ArenaRoom.Data> loadAll() throws IOException {
        if (!checkDirectories(false)) return List.of();
        List<Path> paths;
        try (var files = Files.list(directory)) {
            paths = files.filter(path -> path.getFileName().toString().endsWith(".match"))
                    .limit(MAX_FILE_COUNT).sorted(Comparator.comparing(Path::toString)).toList();
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        }
        if (paths.size() > MAX_ROOMS) throw new IOException("Arena match directory exceeds its finite room limit");
        return paths.stream().map(this::read).sorted(Comparator.comparing(data -> data.id().toString())).toList();
    }

    synchronized void save(ArenaRoom.Data room) throws IOException {
        checkDirectories(true);
        Path target = path(room.id());
        if (BoundedFileReader.isAbsent(target)) {
            try (var files = Files.list(directory)) {
                long count = files.filter(candidate -> candidate.getFileName().toString().endsWith(".match"))
                        .limit(MAX_FILE_COUNT).count();
                if (count >= MAX_ROOMS) throw new IOException("Arena server room limit reached");
            } catch (UncheckedIOException failure) {
                throw failure.getCause();
            }
        } else requireRegularFile(target);
        byte[] encoded;
        try {
            encoded = ArenaRoomCheckpointCodec.encode(room);
        } catch (IllegalArgumentException failure) {
            throw new IOException("Arena checkpoint failed validation before save", failure);
        }
        Path temporary = Files.createTempFile(directory, "arena-v1-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(encoded);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            try {
                operations.move(temporary, target);
            } catch (AtomicMoveNotSupportedException failure) {
                throw new IOException("Arena checkpoint filesystem does not support atomic replacement", failure);
            } catch (IOException | RuntimeException failure) { throw uncertain(room.id(), "write", failure); }
            try { operations.forceDirectory(directory); }
            catch (IOException | RuntimeException failure) { throw uncertain(room.id(), "write", failure); }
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
        directory.getFileSystem().provider().checkAccess(directory, AccessMode.WRITE);
        try { operations.remove(target); }
        catch (IOException | RuntimeException failure) { throw uncertain(id, "deletion", failure); }
        try { operations.forceDirectory(directory); }
        catch (IOException | RuntimeException failure) { throw uncertain(id, "deletion", failure); }
    }

    private ArenaRoom.Data read(Path path) {
        try {
            byte[] encoded = BoundedFileReader.readIfPresent(path, 128, ArenaRoomCheckpointCodec.MAX_ENCODED_BYTES,
                    "Arena checkpoint").orElseThrow(() -> new IOException("Arena checkpoint disappeared during listing"));
            ArenaRoom.Data room = ArenaRoomCheckpointCodec.decode(encoded);
            if (!path.getFileName().toString().equals(room.id() + ".match"))
                throw new IOException("Arena checkpoint identity does not match its path");
            return room;
        } catch (IOException | IllegalArgumentException failure) {
            throw new IllegalStateException("Cannot restore arena checkpoint " + path.getFileName(), failure);
        }
    }

    private Path path(UUID id) { return directory.resolve(id + ".match"); }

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
        catch (FileAlreadyExistsException concurrentCreator) { /* Validate without following links below. */ }
    }

    private static void requireDirectory(Path path) throws IOException {
        if (!Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory())
            throw new IOException("Arena match checkpoint path is not a directory");
    }

    private static void requireRegularFile(Path path) throws IOException {
        if (!Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile())
            throw new IOException("Arena checkpoint is not a regular file");
    }

    private CommitUncertainException uncertain(UUID room, String operation, Throwable cause) {
        if (uncertainCommit == null) uncertainCommit = new CommitUncertainException(room, operation, cause);
        return uncertainCommit;
    }

    static String failureMessage(IOException failure) {
        return failure instanceof CommitUncertainException
                ? "竞技房间存储已暂停，操作结果待确认；请联系管理员修复存储并重启服务器，恢复后先核对原房间状态。"
                : "竞技房间未保存，旧状态仍有效：" + failure.getMessage();
    }

    static class FileOperations {
        void forceDirectory(Path path) throws IOException {
            if (!path.getFileSystem().supportedFileAttributeViews().contains("posix")) return;
            try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                channel.force(true);
            } catch (UnsupportedOperationException failure) {
                throw new IOException("Arena room directory sync is unsupported", failure);
            }
        }

        void move(Path temporary, Path target) throws IOException {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }

        void remove(Path path) throws IOException { Files.delete(path); }
    }

    static final class CommitUncertainException extends IOException {
        CommitUncertainException(UUID room, String operation, Throwable cause) {
            super("Arena room commit is uncertain (" + operation + " " + room
                    + "); all local arena rooms are fenced until restart", cause);
        }
    }
}
