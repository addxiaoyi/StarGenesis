package dev.stargenesis.paper.communication;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Byte-budget boundaries using valid histories padded with JSON whitespace, not a throughput benchmark. */
class RadioJournalCapacityTest {
    private static final UUID ALICE = new UUID(0, 91), BOB = new UUID(0, 92);
    private static final Set<VirtualMessageBus.ProtocolKey> INSTALLED = Set.of(
            RadioProtocol.key(), ServiceContractDefinition.key());
    private static final VirtualMessageBus.Endpoint ENDPOINT = new VirtualMessageBus.Endpoint("capacity", 0, 0, 0, 16);
    @TempDir Path directory;

    @Test void fullArchiveBytesAllowRecoveryAndActiveWritesButRefuseAnotherRotation() throws Exception {
        createPaddedJournal(6);
        assertEquals(RadioPersistence.MAX_TOTAL_BYTES,
                archiveBytes() + 2 * RadioPersistence.MAX_FILE_BYTES);
        var hashes = archiveHashes(6);
        try (var service = service()) {
            assertEquals(6, service.archiveCount());
            assertEquals(0, service.participantCount());
            join(service);
            assertArchivedRetries(service, 6);
            deliver(service, 7);
            service.advance(); // The unsaved clock must also survive a rejected rotation.
            var before = service.radioSnapshot();
            byte[] committed = Files.readAllBytes(file());
            assertTrue(assertThrows(IOException.class, service::rotate).getMessage().contains("archive bytes exceed budget"));
            assertEquals(before, service.radioSnapshot());
            assertEquals(6, service.archiveCount());
            assertEquals(2, service.participantCount());
            assertArrayEquals(committed, Files.readAllBytes(file()));
            assertFalse(Files.exists(archive(7)));
            service.flush();
            try (var restored = service()) { assertEquals(before, restored.radioSnapshot()); }
        }
        assertEquals(hashes, archiveHashes(6));
        try (var recovered = service()) {
            assertArchivedRetries(recovered, 7);
            assertEquals(1, recovered.retainedEvidenceCount());
        }
    }

    @Test void preparedSlotUsesTheByteBudgetAndCanBeReplacedWithoutChangingCommittedHistory() throws Exception {
        createPaddedJournal(5);
        var hashes = archiveHashes(5);
        pad(archive(6), RadioPersistence.MAX_FILE_BYTES); // An unreferenced preparation is not authoritative history.
        assertEquals(RadioPersistence.MAX_TOTAL_BYTES,
                archiveBytes() + 2 * RadioPersistence.MAX_FILE_BYTES);
        try (var service = service()) {
            assertEquals(5, service.archiveCount());
            join(service);
            deliver(service, 6);
            assertEquals(RadioPersistence.MAX_FILE_BYTES, Files.size(archive(6)));
            assertEquals(6, service.rotate());
            assertTrue(Files.size(archive(6)) < RadioPersistence.MAX_FILE_BYTES);
            assertEquals(hashes, archiveHashes(5));
            assertFalse(Files.exists(archiveDirectory().resolve("archive.tmp")));
        }
        try (var recovered = service()) {
            assertEquals(6, recovered.archiveCount());
            assertEquals(0, recovered.retainedEvidenceCount());
            assertArchivedRetries(recovered, 6);
        }
    }

    @Test void oneExtraPreparedByteRejectsRecoveryAndSaveWithoutChangingCommittedFiles() throws Exception {
        createPaddedJournal(6);
        var store = store();
        var original = store.load().orElseThrow();
        byte[] committed = Files.readAllBytes(file());
        var hashes = archiveHashes(6);
        Files.write(archive(7), new byte[]{' '});
        assertEquals(RadioPersistence.MAX_TOTAL_BYTES + 1,
                archiveBytes() + 2 * RadioPersistence.MAX_FILE_BYTES);
        assertTrue(assertThrows(IOException.class, this::service).getMessage().contains("archive directory bytes exceed budget"));
        var bus = new VirtualMessageBus(original.radio().tick(), 8);
        var contracts = new ContractRuntime(ServiceContractDefinition.contract(), ServiceContractDefinition.protocol(),
                original.radio().tick(), ContractRuntime.MAX_RETAINED_CONTRACTS);
        assertTrue(assertThrows(IOException.class, () -> store.save(bus, contracts))
                .getMessage().contains("archive directory bytes exceed budget"));
        assertArrayEquals(committed, Files.readAllBytes(file()));
        assertEquals(hashes, archiveHashes(6));
        assertArrayEquals(new byte[]{' '}, Files.readAllBytes(archive(7)));
        assertFalse(Files.exists(directory.resolve("radio-state.json.tmp")));
    }

