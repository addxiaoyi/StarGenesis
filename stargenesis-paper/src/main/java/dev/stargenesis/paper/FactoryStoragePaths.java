package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

/** Validates replacement targets without following links. Directory/commit barriers live in FactoryStorage. */
final class FactoryStoragePaths {
    private FactoryStoragePaths() { }

    static void requireReplaceableRecord(Path path) throws IOException {
        if (!BoundedFileReader.isAbsent(path)
                && !Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile())
            throw new IOException("Factory storage record is not a regular file");
    }
}
