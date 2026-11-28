package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.function.Consumer;

/** Injected only into the isolated test plugin's loader; delegates every real filesystem operation. */
public final class EcologyStorageGate extends EcologyGroupStore.FileOperations {
    private final Consumer<String> report;
    private String label;
    private long delayMillis;

    public EcologyStorageGate(Consumer<String> report) { this.report = report; }

    public synchronized void arm(String label, long delayMillis) {
        if (this.label != null || !label.matches("[a-z0-9-]{1,32}") || delayMillis < 1 || delayMillis > 35_000)
            throw new IllegalStateException("Only one bounded storage delay may be armed");
        this.label = label;
        this.delayMillis = delayMillis;
    }

    @Override void forceDirectory(Path path) throws IOException {
        String held;
        long delay;
        synchronized (this) {
            held = label;
            delay = delayMillis;
            label = null;
        }
        if (held != null) {
            report.accept("HELD " + held + " global=" + org.bukkit.Bukkit.isGlobalTickThread()
                    + " thread=" + Thread.currentThread().getName() + " delay_ms=" + delay);
            try { Thread.sleep(delay); }
            catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IOException(failure); }
            report.accept("RELEASED " + held);
        }
        super.forceDirectory(path);
    }
}