    private void createPaddedJournal(int count) throws Exception {
        try (var service = service()) {
            join(service);
            for (int sequence = 1; sequence <= count; sequence++) {
                deliver(service, sequence);
                assertEquals(sequence, service.rotate());
            }
        }
        var mapper = new ObjectMapper();
        var journal = (ObjectNode) mapper.readTree(Files.readAllBytes(file()));
        for (int generation = 1; generation <= count; generation++) {
            pad(archive(generation), RadioPersistence.MAX_FILE_BYTES);
            var reference = (ObjectNode) journal.withArray("archives").get(generation - 1);
            reference.put("bytes", Files.size(archive(generation)));
            reference.put("sha256", hash(archive(generation)));
        }
        Files.write(file(), mapper.writeValueAsBytes(journal));
    }

    /** Bound fixture memory independently of the 96 MiB archive budget. */
    private void pad(Path path, long bytes) throws IOException {
        byte[] block = new byte[8192];
        Arrays.fill(block, (byte) ' ');
        long remaining = bytes - (Files.exists(path) ? Files.size(path) : 0);
        assertTrue(remaining >= 0);
        try (var output = Files.newOutputStream(path, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            while (remaining > 0) {
                int count = (int) Math.min(block.length, remaining);
                output.write(block, 0, count);
                remaining -= count;
            }
        }
        assertEquals(bytes, Files.size(path));
    }

    private Map<Integer, String> archiveHashes(int count) throws Exception {
        var hashes = new java.util.TreeMap<Integer, String>();
        for (int generation = 1; generation <= count; generation++) hashes.put(generation, hash(archive(generation)));
        return hashes;
    }

    private String hash(Path path) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(path)) {
            byte[] block = new byte[8192];
            int count;
            while ((count = input.read(block)) != -1) digest.update(block, 0, count);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private long archiveBytes() throws IOException {
        long bytes = 0;
        try (var entries = Files.newDirectoryStream(archiveDirectory())) {
            for (Path path : entries) bytes += Files.size(path);
        }
        return bytes;
    }

    private void assertArchivedRetries(RadioService service, int count) throws Exception {
        for (int sequence = 1; sequence <= count; sequence++) {
            assertFalse(service.send(ALICE, RadioProtocol.protocol(), BOB, sequence, payload(sequence)).queued());
            int current = sequence;
            assertThrows(IllegalArgumentException.class,
                    () -> service.send(ALICE, RadioProtocol.protocol(), BOB, current, payload(current + 1)));
        }
    }

    private void deliver(RadioService service, int sequence) throws Exception {
        assertTrue(service.send(ALICE, RadioProtocol.protocol(), BOB, sequence, payload(sequence)).queued());
        service.advance();
        assertTrue(service.acknowledge(BOB, service.poll(BOB, 1).getFirst()));
    }

    private void join(RadioService service) {
        service.join(ALICE, ENDPOINT, INSTALLED);
        service.join(BOB, ENDPOINT, INSTALLED);
    }

    private Map<String, String> payload(int sequence) {
        return Map.of("sequence", Integer.toString(sequence), "channel", "capacity", "value", "saved");
    }

    private RadioService service() throws IOException { return new RadioService(store(), 8); }
    private RadioPersistence store() throws IOException {
        return new RadioPersistence(file(), RadioProtocol.protocol(), ServiceContractDefinition.protocol(),
                ServiceContractDefinition.contract());
    }
    private Path file() { return directory.resolve("radio-state.json"); }
    private Path archiveDirectory() { return directory.resolve("radio-state.json.archives"); }
    private Path archive(int generation) {
        return archiveDirectory().resolve(String.format(java.util.Locale.ROOT, "segment-%04d.json", generation));
    }
}
