package dev.stargenesis.paper.runtime;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/** Serializes document validation, quota checks and publication across cooperating store instances. */
public final class DocumentDirectoryLock {
    private static final ThreadLocal<String> ACTIVE = new ThreadLocal<>();
    private final Path directory;
    private final Path canonical;
    private final String identity;
    private final String processKey;
    private final Object monitor;

    public DocumentDirectoryLock(Path directory) throws IOException {
        this.directory = Objects.requireNonNull(directory).toAbsolutePath().normalize();
        requireDirectory(this.directory);
        canonical = this.directory.toRealPath();
        String name = canonical.toString();
        if (java.io.File.separatorChar == '\\') name = name.toLowerCase(Locale.ROOT);
        identity = name;
        processKey = "dev.stargenesis.documents.active:" + identity;
        // A fixed number of monitors is shared even across plugin reload classloaders.
        monitor = ("dev.stargenesis.documents.stripe:" + Math.floorMod(identity.hashCode(), 64)).intern();
    }

    public <T> T execute(Action<T> action) throws IOException {
        Objects.requireNonNull(action, "action");
        requireDirectory(directory);
        if (!canonical.equals(directory.toRealPath())) throw new IOException("Document directory identity changed");
        String active = ACTIVE.get();
        if (active != null) {
            if (!active.equals(identity)) throw new IOException("Cannot nest a different document directory lock");
            return action.run();
        }
        // Reject foreign same-thread nesting before waiting for another directory monitor or
        // opening another descriptor; closing it could release this JVM's existing POSIX lock.
        var reservations = System.getProperties();
        String threadKey = "dev.stargenesis.documents.thread:" + Thread.currentThread().threadId();
        String token = UUID.randomUUID().toString();
        if (reservations.putIfAbsent(threadKey, token) != null)
            throw new IOException("Cannot nest document access from another runtime");
        try {
            synchronized (monitor) {
                if (reservations.putIfAbsent(processKey, token) != null)
                    throw new IOException("Document directory is already owned by another runtime in this JVM");
                try {
                    Path file = canonical.resolve(".documents.lock");
                    if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)
                            && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                        throw new IOException("Document lock is not a regular file");
                    try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE,
                            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                         FileLock ignored = channel.lock()) {
                        ACTIVE.set(identity);
                        try { return action.run(); }
                        finally { ACTIVE.remove(); }
                    } catch (OverlappingFileLockException overlap) {
                        throw new IOException("Document directory is already locked", overlap);
                    }
                } finally { reservations.remove(processKey, token); }
            }
        } finally { reservations.remove(threadKey, token); }
    }

    private static void requireDirectory(Path path) throws IOException {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path))
            throw new IOException("Document directory must be a regular directory");
    }

    @FunctionalInterface public interface Action<T> { T run() throws IOException; }
}
