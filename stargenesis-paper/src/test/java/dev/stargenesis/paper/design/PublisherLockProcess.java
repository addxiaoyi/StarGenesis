package dev.stargenesis.paper.design;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Contends using the original publisher lock-file protocol, without loading the publisher store. */
public final class PublisherLockProcess {
    public static void main(String[] args) throws Exception {
        Path trust = Path.of(args[0]), signals = Path.of(args[1]);
        Files.writeString(signals.resolve("started"), "ready");
        try (var channel = FileChannel.open(trust.resolve(".publisher.lock"), StandardOpenOption.WRITE);
             var ignored = channel.lock()) {
            if (!Files.isRegularFile(trust.resolve("first.pub"))) throw new IllegalStateException("Publication was not committed");
            Files.writeString(signals.resolve("acquired"), "committed");
        }
    }
}
