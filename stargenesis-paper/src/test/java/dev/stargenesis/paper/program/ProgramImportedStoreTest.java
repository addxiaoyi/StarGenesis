package dev.stargenesis.paper.program;

import dev.stargenesis.api.design.DesignDependency;
import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.sim.SimulationBudget;
import dev.stargenesis.design.*;
import dev.stargenesis.paper.runtime.DocumentWriteRace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.*;

class ProgramImportedStoreTest {
    @TempDir Path root;
    private static final UUID OWNER = new UUID(0, 301), OTHER = new UUID(0, 302);
    private static final DesignId ID = new DesignId("player:imported");

    @Test void editorSaveAndReopenRetainOriginAndPinsWhileUpdatingTheProgram() throws Exception {
        var store = store(); var initial = store.createImported(OWNER, ID, program(1), origin());
        var session = new ProgramSession(OWNER, ID, new ProgramWorkspace(initial.program()), initial, SimulationBudget.defaults());
        session.replace("value", PrimitiveCatalog.Operation.CONSTANT_INTEGER, List.of(), Map.of("value", "2"));
        session.save(store);
        var updated = store().load(OWNER, ID).orElseThrow();
        assertEquals(program(2), updated.program()); assertEquals(origin(), updated.origin());
        assertEquals(2, updated.schemaVersion()); assertNotEquals(initial.hash(), updated.hash());
        assertFalse(session.dirty); assertEquals(updated.hash(), session.baseHash);
        assertTrue(store.load(OTHER, ID).isEmpty()); assertTrue(store.list(OTHER).isEmpty());
        assertEquals(updated, store.save(OWNER, ID, updated.program(), updated.hash()));
    }

    @Test void existingV1AndV2DocumentsCannotBeReplacedByImportedCreation() throws Exception {
        var store = store(); var normal = store.save(OWNER, ID, program(1), "");
        assertThrows(IOException.class, () -> store.createImported(OWNER, ID, program(2), origin()));
        assertEquals(normal, store.load(OWNER, ID).orElseThrow()); assertNull(normal.origin());
        DesignId other = new DesignId("player:second");
        var imported = store.createImported(OWNER, other, program(3), origin());
        assertThrows(IOException.class, () -> store.createImported(OWNER, other, program(4), origin()));
        assertThrows(IOException.class, () -> store.save(OWNER, other, program(4), ""));
        assertEquals(imported, store.load(OWNER, other).orElseThrow());
    }

    @Test void importedCreateAndOrdinaryCreateShareTheLastQuotaSlotAcrossStores() throws Exception {
        var other = store();
        for (int i = 0; i < ProgramStore.MAX_PROGRAMS_PER_PLAYER - 1; i++)
            other.save(OWNER, new DesignId("player:existing-" + i), program(i), "");
        var writing = new CountDownLatch(1); var release = new CountDownLatch(1);
        var first = new ProgramStore(root, new TypedProgramCodec(), (file, bytes) -> {
            DocumentWriteRace.hold(writing, release); ProgramStore.writeAtomic(file, bytes);
        });
        var saved = DocumentWriteRace.rejectsContender(() -> first.createImported(OWNER, ID, program(1), origin()),
                () -> other.save(OWNER, new DesignId("player:overflow"), program(2), ""), writing, release);
        assertEquals(saved, other.load(OWNER, ID).orElseThrow());
        assertEquals(ProgramStore.MAX_PROGRAMS_PER_PLAYER, other.list(OWNER).size());
        assertThrows(IOException.class, () -> other.createImported(OWNER, new DesignId("player:another"), program(2), origin()));
    }

    @Test void concurrentEditsUseTheStoredOriginAndRejectTheStaleBaseHash() throws Exception {
        var other = store(); var initial = other.createImported(OWNER, ID, program(0), origin());
        var writing = new CountDownLatch(1); var release = new CountDownLatch(1);
        var first = new ProgramStore(root, new TypedProgramCodec(), (file, bytes) -> {
            DocumentWriteRace.hold(writing, release); ProgramStore.writeAtomic(file, bytes);
        });
        var saved = DocumentWriteRace.rejectsContender(() -> first.save(OWNER, ID, program(1), initial.hash()),
                () -> other.save(OWNER, ID, program(2), initial.hash()), writing, release);
        assertEquals(origin(), saved.origin()); assertEquals(saved, other.load(OWNER, ID).orElseThrow());
    }

