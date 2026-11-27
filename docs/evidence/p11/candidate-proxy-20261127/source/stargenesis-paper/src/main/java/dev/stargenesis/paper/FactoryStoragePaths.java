package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;

/** Checks the factory's owned directories and replacement targets before storage operations. */
final class FactoryStoragePaths {
    private FactoryStoragePaths() { }

    static boolean checkDirectories(Path dataDirectory, boolean relay, boolean create) throws IOException {
        for (Path directory : relay ? List.of(dataDirectory, dataDirectory.resolve("factory-relay"))
                : List.of(dataDirectory)) {
            if (BoundedFileReader.isAbsent(directory)) {
                if (!create) return false;
                Files.createDirectories(directory);
            }
            if (!Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory())
                throw new IOException("Factory storage path is not a regular directory");
        }
        return true;
    }

    static void requireReplaceableRecord(Path path) throws IOException {
        if (!BoundedFileReader.isAbsent(path)
                && !Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile())
            throw new IOException("Factory storage record is not a regular file");
    }
}
