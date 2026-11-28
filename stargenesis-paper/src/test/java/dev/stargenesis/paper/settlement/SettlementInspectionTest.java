package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.SettlementSaga;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.stargenesis.paper.settlement.SettlementDiagnosticFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class SettlementInspectionTest {
    @TempDir Path directory;

    @Test void missingInspectionDoesNotCreateLockOrSnapshotFiles() throws Exception {
        var reads = new AtomicInteger();
        var store = new FileSettlementSagaRepository(directory, file -> { reads.incrementAndGet(); return FileSettlementSagaRepository.readSnapshot(file); });
        assertTrue(store.inspect(ID).isEmpty());
        assertEquals(0, reads.get());
        try (var paths = Files.list(directory)) { assertEquals(0, paths.count()); }
    }

    @Test void fixedLegacySnapshotKeepsItsBytesAndUnboundIdentity() throws Exception {
        byte[] legacy;
        try (var input = getClass().getResourceAsStream("/settlement-v1-paid.json")) {
            assertNotNull(input);
            legacy = input.readAllBytes();
        }
        UUID id = new UUID(0, 1103);
        Path file = directory.resolve(id + ".settlement.json");
        Files.write(file, legacy);
        var value = new FileSettlementSagaRepository(directory).inspect(id).orElseThrow();
        assertEquals(SettlementSaga.State.PAYMENT_APPLIED, value.saga().state());
        assertEquals(1, value.saga().revision());
        assertTrue(value.authorityBinding().isEmpty());
        assertTrue(value.reviews().isEmpty());
        assertArrayEquals(legacy, Files.readAllBytes(file));
        try (var paths = Files.list(directory)) { assertEquals(List.of(file), paths.toList()); }
    }

    @Test void reviewedLegacySnapshotReturnsItsEntireHistoryWithoutAdoptingABinding() throws Exception {
        var store = new FileSettlementSagaRepository(directory);
        seed(store, false, 2);
        byte[] before = Files.readAllBytes(file());
        var value = new FileSettlementSagaRepository(directory).inspect(ID).orElseThrow();
        assertEquals(3, value.saga().revision());
        assertEquals(store.reviews(ID), value.reviews());
        assertEquals(2, value.reviews().size());
        assertTrue(value.authorityBinding().isEmpty());
        assertArrayEquals(before, Files.readAllBytes(file()));
    }

    @Test void boundSnapshotRetainsAllSixteenReviewsAndCannotBeMutated() throws Exception {
        var store = new FileSettlementSagaRepository(directory);
        seed(store, true, 16);
        byte[] before = Files.readAllBytes(file());
        var value = new FileSettlementSagaRepository(directory).inspect(ID).orElseThrow();
        assertEquals(17, value.saga().revision());
        assertEquals(BINDING, value.authorityBinding().orElseThrow());
        assertEquals(store.reviews(ID), value.reviews());
        assertEquals(16, value.reviews().size());
        assertThrows(UnsupportedOperationException.class, () -> value.reviews().clear());
        assertArrayEquals(before, Files.readAllBytes(file()));
    }

    @Test void replacementDuringInspectionCannotMixOldStateAndNewReviewHistory() throws Exception {
        var writer = new FileSettlementSagaRepository(directory);
        seed(writer, true, 0);
        var replace = new AtomicBoolean(true);
        var reads = new AtomicInteger();
        var reader = new FileSettlementSagaRepository(directory, file -> {
            byte[] captured = FileSettlementSagaRepository.readSnapshot(file);
            reads.incrementAndGet();
            if (replace.getAndSet(false)) {
                var initial = initial();
                var stopped = new SettlementSaga(1, initial.request(), initial.permit(), SettlementSaga.State.MANUAL_REVIEW,
                        1, "EXTERNAL_OUTCOME_UNKNOWN");
                writer.replace(stopped, 0);
                writer.commitReview(nextReview(stopped, List.of(), 0));
            }
            return captured;
        });
        var old = reader.inspect(ID).orElseThrow();
        assertEquals(initial(), old.saga());
        assertEquals(List.of(), old.reviews());
        assertEquals(BINDING, old.authorityBinding().orElseThrow());
        assertEquals(1, reads.get());
        var current = reader.inspect(ID).orElseThrow();
        assertEquals(2, current.saga().revision());
        assertEquals(List.of(nextReview(new SettlementSaga(1, initial().request(), initial().permit(),
                SettlementSaga.State.MANUAL_REVIEW, 1, "EXTERNAL_OUTCOME_UNKNOWN"), List.of(), 0)), current.reviews());
        assertEquals(current.saga(), current.reviews().getFirst().after());
        assertEquals(2, reads.get());
        assertEquals(initial(), old.saga());
    }

    @Test void inspectionCanReadLastCommittedEvidenceWhileAnOperationHoldsTheLock() throws Exception {
        var store = new FileSettlementSagaRepository(directory);
        seed(store, true, 0);
        byte[] before = Files.readAllBytes(file());
        try (var channel = FileChannel.open(directory.resolve(ID + ".lock"), StandardOpenOption.WRITE);
             var ignored = channel.lock()) {
            assertEquals(initial(), new FileSettlementSagaRepository(directory).inspect(ID).orElseThrow().saga());
        }
        assertArrayEquals(before, Files.readAllBytes(file()));
    }

    @Test void malformedOversizedOrMisidentifiedFilesDoNotProducePartialInspections() throws Exception {
        var store = new FileSettlementSagaRepository(directory);
        for (String content : List.of("null", "{}", "{\"schemaVersion\":3}", " ".repeat(65 * 1024))) {
            Files.writeString(file(), content);
            assertThrows(FileSettlementSagaRepository.SagaStorageException.class, () -> store.inspect(ID));
            assertEquals(content, Files.readString(file()));
        }
        Files.delete(file());
        seed(store, true, 1);
        byte[] original = Files.readAllBytes(file());
        UUID different = new UUID(0, 7999);
        Path other = directory.resolve(different + ".settlement.json");
        Files.write(other, original);
        assertThrows(FileSettlementSagaRepository.SagaStorageException.class, () -> store.inspect(different));
        assertArrayEquals(original, Files.readAllBytes(other));
    }

    @Test void removedOrNonDirectoryRootIsAnErrorInsteadOfAnEmptyCatalog() throws Exception {
        Path root = directory.resolve("sagas");
        var store = new FileSettlementSagaRepository(root);
        Files.delete(root);
        assertThrows(FileSettlementSagaRepository.SagaStorageException.class, () -> store.inspect(ID));
        Files.writeString(root, "not a directory");
        assertThrows(FileSettlementSagaRepository.SagaStorageException.class, () -> store.inspect(ID));
        assertEquals("not a directory", Files.readString(root));
    }

    @Test void migratedInspectionRetainsOriginalAuditAlongsideCurrentReviews() throws Exception {
        var store = new FileSettlementSagaRepository(directory);
        seed(store, false, 2);
        var migration = migrate(store, "fixture:migration");
        byte[] before = Files.readAllBytes(file());
        var value = new FileSettlementSagaRepository(directory).inspect(ID).orElseThrow();
        assertEquals(migration, value.bindingMigration().orElseThrow());
        assertEquals(migration.source().saga(), value.saga());
        assertEquals(migration.source().reviews(), value.reviews());
        assertEquals(BINDING, value.authorityBinding().orElseThrow());
        assertThrows(UnsupportedOperationException.class, () -> value.bindingMigration().orElseThrow().source().reviews().clear());
        assertArrayEquals(before, Files.readAllBytes(file()));
    }

    @Test void concurrentMigrationCannotMixLegacySnapshotWithNewBindingOrAudit() throws Exception {
        var writer = new FileSettlementSagaRepository(directory);
        seed(writer, false, 1);
        var replace = new AtomicBoolean(true);
        var reads = new AtomicInteger();
        var reader = new FileSettlementSagaRepository(directory, file -> {
            byte[] captured = FileSettlementSagaRepository.readSnapshot(file);
            reads.incrementAndGet();
            if (replace.getAndSet(false)) migrate(writer, "fixture:migration");
            return captured;
        });
        var old = reader.inspect(ID).orElseThrow();
        assertEquals(1, reads.get());
        assertTrue(old.authorityBinding().isEmpty());
        assertTrue(old.bindingMigration().isEmpty());
        var current = reader.inspect(ID).orElseThrow();
        assertEquals(2, reads.get());
        assertEquals(BINDING, current.authorityBinding().orElseThrow());
        assertEquals(old.saga(), current.bindingMigration().orElseThrow().source().saga());
        assertEquals(old.reviews(), current.bindingMigration().orElseThrow().source().reviews());
        assertTrue(old.bindingMigration().isEmpty());
    }

    @Test void fabricatedInspectionCannotAttachAnAuditToAnotherBindingOrMissingHistory() throws Exception {
        var store = new FileSettlementSagaRepository(directory);
        seed(store, false, 1);
        var migration = migrate(store, "fixture:migration");
        var value = store.inspect(ID).orElseThrow();
        assertThrows(IllegalArgumentException.class, () -> new FileSettlementSagaRepository.Inspection(value.saga(), value.reviews(),
                java.util.Optional.empty(), value.bindingMigration()));
        assertThrows(IllegalArgumentException.class, () -> new FileSettlementSagaRepository.Inspection(value.saga(), List.of(),
                value.authorityBinding(), java.util.Optional.of(migration)));
        assertThrows(IllegalArgumentException.class, () -> new FileSettlementSagaRepository.Inspection(initial(), value.reviews(),
                value.authorityBinding(), value.bindingMigration()));
        assertTrue(new FileSettlementSagaRepository.Inspection(initial(), List.of(), java.util.Optional.empty()).bindingMigration().isEmpty());
    }

    private Path file() { return directory.resolve(ID + ".settlement.json"); }
}