    @Test void failedEditKeepsBothOriginalProgramAndOriginThenAllowsRetry() throws Exception {
        var store = store(); var initial = store.createImported(OWNER, ID, program(1), origin());
        byte[] before = Files.readAllBytes(onlyFile());
        var failing = new ProgramStore(root, new TypedProgramCodec(), (file, bytes) -> { throw new IOException("Before write"); });
        assertThrows(IOException.class, () -> failing.save(OWNER, ID, program(2), initial.hash()));
        assertArrayEquals(before, Files.readAllBytes(onlyFile()));
        var retry = store().save(OWNER, ID, program(3), initial.hash());
        assertEquals(origin(), retry.origin()); assertEquals(program(3), retry.program());
    }

    @Test void lostCommitReplyCannotPermitAnotherImportedCreation() throws Exception {
        var failing = new ProgramStore(root, new TypedProgramCodec(), (file, bytes) -> {
            ProgramStore.writeAtomic(file, bytes); throw new IOException("After atomic write");
        });
        assertThrows(IOException.class, () -> failing.createImported(OWNER, ID, program(1), origin()));
        var saved = store().load(OWNER, ID).orElseThrow();
        assertEquals(origin(), saved.origin());
        assertThrows(IOException.class, () -> store().createImported(OWNER, ID, program(2), origin()));
        assertEquals(saved, store().load(OWNER, ID).orElseThrow());
    }

    @Test void damagedOriginCannotBeDiscardedByAnOrdinarySave() throws Exception {
        var store = store(); var saved = store.createImported(OWNER, ID, program(1), origin());
        Path file = onlyFile(); Files.writeString(file, Files.readString(file).replace("publisher.key", "publisher.other"));
        byte[] damaged = Files.readAllBytes(file);
        assertThrows(IOException.class, () -> store.save(OWNER, ID, program(2), saved.hash()));
        assertThrows(IOException.class, () -> store.load(OWNER, ID));
        assertThrows(IOException.class, () -> store.list(OWNER));
        assertArrayEquals(damaged, Files.readAllBytes(file));
    }

    @Test void pendingUnsavedEditorCannotOverwriteACloneCreatedUnderItsId() throws Exception {
        var workspace = new ProgramWorkspace(program(1));
        var pending = new ProgramSession(OWNER, ID, workspace, null, SimulationBudget.defaults());
        var saved = store().createImported(OWNER, ID, program(2), origin());
        assertThrows(IOException.class, () -> pending.save(store()));
        assertSame(workspace, pending.workspace); assertTrue(pending.dirty); assertEquals("", pending.baseHash);
        assertEquals(saved, store().load(OWNER, ID).orElseThrow());
    }

    private ProgramStore store() throws IOException { return new ProgramStore(root, new TypedProgramCodec()); }
    private Path onlyFile() throws IOException {
        try (var files = Files.list(root.resolve(OWNER.toString()))) { return files.filter(p -> p.toString().endsWith(".json")).findFirst().orElseThrow(); }
    }
    private static ProgramIR program(int value) {
        return new ProgramIR(List.of(new ProgramIR.Instruction("value", PrimitiveCatalog.Operation.CONSTANT_INTEGER,
                List.of(), Map.of("value", Integer.toString(value)))), 32);
    }
    private static ProgramOrigin origin() {
        return new ProgramOrigin("publisher.key", OTHER, new DesignId("publisher:original"), "2.3.4", "1".repeat(64),
                ProgramCompiler.IDENTITY, List.of(new DesignDependency(new DesignId("publisher:unresolved"), "3.4.5", "2".repeat(64))));
    }
}
