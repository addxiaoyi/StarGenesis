package dev.stargenesis.paper.lab;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.stargenesis.api.sim.SimulationBudget;
import dev.stargenesis.api.sim.StepInput;
import dev.stargenesis.sim.ResourceSandboxWorld;
import dev.stargenesis.sim.SandboxConfig;
import dev.stargenesis.sim.WorldSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class LabCapacityAdmissionTest {
    private static final UUID OWNER = new UUID(0, 91);
    private static final String WORLD = "lab-00000000-0000-0000-0000-00000000002a";
    private static final long SEED = -9223372036854775805L;
    @TempDir Path directory;

    @ParameterizedTest
    @EnumSource(value = LabExperiment.Mode.class, names = {"NEW", "RESUME"})
    void futureCapacityFailureIsRejectedBeforeReplacingOrAdvancingTheSavedRun(LabExperiment.Mode mode) throws Exception {
        SandboxConfig dense = dense(3000);
        long overflowTick = proveFutureOverflow(dense);
        var store = new LabPersistence(directory.resolve("active"));
        WorldSnapshot previous;
        try (var world = new ResourceSandboxWorld(WORLD, SEED,
                mode == LabExperiment.Mode.RESUME ? dense : SandboxConfig.defaults())) {
            long savedTick = mode == LabExperiment.Mode.RESUME ? overflowTick - 100 : 1;
            while (world.tick() < savedTick) world.step(new StepInput(world.tick(), List.of()));
            previous = world.snapshot();
            store.saveEvidence(OWNER, previous);
        }
        Path file = directory.resolve("active").resolve(OWNER + ".lab.json");
        byte[] before = Files.readAllBytes(file);
        var experiment = new LabExperiment(OWNER, WORLD, SEED, dense, mode, SimulationBudget.defaults(), store);
        var rejected = assertThrows(LabEvidenceCapacity.CapacityExceeded.class, () -> experiment.advance(false));
        assertTrue(rejected.getMessage().contains("4 MiB"));
        assertTrue(rejected.tick() > overflowTick - 100 && rejected.tick() <= overflowTick);
        assertPredictedSizeMatchesActualBytes(dense, rejected);
        assertEquals(LabExperiment.Phase.ERROR, experiment.phase());
        assertTrue(experiment.message().contains("EVIDENCE_CAPACITY_EXCEEDED_AT_STEP_" + rejected.tick()));
        assertFalse(experiment.active());
        experiment.advance(false);
        experiment.close();
        assertArrayEquals(before, Files.readAllBytes(file));
        assertEquals(previous, store.loadSnapshot(OWNER).orElseThrow());
        System.out.printf("P1 future capacity rejected: mode=%s savedTick=%d firstOverflowTick=%d%n",
                mode, previous.tick(), overflowTick);
    }

    @Test void aShortNonDefaultRunStillCompletesWithItsOriginalConfigurationAndIdentity() throws Exception {
        SandboxConfig config = dense(100);
        var store = new LabPersistence(directory);
        var experiment = new LabExperiment(OWNER, WORLD, SEED, config, LabExperiment.Mode.NEW,
                SimulationBudget.defaults(), store);
        while (experiment.active()) experiment.advance(false);
        assertEquals(LabExperiment.Phase.FINISHED, experiment.phase());
        var saved = store.loadSnapshot(OWNER).orElseThrow();
        assertEquals(100, saved.tick());
        assertEquals(config, saved.config());
        assertEquals(WORLD, saved.worldId());
        assertEquals(SEED, saved.seed());
        assertEquals(experiment.view().stateHash(), saved.stateHash());
        experiment.close();
    }

    @ParameterizedTest
    @EnumSource(value = LabExperiment.Mode.class, names = {"NEW", "RESUME"})
    void aNearLimitRunIsAdmittedWithoutChangingItsRequestedDuration(LabExperiment.Mode mode) throws Exception {
        var store = new LabPersistence(directory);
        long firstOverflow;
        try (var world = new ResourceSandboxWorld(WORLD, SEED, dense(3000))) {
            var start = world.snapshot();
            firstOverflow = assertThrows(LabEvidenceCapacity.CapacityExceeded.class,
                    () -> store.requireFutureCapacity(OWNER, start)).tick();
        }
        SandboxConfig config = dense(firstOverflow - 10);
        if (mode == LabExperiment.Mode.RESUME) {
            try (var world = new ResourceSandboxWorld(WORLD, SEED, config)) {
                while (world.tick() < 1600) world.step(new StepInput(world.tick(), List.of()));
                store.saveEvidence(OWNER, world.snapshot());
            }
        }
        var experiment = new LabExperiment(OWNER, WORLD, SEED, config, mode, SimulationBudget.defaults(), store);
        while (experiment.active()) experiment.advance(false);
        assertEquals(LabExperiment.Phase.FINISHED, experiment.phase());
        assertEquals(config.durationSteps(), experiment.view().tick());
        long bytes = Files.size(directory.resolve(OWNER + ".lab.json"));
        assertTrue(bytes > LabPersistence.MAX_FILE_BYTES - 100_000 && bytes <= LabPersistence.MAX_FILE_BYTES);
        var saved = store.loadSnapshot(OWNER).orElseThrow();
        assertEquals(config, saved.config());
        assertEquals(experiment.view().stateHash(), saved.stateHash());
        experiment.close();
    }

    @Test void readOnlyReplayRemainsAvailableWhenTheSavedRunCannotFitItsFuture() throws Exception {
        var store = new LabPersistence(directory);
        WorldSnapshot saved;
        try (var world = new ResourceSandboxWorld(WORLD, SEED, dense(3000))) {
            while (world.tick() < 1600) world.step(new StepInput(world.tick(), List.of()));
            saved = world.snapshot();
            store.saveEvidence(OWNER, saved);
        }
        byte[] before = Files.readAllBytes(directory.resolve(OWNER + ".lab.json"));
        var replay = new LabExperiment(OWNER, "unused", 0, SandboxConfig.defaults(), LabExperiment.Mode.REPLAY,
                SimulationBudget.defaults(), store);
        while (replay.active()) replay.advance(false);
        assertEquals(LabExperiment.Phase.FINISHED, replay.phase());
        assertEquals("REPLAY_HASH_AND_EVENTS_VERIFIED", replay.message());
        assertEquals(saved.stateHash(), replay.view().stateHash());
        replay.close();
        assertArrayEquals(before, Files.readAllBytes(directory.resolve(OWNER + ".lab.json")));
    }

    @Test void interruptedCapacityValidationPreservesTheOriginalEvidenceAndInterruptFlag() throws Exception {
        var store = new LabPersistence(directory);
        try (var previous = new ResourceSandboxWorld("previous", 42, SandboxConfig.defaults())) {
            store.saveEvidence(OWNER, previous.snapshot());
        }
        Path file = directory.resolve(OWNER + ".lab.json");
        byte[] before = Files.readAllBytes(file);
        var experiment = new LabExperiment(OWNER, WORLD, SEED, dense(3000), LabExperiment.Mode.NEW,
                SimulationBudget.defaults(), store);
        Thread.currentThread().interrupt();
        try {
            assertTrue(assertThrows(IOException.class, () -> experiment.advance(false)).getMessage().contains("interrupted"));
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(LabExperiment.Phase.ERROR, experiment.phase());
        } finally { Thread.interrupted(); }
        experiment.close();
        assertArrayEquals(before, Files.readAllBytes(file));
        assertFalse(Files.exists(directory.resolve(OWNER + ".lab.json.tmp")));
    }

    private void assertPredictedSizeMatchesActualBytes(SandboxConfig config,
                                                      LabEvidenceCapacity.CapacityExceeded rejected) throws Exception {
        var mapper = new ObjectMapper();
        try (var world = new ResourceSandboxWorld(WORLD, SEED, config)) {
            while (world.tick() < rejected.tick() - 1) world.step(new StepInput(world.tick(), List.of()));
            assertTrue(mapper.writeValueAsBytes(new LabPersistence.Evidence(1, OWNER, world.snapshot())).length
                    <= LabPersistence.MAX_FILE_BYTES);
            world.step(new StepInput(world.tick(), List.of()));
            int actual = mapper.writeValueAsBytes(new LabPersistence.Evidence(1, OWNER, world.snapshot())).length;
            assertEquals(actual, rejected.bytes());
            assertTrue(actual > LabPersistence.MAX_FILE_BYTES);
        }
    }

    /** Establish the real storage failure independently of experiment admission and retain the last valid checkpoint. */
    private long proveFutureOverflow(SandboxConfig config) throws Exception {
        Path proofDirectory = directory.resolve("proof");
        var store = new LabPersistence(proofDirectory);
        try (var world = new ResourceSandboxWorld(WORLD, SEED, config)) {
            store.saveEvidence(OWNER, world.snapshot());
            while (true) {
                var result = world.step(new StepInput(world.tick(), List.of()));
                if (world.tick() % 100 == 0 || result.terminal()) {
                    byte[] previous = Files.readAllBytes(proofDirectory.resolve(OWNER + ".lab.json"));
                    try { store.saveEvidence(OWNER, world.snapshot()); }
                    catch (IOException overflow) {
                        assertTrue(overflow.getMessage().contains("4 MiB"));
                        assertArrayEquals(previous, Files.readAllBytes(proofDirectory.resolve(OWNER + ".lab.json")));
                        assertEquals(world.tick() - 100, store.loadSnapshot(OWNER).orElseThrow().tick());
                        System.out.printf("P1 dense fixture: firstOverflowTick=%d lastCheckpointBytes=%d%n", world.tick(), previous.length);
                        return world.tick();
                    }
                }
                if (result.terminal()) fail("Dense fixture did not exceed the evidence budget");
            }
        }
    }

    private SandboxConfig dense(long duration) {
        return new SandboxConfig(9, 5, 4, 1, duration, 100_000, 100_000, 6, SimulationBudget.defaults());
    }
}
