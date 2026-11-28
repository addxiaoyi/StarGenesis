package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.function.Consumer;

/** Test-loader-only delay; every actual filesystem operation still delegates to production storage. */
public final class FactoryStorageGate extends FactoryStorage.FileOperations {
    private final Consumer<String> report;
    private String label, stage;
    private long delayMillis;

    public FactoryStorageGate(Consumer<String> report) { this.report = report; }

    public synchronized void arm(String label, long delayMillis, String stage) {
        if (this.label != null || !label.matches("[a-z0-9-]{1,32}") || delayMillis < 1 || delayMillis > 35_000
                || !(stage.equals("directory") || stage.equals("ledger")))
            throw new IllegalStateException("Only one bounded storage delay may be armed");
        this.label = label; this.delayMillis = delayMillis; this.stage = stage;
    }

    @Override void forceDirectory(Path path) throws IOException {
        delay("directory"); super.forceDirectory(path);
    }

    @Override void move(Path temporary, Path target, boolean replace) throws IOException {
        if (target.getFileName().toString().equals("factory-v1.checkpoint")) delay("ledger");
        super.move(temporary, target, replace);
    }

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
