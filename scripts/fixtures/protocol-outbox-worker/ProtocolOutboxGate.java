package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.function.Consumer;

/** Disposable test-loader hook; actual filesystem work delegates to production operations. */
public final class ProtocolOutboxGate extends RelayStoragePaths.FileOperations {
    private final Consumer<String> report;
    private String label, stage;
    private long delayMillis;

    public ProtocolOutboxGate(Consumer<String> report) { this.report = report; }

    public synchronized void arm(String label, long delayMillis, String stage) {
        if (this.label != null || !label.matches("[a-z0-9-]{1,32}") || delayMillis < 1 || delayMillis > 35_000
                || !java.util.Set.of("directory", "move", "remove").contains(stage))
            throw new IllegalStateException("Only one bounded outbox delay may be armed");
        this.label = label; this.delayMillis = delayMillis; this.stage = stage;
    }

    @Override void forceDirectory(Path path) throws IOException { delay("directory"); super.forceDirectory(path); }
    @Override void move(Path temporary, Path target) throws IOException { delay("move"); super.move(temporary, target); }
    @Override boolean remove(Path path) throws IOException { delay("remove"); return super.remove(path); }

    private void delay(String at) throws IOException {
        String held;
        long delay;
        synchronized (this) {
            if (label == null || !at.equals(stage)) return;
            held = label; delay = delayMillis; label = null;
        }
        report.accept("HELD " + held + " global=" + org.bukkit.Bukkit.isGlobalTickThread()
                + " thread=" + Thread.currentThread().getName() + " delay_ms=" + delay);
        try { Thread.sleep(delay); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IOException(failure); }
        report.accept("RELEASED " + held);
    }
}
