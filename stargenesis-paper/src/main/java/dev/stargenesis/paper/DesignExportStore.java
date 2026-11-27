package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignKind;
import dev.stargenesis.design.DesignCodec;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Private, bounded canonical JSON exports; these files carry no author signature or publication grant. */
final class DesignExportStore {
    static final int MAX_EXPORTS = 256, MAX_PER_OWNER = 16;
    private final Path dataDirectory;
    private final Path directory;
    private final FileOperations operations;
    private final DesignCodec codec = new DesignCodec();
    private CommitUncertainException uncertainCommit;

    DesignExportStore(Path dataDirectory) { this(dataDirectory, new FileOperations()); }

    DesignExportStore(Path dataDirectory, FileOperations operations) {
        this.dataDirectory = dataDirectory.toAbsolutePath().normalize();
        directory = this.dataDirectory.resolve("design-exports");
        this.operations = Objects.requireNonNull(operations, "operations");
    }

    synchronized Exported write(UUID actor, String canonical) throws IOException {
        if (uncertainCommit != null) throw uncertainCommit;
        var document = codec.load(canonical);
        if (!document.metadata().author().equals(actor)) throw new SecurityException("只能导出自己创作的设计。");
        if (document.kind() != DesignKind.BLUEPRINT && document.kind() != DesignKind.PROGRAM && document.kind() != DesignKind.ARENA_RULESET)
            throw new IllegalArgumentException("只支持导出蓝图、行为图或竞技规则。");
        if (!codec.write(document).equals(canonical)) throw new IllegalArgumentException("导出内容必须为规范 JSON。");
        byte[] bytes = canonical.getBytes(StandardCharsets.UTF_8);
        String fileName = actor + "-" + document.kind().name().toLowerCase(java.util.Locale.ROOT)
                + "-" + document.metadata().hash() + ".json";
        // Reconfirm visible entries before both new publication and exact-file reuse.
        ensureDirectory(dataDirectory);
        ensureDirectory(directory);
        operations.forceDirectory(directory);
        Path target = directory.resolve(fileName);
        if (existing(target, bytes)) return new Exported(fileName, document.metadata().hash(), true);
        List<Path> files = files();
        if (files.size() >= MAX_EXPORTS || files.stream().filter(p -> p.getFileName().toString().startsWith(actor + "-")).count() >= MAX_PER_OWNER)
            throw new IOException("导出空间已满；请管理员取走并归档已有文件后重试。");
        Path temporary = Files.createTempFile(directory, ".export-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING,
                    LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            requireDirectory(dataDirectory);
            requireDirectory(directory);
            boolean reused = false;
            try {
                // A hard link publishes the complete file exclusively: an existing target is never replaced.
                operations.link(target, temporary);
            } catch (FileAlreadyExistsException raced) {
                if (!existing(target, bytes)) throw raced;
                reused = true;
            } catch (UnsupportedOperationException unsupported) {
                throw new IOException("导出文件系统不支持原子创建，请联系管理员。", unsupported);
            } catch (IOException | RuntimeException failure) { throw uncertain(failure); }
            try {
                operations.removeTemporary(temporary);
                operations.forceDirectory(directory);
            } catch (IOException | RuntimeException failure) { throw uncertain(failure); }
            return new Exported(fileName, document.metadata().hash(), reused);
        } catch (IOException | RuntimeException | Error failure) {
            try { operations.removeTemporary(temporary); }
            catch (IOException | RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private boolean existing(Path target, byte[] expected) throws IOException {
        var bytes = BoundedFileReader.readIfPresent(target, 2, DesignCodec.MAX_DOCUMENT_BYTES, "Design export");
        if (bytes.isEmpty()) return false;
        if (!Arrays.equals(bytes.orElseThrow(), expected)) throw new IOException("导出路径已有不同内容，未覆盖原文件。");
        return true;
    }

    private List<Path> files() throws IOException {
        List<Path> entries;
        try (var stream = Files.list(directory)) { entries = stream.limit(MAX_EXPORTS + 33L).toList(); }
        catch (java.io.UncheckedIOException failure) { throw failure.getCause(); }
        if (entries.size() > MAX_EXPORTS + 32) throw new IOException("导出目录超过有限容量，请管理员检查临时文件。");
        var files = new java.util.ArrayList<Path>();
        int temporaryCount = 0;
        for (Path path : entries) {
            String name = path.getFileName().toString();
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("导出目录含非普通文件。");
            if (name.matches("\\.export-[a-zA-Z0-9-]+\\.tmp")) {
                if (++temporaryCount > 32) throw new IOException("导出目录临时文件过多，请管理员检查。");
                continue;
            }
            if (!name.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}-(blueprint|program|arena_ruleset)-[0-9a-f]{64}\\.json"))
                throw new IOException("导出目录含未知文件。");
            files.add(path);
        }
        return files;
    }

    private void ensureDirectory(Path path) throws IOException {
        if (BoundedFileReader.isAbsent(path)) {
            if (path.getParent() != null) ensureDirectory(path.getParent());
            try {
                if (path.getFileSystem().supportedFileAttributeViews().contains("posix"))
                    Files.createDirectory(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
                else Files.createDirectory(path);
            } catch (FileAlreadyExistsException concurrentCreator) { /* Validate without following links below. */ }
        }
        requireDirectory(path);
        if (path.getParent() != null) operations.forceDirectory(path.getParent());
    }

    private static void requireDirectory(Path path) throws IOException {
        if (!Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory())
            throw new IOException("导出路径不是普通目录。");
    }

    private CommitUncertainException uncertain(Throwable cause) {
        if (uncertainCommit == null) uncertainCommit = new CommitUncertainException(cause);
        return uncertainCommit;
    }

    static class FileOperations {
        void forceDirectory(Path path) throws IOException {
            if (!path.getFileSystem().supportedFileAttributeViews().contains("posix")) return;
            try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                channel.force(true);
            } catch (UnsupportedOperationException failure) {
                throw new IOException("导出目录不支持持久化确认。", failure);
            }
        }
        void link(Path target, Path temporary) throws IOException { Files.createLink(target, temporary); }
        void removeTemporary(Path temporary) throws IOException { Files.deleteIfExists(temporary); }
    }

    static final class CommitUncertainException extends IOException {
        CommitUncertainException(Throwable cause) {
            super("导出存储已暂停，文件提交结果不确定。请管理员修复存储并重启，再核对原导出文件后重试。", cause);
        }
    }

    record Exported(String fileName, String contentHash, boolean existing) { }
}
