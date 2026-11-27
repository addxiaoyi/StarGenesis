package dev.stargenesis.paper.program;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.design.PrimitiveCatalog;
import dev.stargenesis.design.ProgramIR;
import dev.stargenesis.design.TypedProgramCodec;
import dev.stargenesis.paper.runtime.DocumentWriteRace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.file.Files;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.*;

class ProgramStoreConcurrencyTest {
    private static final UUID OWNER = new UUID(0, 952);
    private static final DesignId ID = new DesignId("player:concurrent-program");
    @TempDir Path root;

    @Test void concurrentCreationCannotReplaceTheFirstDocument() throws Exception { race(false, false); }
    @Test void concurrentSaveRechecksTheCommittedHash() throws Exception { race(true, false); }
    @Test void concurrentCreationCannotExceedTheLastDirectorySlot() throws Exception { race(false, true); }

    private void race(boolean update, boolean lastSlot) throws Exception {
        var other = new ProgramStore(root, new TypedProgramCodec());
        String base = update ? other.save(OWNER, ID, program(0), "").hash() : "";
        if (lastSlot) for (int i = 0; i < ProgramStore.MAX_PROGRAMS_PER_PLAYER - 1; i++)
            other.save(OWNER, new DesignId("player:seed-" + i), program(i), "");
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = new ProgramStore(root, new TypedProgramCodec(), (file, bytes) -> {
            DocumentWriteRace.hold(writing, release);
            ProgramStore.writeAtomic(file, bytes);
        });
        var contenderId = lastSlot ? new DesignId("player:last-slot") : ID;
        var saved = DocumentWriteRace.rejectsContender(() -> first.save(OWNER, ID, program(1), base),
                () -> other.save(OWNER, contenderId, program(2), base), writing, release);
        assertEquals(saved, other.load(OWNER, ID).orElseThrow());
        assertEquals(lastSlot ? ProgramStore.MAX_PROGRAMS_PER_PLAYER : 1, other.list(OWNER).size());
    }

    private static ProgramIR program(int value) {
        return new ProgramIR(List.of(new ProgramIR.Instruction("value", PrimitiveCatalog.Operation.CONSTANT_INTEGER,
                List.of(), Map.of("value", Integer.toString(value)))), 32);
    }

    @Test void failedPublicationKeepsTheSavedBytesAndReleasesTheDirectoryLock() throws Exception {
        var store = new ProgramStore(root, new TypedProgramCodec());
        var saved = store.save(OWNER, ID, program(1), "");
        Path file;
        try (var files = Files.list(root.resolve(OWNER.toString()))) { file = files.findFirst().orElseThrow(); }
        byte[] before = Files.readAllBytes(file);
        var failing = new ProgramStore(root, new TypedProgramCodec(), (target, bytes) -> { throw new IOException("Injected"); });
        assertThrows(IOException.class, () -> failing.save(OWNER, ID, program(2), saved.hash()));
        assertArrayEquals(before, Files.readAllBytes(file));
        var retry = new ProgramStore(root, new TypedProgramCodec());
        var updated = retry.save(OWNER, ID, program(3), saved.hash());
        assertEquals(updated, store.load(OWNER, ID).orElseThrow());
    }
}
