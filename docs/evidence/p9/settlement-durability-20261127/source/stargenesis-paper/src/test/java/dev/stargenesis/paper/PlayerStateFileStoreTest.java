package dev.stargenesis.paper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PlayerStateFileStoreTest {
    @TempDir Path directory;
    private final UUID owner = new UUID(0, 1);

    @Test void restoresBothFieldsAfterRecreatingTheStore() throws IOException {
        var store = new PlayerStateFileStore(directory);
        assertTrue(store.load(owner, "program").isEmpty());
        store.save(owner, "program", Map.of("draft", new byte[] {1}, "saved", new byte[] {2}));
        var reloaded = new PlayerStateFileStore(directory).load(owner, "program").orElseThrow();
        assertArrayEquals(new byte[] {1}, reloaded.get("draft"));
        assertArrayEquals(new byte[] {2}, reloaded.get("saved"));
        reloaded.get("draft")[0] = 10;
        assertArrayEquals(new byte[] {1}, store.load(owner, "program").orElseThrow().get("draft"));
    }

    @Test void failedCommitPreservesBothPreviousFieldsAndCleansTemporaryFile() throws IOException {
        var store = new PlayerStateFileStore(directory);
        store.save(owner, "program", Map.of("draft", new byte[] {1}, "saved", new byte[] {2}));
        byte[] before = Files.readAllBytes(store.path(owner, "program"));
        var failing = new PlayerStateFileStore(directory, (temporary, target) -> {
            assertTrue(Files.size(temporary) > 60);
            throw new IOException("failure at the commit boundary");
        });
        assertThrows(IOException.class, () -> failing.save(owner, "program",
                Map.of("draft", new byte[] {3}, "saved", new byte[] {4})));
        assertArrayEquals(before, Files.readAllBytes(store.path(owner, "program")));
        try (var paths = Files.list(store.path(owner, "program").getParent())) {
            assertEquals(1, paths.count());
        }
    }

    @Test void rejectsCorruptionAndRecordsCopiedToAnotherPlayerOrFeature() throws IOException {
        var store = new PlayerStateFileStore(directory);
        store.save(owner, "lab", Map.of("checkpoint", new byte[] {1, 2, 3}));
        byte[] committed = Files.readAllBytes(store.path(owner, "lab"));
        UUID another = new UUID(0, 2);
        store.save(another, "lab", Map.of());
        Files.write(store.path(another, "lab"), committed);
        assertThrows(IOException.class, () -> store.load(another, "lab"));
        Files.write(store.path(owner, "ecology"), committed);
        assertThrows(IOException.class, () -> store.load(owner, "ecology"));
        committed[30] ^= 1;
        Files.write(store.path(owner, "lab"), committed);
        assertThrows(IOException.class, () -> store.load(owner, "lab"));
    }

    @Test void rejectsOversizedRecordsAndInvalidNamesWithoutChangingCommittedState() throws IOException {
        var store = new PlayerStateFileStore(directory);
        store.save(owner, "lab", Map.of("checkpoint", new byte[] {1}));
        byte[] before = Files.readAllBytes(store.path(owner, "lab"));
        assertThrows(IllegalArgumentException.class, () -> store.save(owner, "../elsewhere", Map.of()));
        assertThrows(IllegalArgumentException.class, () -> store.save(owner, "lab", Map.of("../key", new byte[] {2})));
        assertThrows(IllegalArgumentException.class, () -> store.save(owner, "lab",
                Map.of("checkpoint", new byte[PlayerStateFileStore.MAX_FIELD_BYTES + 1])));
        assertArrayEquals(before, Files.readAllBytes(store.path(owner, "lab")));
        Files.write(store.path(owner, "lab"), new byte[PlayerStateFileStore.MAX_RECORD_BYTES + 1]);
        assertThrows(IOException.class, () -> store.load(owner, "lab"));
    }

    @Test void refusesLinksForPlayerDirectoriesAndRecords() throws IOException {
        org.junit.jupiter.api.Assumptions.assumeFalse(System.getProperty("os.name").startsWith("Windows"));
        var store = new PlayerStateFileStore(directory);
        store.save(owner, "lab", Map.of());
        Path outside = directory.resolve("outside");
        Files.createDirectory(outside);
        UUID another = new UUID(0, 2);
        Files.createSymbolicLink(store.path(another, "lab").getParent(), outside);
        assertThrows(IOException.class, () -> store.load(another, "lab"));
        assertThrows(IOException.class, () -> store.save(another, "lab", Map.of()));
        Path checkpoint = store.path(owner, "lab");
        Files.delete(checkpoint);
        Files.createSymbolicLink(checkpoint, outside.resolve("other.state"));
        assertThrows(IOException.class, () -> store.load(owner, "lab"));
        assertThrows(IOException.class, () -> store.save(owner, "lab", Map.of()));
        assertFalse(Files.exists(outside.resolve("other.state")));
    }
}
