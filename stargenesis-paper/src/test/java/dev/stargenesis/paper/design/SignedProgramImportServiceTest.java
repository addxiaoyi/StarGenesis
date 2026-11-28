package dev.stargenesis.paper.design;

import dev.stargenesis.api.design.*;
import dev.stargenesis.design.*;
import dev.stargenesis.paper.program.ProgramStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;

import static dev.stargenesis.paper.design.DesignCommandFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class SignedProgramImportServiceTest {
    @TempDir Path root;
    private static final DesignId SOURCE = new DesignId("publisher:program"), TARGET = new DesignId("player:copy");

    @Test void copiesCompiledInstructionsBudgetAndHistoricalSourceIntoPrivateStore() throws Exception {
        var f = new Fixture(root); var source = f.shared(); var before = savedData(root.resolve("imports"));
        var saved = f.service.cloneProgram(OWNER, SOURCE, TARGET);
        assertEquals(OWNER, saved.author()); assertEquals(TARGET, saved.id()); assertEquals(2, saved.schemaVersion());
        assertEquals(37, saved.program().maxInstructionsPerStep());
        assertEquals(List.of(new ProgramIR.Instruction("value", PrimitiveCatalog.Operation.CONSTANT_INTEGER, List.of(), Map.of("value", "7")),
                new ProgramIR.Instruction("wait", PrimitiveCatalog.Operation.WAIT, List.of(), Map.of())), saved.program().instructions());
        assertEquals(new ProgramOrigin(KEY, OTHER, SOURCE, "2.3.4", source.metadata().hash(), ProgramCompiler.IDENTITY,
                source.metadata().dependencies()), saved.origin());
        assertEquals(saved, new ProgramStore(root.resolve("programs"), new TypedProgramCodec()).load(OWNER, TARGET).orElseThrow());
        assertTrue(f.programs.load(OTHER, TARGET).isEmpty()); assertTrue(f.programs.list(OTHER).isEmpty());
        assertEquals(before, savedData(root.resolve("imports")));
    }

    @Test void unresolvedDependenciesRemainHistoricalDeclarationsAcrossOrdinaryEdits() throws Exception {
        var f = new Fixture(root); var source = f.shared();
        var saved = f.service.cloneProgram(OWNER, SOURCE, TARGET);
        var edited = new ProgramIR(List.of(new ProgramIR.Instruction("rest", PrimitiveCatalog.Operation.WAIT, List.of(), Map.of())), 1);
        var updated = f.programs.save(OWNER, TARGET, edited, saved.hash());
        assertEquals(source.metadata().dependencies(), updated.origin().dependencies());
        assertEquals(saved.origin(), updated.origin()); assertEquals(edited, updated.program());
        assertEquals(1, f.imports.list(OWNER).size());
    }

    @Test void publisherTrustDoesNotGrantReadOrCloneLicenses() throws Exception {
        int index = 0;
        for (var permissions : List.of(new DesignPermissions(false, true, Set.of()),
                new DesignPermissions(true, false, Set.of()), new DesignPermissions(false, false, Set.of(OWNER)))) {
            var f = new Fixture(root.resolve("denied-" + index++)); f.stage(OTHER, permissions, nodes(), List.of());
            assertThrows(SecurityException.class, () -> f.service.cloneProgram(OWNER, SOURCE, TARGET));
            assertTrue(f.programs.list(OWNER).isEmpty());
        }
    }

    @Test void originalAuthorAndExplicitLicensedReaderCanCreatePrivateCopies() throws Exception {
        var own = new Fixture(root.resolve("own")); own.stage(OWNER, new DesignPermissions(false, false, Set.of()), nodes(), List.of());
        assertEquals(OWNER, own.service.cloneProgram(OWNER, SOURCE, TARGET).author());
        var editor = new Fixture(root.resolve("reader")); editor.stage(OTHER, new DesignPermissions(false, true, Set.of(OWNER)), nodes(), List.of());
        assertEquals(OWNER, editor.service.cloneProgram(OWNER, SOURCE, TARGET).author());
    }

    @Test void anotherPlayersPrivateImportCannotBeRead() throws Exception {
        var f = new Fixture(root); f.shared();
        assertThrows(IOException.class, () -> f.service.cloneProgram(OTHER, SOURCE, TARGET));
        assertTrue(f.programs.list(OTHER).isEmpty());
    }

    @Test void revokedPublisherBlocksNewCopiesButExistingPrivateEditsRemainUsable() throws Exception {
        var f = new Fixture(root); f.shared(); var saved = f.service.cloneProgram(OWNER, SOURCE, TARGET);
        new PublisherKeyStore(root.resolve("trusted-publishers")).revoke(KEY, "test withdrawal");
        assertThrows(IOException.class, () -> f.service.cloneProgram(OWNER, SOURCE, new DesignId("player:next")));
        assertEquals(saved, f.programs.load(OWNER, TARGET).orElseThrow());
        assertEquals(saved, f.programs.save(OWNER, TARGET, saved.program(), saved.hash()));
    }

    @Test void changedSignedPayloadFailsBeforeDestinationCreation() throws Exception {
        var f = new Fixture(root); f.shared();
        try (var files = Files.list(root.resolve("imports").resolve(OWNER.toString()))) {
            Path file = files.filter(p -> p.toString().endsWith(".json")).findFirst().orElseThrow();
            Files.writeString(file, Files.readString(file).replaceFirst(KEY, "publisher.other"));
        }
        assertThrows(IOException.class, () -> f.service.cloneProgram(OWNER, SOURCE, TARGET));
        assertTrue(f.programs.list(OWNER).isEmpty());
    }

    @Test void wrongKindAndSameIdFailBeforeCreatingAnyProgram() throws Exception {
        var f = new Fixture(root); stageArena(root, f.keys, "arena"); f.imports.install(OWNER, "arena");
        assertThrows(IOException.class, () -> f.service.cloneProgram(OWNER, new DesignId("player:arena"), TARGET));
        var service = new SignedProgramImportService((owner, id) -> { fail("No read"); return null; },
                (owner, id, program, origin) -> { fail("No write"); return null; });
        assertThrows(IllegalArgumentException.class, () -> service.cloneProgram(OWNER, SOURCE, SOURCE));
        assertTrue(f.programs.list(OWNER).isEmpty());
    }

    @Test void unsupportedParameterSetsCannotBeSilentlyDroppedByCompilation() throws Exception {
        var f = new Fixture(root);
        f.stage(OWNER, new DesignPermissions(false, false, Set.of()), List.of(
                new Program.Node("wait", Program.Operation.WAIT, Program.ValueType.NONE, Program.ValueType.NONE, Map.of("command", "op"))), List.of());
        assertThrows(IllegalArgumentException.class, () -> f.service.cloneProgram(OWNER, SOURCE, TARGET));
        assertTrue(f.programs.list(OWNER).isEmpty());
    }

    @Test void invalidInputArityFailsBeforeSavingEvenWhenGraphIsSigned() throws Exception {
        var f = new Fixture(root);
        f.stage(OWNER, new DesignPermissions(false, false, Set.of()), List.of(
                new Program.Node("move", Program.Operation.MOVE, Program.ValueType.VECTOR, Program.ValueType.NONE, Map.of())), List.of());
        assertThrows(IllegalArgumentException.class, () -> f.service.cloneProgram(OWNER, SOURCE, TARGET));
        assertTrue(f.programs.list(OWNER).isEmpty());
    }

    @Test void failureBeforeDestinationWriteAllowsRetryAndLostReplyDoesNotAllowOverwrite() throws Exception {
        var f = new Fixture(root); f.shared();
        var before = new SignedProgramImportService(f.imports::loadVerified, (owner, id, program, origin) -> { throw new IOException("before write"); });
        assertThrows(IOException.class, () -> before.cloneProgram(OWNER, SOURCE, TARGET)); assertTrue(f.programs.list(OWNER).isEmpty());
        var after = new SignedProgramImportService(f.imports::loadVerified, (owner, id, program, origin) -> {
            f.programs.createImported(owner, id, program, origin); throw new IOException("after write");
        });
        assertThrows(IOException.class, () -> after.cloneProgram(OWNER, SOURCE, TARGET));
        var saved = savedData(root.resolve("programs"));
        assertThrows(IOException.class, () -> f.service.cloneProgram(OWNER, SOURCE, TARGET));
        assertEquals(saved, savedData(root.resolve("programs")));
    }

    @Test void sourceSnapshotCanCommitAfterRevocationWithoutAnAtomicTrustLease() throws Exception {
        var f = new Fixture(root); f.shared();
        var service = new SignedProgramImportService((owner, id) -> {
            var source = f.imports.loadVerified(owner, id);
            new PublisherKeyStore(root.resolve("trusted-publishers")).revoke(KEY, "snapshot boundary"); return source;
        }, f.programs::createImported);
        assertEquals(TARGET, service.cloneProgram(OWNER, SOURCE, TARGET).id());
        assertThrows(IOException.class, () -> f.service.cloneProgram(OWNER, SOURCE, new DesignId("player:next")));
    }

    @Test void twoImportersCannotOverwriteTheSameTarget() throws Exception {
        var f = new Fixture(root); f.shared();
        var other = new SignedProgramImportService(new SignedDesignPackageStore(root), new ProgramStore(root.resolve("programs"), new TypedProgramCodec()));
        var ready = new CountDownLatch(2); var start = new CountDownLatch(1); var pool = Executors.newFixedThreadPool(2);
        try {
            var tasks = List.of(f.service, other).stream().map(service -> pool.submit(() -> {
                ready.countDown(); assertTrue(start.await(5, TimeUnit.SECONDS));
                try { service.cloneProgram(OWNER, SOURCE, TARGET); return true; }
                catch (IOException conflict) { assertEquals("Program already exists; open it before editing", conflict.getMessage()); return false; }
            })).toList();
            assertTrue(ready.await(5, TimeUnit.SECONDS)); start.countDown();
            int successes = 0; for (var task : tasks) if (task.get(5, TimeUnit.SECONDS)) successes++;
            assertEquals(1, successes); assertEquals(1, f.programs.list(OWNER).size());
        } finally { start.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS)); }
    }

    private static List<Program.Node> nodes() {
        return List.of(new Program.Node("wait", Program.Operation.WAIT, Program.ValueType.NONE, Program.ValueType.NONE, Map.of()),
                new Program.Node("value", Program.Operation.CONSTANT, Program.ValueType.NONE, Program.ValueType.INTEGER, Map.of("value", "7")));
    }
    private static final class Fixture {
        final Path root; final KeyPair keys; final SignedDesignPackageStore imports; final ProgramStore programs; final SignedProgramImportService service;
        Fixture(Path root) throws Exception {
            this.root = root; keys = trusted(root, KEY); imports = new SignedDesignPackageStore(root);
            programs = new ProgramStore(root.resolve("programs"), new TypedProgramCodec()); service = new SignedProgramImportService(imports, programs);
        }
        Program shared() throws Exception {
            return stage(OTHER, new DesignPermissions(true, true, Set.of()), nodes(),
                    List.of(new DesignDependency(new DesignId("publisher:unresolved"), "4.5.6", "f".repeat(64))));
        }
        Program stage(UUID author, DesignPermissions permissions, List<Program.Node> nodes, List<DesignDependency> dependencies) throws Exception {
            var metadata = new DesignMetadata(SOURCE, 1, "2.3.4", author, "signed-source", dependencies, "", permissions);
            Program sealed = (Program) stageDocument(root, keys, "program", new Program(metadata, nodes, List.of(), 37));
            imports.install(OWNER, "program"); return sealed;
        }
    }
}
