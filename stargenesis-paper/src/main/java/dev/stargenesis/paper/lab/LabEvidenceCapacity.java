package dev.stargenesis.paper.lab;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.stargenesis.api.sim.StepInput;
import dev.stargenesis.sim.ConservingResourceLedger;
import dev.stargenesis.sim.ResourceSandboxWorld;
import dev.stargenesis.sim.WorldSnapshot;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Predicts the host's deterministic empty-input continuation without publishing any checkpoint. */
final class LabEvidenceCapacity {
    private final ObjectMapper mapper;
    private final ObjectMapper headerMapper;

    LabEvidenceCapacity(ObjectMapper mapper) {
        this.mapper = mapper;
        headerMapper = mapper.copy()
                .addMixIn(WorldSnapshot.class, WithoutHistory.class)
                .addMixIn(ConservingResourceLedger.Checkpoint.class, WithoutAttempts.class);
    }

    void verify(UUID owner, WorldSnapshot starting) throws IOException {
        requireUninterrupted();
        var sizes = new Sizes(owner);
        sizes.check(starting);
        if (starting.terminal()) return;
        try (var forecast = ResourceSandboxWorld.restore(starting)) {
            while (true) {
                requireUninterrupted();
                var result = forecast.step(new StepInput(forecast.tick(), List.of()));
                // A player stop or shutdown may save at any tick, not just the periodic checkpoint.
                sizes.check(forecast.snapshot());
                if (result.terminal()) return;
            }
        }
    }

    static byte[] encode(ObjectMapper mapper, Object value) throws IOException {
        var bytes = new ByteArrayOutputStream();
        mapper.writeValue(new BoundedOutput(bytes), value);
        return bytes.toByteArray();
    }

    private long count(ObjectMapper writer, Object value) throws IOException {
        var counter = new BoundedOutput(null);
        writer.writeValue(counter, value);
        return counter.count;
    }

    private void requireUninterrupted() throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("Lab capacity validation interrupted");
    }

    private final class Sizes {
        private final UUID owner;
        private int frames;
        private int attempts;
        private long frameBytes;
        private long attemptBytes;

        private Sizes(UUID owner) { this.owner = Objects.requireNonNull(owner); }

        private void check(WorldSnapshot snapshot) throws IOException {
            // The private forecast only appends immutable frames and ledger attempts. Encode each once.
            for (; frames < snapshot.history().size(); frames++)
                frameBytes += count(mapper, snapshot.history().get(frames)) + (frames == 0 ? 0 : 1);
            for (; attempts < snapshot.ledger().attempts().size(); attempts++)
                attemptBytes += count(mapper, snapshot.ledger().attempts().get(attempts)) + (attempts == 0 ? 0 : 1);
            // Restore each omitted field's name, colon, empty brackets and one comma: 13 + 14 bytes.
            long bytes = count(headerMapper, new LabPersistence.Evidence(LabPersistence.EVIDENCE_VERSION, owner, snapshot))
                    + 27 + frameBytes + attemptBytes;
            if (bytes > LabPersistence.MAX_FILE_BYTES) throw new CapacityExceeded(snapshot.tick(), bytes);
        }
    }

    static final class CapacityExceeded extends IOException {
        private final long tick;
        private final long bytes;

        private CapacityExceeded(long tick, long bytes) {
            super("Lab evidence would exceed 4 MiB at step " + tick + " (" + bytes + " bytes)");
            this.tick = tick;
            this.bytes = bytes;
        }

        long tick() { return tick; }
        long bytes() { return bytes; }
    }

    @JsonIgnoreProperties("history") private abstract static class WithoutHistory { }
    @JsonIgnoreProperties("attempts") private abstract static class WithoutAttempts { }

    /** Also bounds legacy public writers before any temporary file is opened. */
    private static final class BoundedOutput extends OutputStream {
        private final OutputStream target;
        private long count;

        private BoundedOutput(OutputStream target) { this.target = target; }

        @Override public void write(int value) throws IOException {
            reserve(1);
            if (target != null) target.write(value);
        }

        @Override public void write(byte[] value, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, value.length);
            reserve(length);
            if (target != null) target.write(value, offset, length);
        }

        private void reserve(int length) throws IOException {
            if (length > LabPersistence.MAX_FILE_BYTES - count) throw new IOException("Lab evidence exceeds 4 MiB");
            count += length;
        }

        @Override public void close() throws IOException { if (target != null) target.close(); }
    }
}
