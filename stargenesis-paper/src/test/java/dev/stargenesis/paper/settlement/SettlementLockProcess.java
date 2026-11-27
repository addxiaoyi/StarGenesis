package dev.stargenesis.paper.settlement;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Independent JVM checks the repository's OS lock without needing a packaged plugin or provider. */
public final class SettlementLockProcess {
    public static void main(String[] args) throws Exception {
        Path file = Path.of(args[0]);
        Path signals = Path.of(args[1]);
        try (var channel = FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            Files.writeString(signals.resolve("started"), "started");
            try (var ignored = channel.lock()) {
                Files.writeString(signals.resolve("acquired"), "acquired");
            }
        }
    }
}
