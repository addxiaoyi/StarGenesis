package dev.stargenesis.sim;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

class EcologyStateHashTest {
    @ParameterizedTest
    @ValueSource(strings = {"boundary-22", "boundary-23", "boundary-24", "max-network"})
    void previouslyHashedStatesRestoreAndAdvanceWithoutChangingCheckpointBytes(String name) throws IOException {
        // Baseline fixtures hash 2047/2048/2049 bytes and a maximum reaction network. The
        // independent fixture audit also checks matter, energy and the complete SHA-256 input.
        byte[] original = fixture(name);
        EcologyCheckpoint checkpoint = EcologyCheckpointCodec.decode(original);
        try (EcologyWorld world = EcologyWorld.restore(checkpoint)) {
            assertEquals(checkpoint.snapshot().stateHash(), world.stateHash());
            assertEquals(checkpoint.snapshot(), world.snapshot());
            assertArrayEquals(original, EcologyCheckpointCodec.encode(world.checkpoint()));

            EcologyStepResult next = world.step();
            EcologyCheckpoint expected = EcologyCheckpointCodec.decode(fixture(name + "-next"));
            assertEquals(expected.snapshot().stateHash(), next.stateHash());
            assertEquals(expected.snapshot(), world.snapshot());
            assertArrayEquals(fixture(name + "-next"), EcologyCheckpointCodec.encode(world.checkpoint()));
            assertEquals(expected.snapshot().stateHash(), world.stateHash());
        }
    }

    private static byte[] fixture(String name) throws IOException {
        try (var input = EcologyStateHashTest.class.getResourceAsStream("/ecology-hash/" + name + ".checkpoint")) {
            assertNotNull(input, name);
            return input.readAllBytes();
        }
    }
}
