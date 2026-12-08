package net.momirealms.craftengine.core.plugin;

public final class ResourceOperationCoordinator {
    public boolean busy;
    public int acquired, released;
    public Runnable duringAcquire = () -> { }, duringClose = () -> { };
    public Lease acquire() {
        if (busy) throw new IllegalStateException("busy");
        busy = true;
        acquired++;
        duringAcquire.run();
        return new Lease();
    }
    public boolean isBusy() { return busy; }
    public final class Lease implements AutoCloseable {
        @Override public void close() { busy = false; released++; duringClose.run(); }
    }
}
