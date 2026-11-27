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
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** Private, bounded canonical JSON exports; these files carry no author signature or publication grant. */
final class DesignExportStore {
    static final int MAX_EXPORTS = 256, MAX_PER_OWNER = 16;
    private final Path directory;
    private final DesignCodec codec = new DesignCodec();

    DesignExportStore(Path dataDirectory) { directory = dataDirectory.resolve("design-exports").toAbsolutePath().normalize(); }

    synchronized Exported write(UUID actor, String canonical) throws IOException {
        var document = codec.load(canonical);
        if (!document.metadata().author().equals(actor)) throw new SecurityException("只能导出自己创作的设计。");
        if (document.kind() != DesignKind.BLUEPRINT && document.kind() != DesignKind.PROGRAM && document.kind() != DesignKind.ARENA_RULESET)
            throw new IllegalArgumentException("只支持导出蓝图、行为图或竞技规则。");
        if (!codec.write(document).equals(canonical)) throw new IllegalArgumentException("导出内容必须为规范 JSON。");
        byte[] bytes = canonical.getBytes(StandardCharsets.UTF_8);
        String fileName = actor + "-" + document.kind().name().toLowerCase(java.util.Locale.ROOT)
                + "-" + document.metadata().hash() + ".json";
        boolean posix = directory.getFileSystem().supportedFileAttributeViews().contains("posix");
        if (posix) Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        else Files.createDirectories(directory);
        requireDirectory();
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
            requireDirectory();
            try {
                // A hard link publishes the complete file exclusively: an existing target is never replaced.
                Files.createLink(target, temporary);
            } catch (FileAlreadyExistsException raced) {
                if (!existing(target, bytes)) throw raced;
            } catch (UnsupportedOperationException unsupported) {
                throw new IOException("导出文件系统不支持原子创建，请联系管理员。", unsupported);
            }
            if (posix) try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) { channel.force(true); }
            return new Exported(fileName, document.metadata().hash(), false);
        } finally { Files.deleteIfExists(temporary); }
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

    private void requireDirectory() throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("导出路径不是普通目录。");
    }

    record Exported(String fileName, String contentHash, boolean existing) { }
}
