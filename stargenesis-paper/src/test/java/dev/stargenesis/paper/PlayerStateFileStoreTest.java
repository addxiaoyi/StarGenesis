package dev.stargenesis.paper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PlayerStateFileStoreTest {
    @TempDir Path directory;
    private final UUID owner = new UUID(0, 1);

    private static byte[] goldenRecord() {
        return HexFormat.of().parseHex("534750530000000100000000000000000000000000000001000770726f6772616d"
                + "00000002000564726166740000000101000573617665640000000102"
                + "3644f35da28d07693e547b45421db5e6c1bd14165ce337f99e8d68f326b9b5a2");
    }

    @Test void keepsVersionOneWireBytesForBothFieldOrders() throws IOException {
        var store = new PlayerStateFileStore(directory);
        var fields = new java.util.LinkedHashMap<String, byte[]>();
        fields.put("saved", new byte[] {2}); fields.put("draft", new byte[] {1});
        store.save(owner, "program", fields);
        assertArrayEquals(goldenRecord(), Files.readAllBytes(store.path(owner, "program")));
        store.save(owner, "program", new TreeMap<>(fields));
        assertArrayEquals(goldenRecord(), Files.readAllBytes(store.path(owner, "program")));
    }

    @Test void validChecksumCannotMakeTheChecksumTrailerPartOfAField() throws Exception {
        var store = new PlayerStateFileStore(directory);
        store.save(owner, "program", Map.of());
        byte[] encoded = goldenRecord();
        // The final field claims its one payload byte plus all 32 checksum bytes.
        ByteBuffer.wrap(encoded).putInt(56, 33);
        byte[] checksum = MessageDigest.getInstance("SHA-256").digest(Arrays.copyOf(encoded, 61));
        System.arraycopy(checksum, 0, encoded, 61, checksum.length);
        Files.write(store.path(owner, "program"), encoded);
        IOException failure = assertThrows(IOException.class, () -> store.load(owner, "program"));
        assertEquals("Invalid player state field length", failure.getMessage());
    }

    @Test void preservesTheConservativeWriterBudgetAtItsBoundary() throws IOException {
        var store = new PlayerStateFileStore(directory);
        var fields = new TreeMap<String, byte[]>();
        int fieldSize = (PlayerStateFileStore.MAX_RECORD_BYTES - 128 - 70 * 8) / 8;
        for (int i = 0; i < 8; i++) {
            byte[] value = new byte[fieldSize]; Arrays.fill(value, (byte) (i + 1)); fields.put("k" + i, value);
        }
        store.save(owner, "program", fields);
        byte[] committed = Files.readAllBytes(store.path(owner, "program"));
        var restored = store.load(owner, "program").orElseThrow();
        fields.forEach((key, value) -> assertArrayEquals(value, restored.get(key)));
        fields.put("k0", Arrays.copyOf(fields.get("k0"), fieldSize + 1));
        assertThrows(IllegalArgumentException.class, () -> store.save(owner, "program", fields));
        assertArrayEquals(committed, Files.readAllBytes(store.path(owner, "program")));
    }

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
