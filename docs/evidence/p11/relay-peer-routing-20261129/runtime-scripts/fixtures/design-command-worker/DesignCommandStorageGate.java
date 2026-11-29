package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.function.BiConsumer;

/** Loaded only into disposable test servers; invokes the original filesystem implementation. */
public final class DesignCommandStorageGate extends DesignStorage.FileOperations {
    private final BiConsumer<String, Path> delay;
    public DesignCommandStorageGate(BiConsumer<String, Path> delay) { this.delay = delay; }
    @Override void forceDirectory(Path path) throws IOException { delay.accept("read", path); super.forceDirectory(path); }
    @Override void move(Path from, Path target) throws IOException { delay.accept("write", target); super.move(from, target); }
    @Override void remove(Path target) throws IOException { delay.accept("remove", target); super.remove(target); }
}
