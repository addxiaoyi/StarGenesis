package dev.stargenesis.paper.runtime;

import java.nio.file.Files;
import java.nio.file.Path;

/** Independent JVM contender for the directory lock tests; no server dependencies. */
public final class DocumentLockProcess {
    public static void main(String[] args) throws Exception {
        Path directory = Path.of(args[0]);
        Path signals = Path.of(args[1]);
        Files.writeString(signals.resolve("started"), "started");
        new DocumentDirectoryLock(directory).execute(() -> {
            Files.writeString(signals.resolve("acquired"), "acquired");
            return null;
        });
    }
}
