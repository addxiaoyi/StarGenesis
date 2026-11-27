package dev.stargenesis.paper;

import dev.stargenesis.api.design.*;
import dev.stargenesis.design.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class DesignExportServiceTest {
    private static final UUID AUTHOR = new UUID(0, 1), OTHER = new UUID(0, 2);
    @TempDir Path directory;
    private final DesignCodec codec = new DesignCodec();
    private DesignExportService service() { return new DesignExportService(new DesignExportStore(directory)); }
    private DesignExportService.Request request(String sharing) { return DesignExportService.Request.parse("author:export", "2.0.0", sharing); }

    @Test void bothKindsPreserveSavedBodyAndProvenanceWithExplicitAcl() throws Exception {
        for (var kind : List.of(DesignKind.BLUEPRINT, DesignKind.PROGRAM)) {
            var source = example(kind);
            var old = source.metadata();
            var dependencies = List.of(new DesignDependency(old.id(), old.version(), old.hash()));
            var metadata = new DesignMetadata(old.id(), old.schemaVersion(), old.version(), AUTHOR, "source:clone", dependencies, "",
                    new DesignPermissions(true, true, Set.of(OTHER)));
            source = withMetadata(source, metadata);
            byte[] saved = codec.writeEdited(source, AUTHOR).getBytes(StandardCharsets.UTF_8), before = saved.clone();
            for (String sharing : List.of("private", "cloneable")) {
                var prepared = service().prepare(AUTHOR, saved, kind, request(sharing));
                var exported = prepared.document(); var m = exported.metadata();
                assertEquals(new DesignId("author:export"), m.id()); assertEquals("2.0.0", m.version());
                assertEquals(AUTHOR, m.author()); assertEquals("source:clone", m.source()); assertEquals(dependencies, m.dependencies());
                boolean publicRead = sharing.equals("cloneable");
                assertEquals(new DesignPermissions(publicRead, publicRead, Set.of()), m.permissions());
                assertEquals(codec.load(new String(saved, StandardCharsets.UTF_8)).metadata().hash(), prepared.savedHash());
                assertNotEquals(prepared.savedHash(), m.hash());
                assertEquals(exported, codec.load(prepared.canonical()));
                if (source instanceof Blueprint b) {
                    assertEquals(b.components(), ((Blueprint) exported).components()); assertEquals(b.connections(), ((Blueprint) exported).connections());
                } else {
                    Program p = (Program) source, q = (Program) exported;
                    assertEquals(p.nodes(), q.nodes()); assertEquals(p.edges(), q.edges()); assertEquals(p.maxInstructionsPerStep(), q.maxInstructionsPerStep());
                }
                assertArrayEquals(before, saved);
            }
            assertFalse(Files.exists(directory.resolve("design-exports")), "preparing does not create files");
        }
    }

    @Test void rejectsMissingOversizedInvalidUtf8AndTamperedSavedBytes() throws Exception {
        var service = service(); var request = request("private"); byte[] valid = bytes(DesignKind.PROGRAM);
        assertThrows(IllegalStateException.class, () -> service.prepare(AUTHOR, null, DesignKind.PROGRAM, request));
        for (byte[] bad : List.of(new byte[DesignCodec.MAX_DOCUMENT_BYTES + 1], new byte[] {(byte) 0xc3, 0x28},
                new String(valid, StandardCharsets.UTF_8).replace("WAIT", "MOVE").getBytes(StandardCharsets.UTF_8)))
            assertThrows(IllegalArgumentException.class, () -> service.prepare(AUTHOR, bad, DesignKind.PROGRAM, request));
        assertFalse(Files.exists(directory.resolve("design-exports")));
    }

    @Test void rejectsWrongOwnerKindAndUnsupportedDocument() throws Exception {
        byte[] program = bytes(DesignKind.PROGRAM), protocol = bytes(DesignKind.PROTOCOL);
        assertThrows(SecurityException.class, () -> service().prepare(OTHER, program, DesignKind.PROGRAM, request("private")));
        assertThrows(IllegalArgumentException.class, () -> service().prepare(AUTHOR, program, DesignKind.BLUEPRINT, request("private")));
        assertThrows(IllegalArgumentException.class, () -> service().prepare(AUTHOR, protocol, DesignKind.PROTOCOL, request("private")));
    }

    @Test void rejectsInvalidPhysicsBeforeExport() throws Exception {
        Blueprint b = (Blueprint) example(DesignKind.BLUEPRINT);
        var invalidBlueprint = new Blueprint(b.metadata(), List.of(new Blueprint.Component("core", "missing:module", 0, 0, 0, 0)), List.of());
        byte[] saved = codec.writeEdited(invalidBlueprint, AUTHOR).getBytes(StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> service().prepare(AUTHOR, saved, DesignKind.BLUEPRINT, request("private")));
    }

    @Test void exportsCompiledSavedProgramBeyondEditorNodeLimit() throws Exception {
        Program source = (Program) example(DesignKind.PROGRAM);
        Program large = new Program(source.metadata(), IntStream.range(0, 43).mapToObj(i -> new Program.Node("n" + i,
                Program.Operation.WAIT, Program.ValueType.NONE, Program.ValueType.NONE, Map.of())).toList(), List.of(), 128);
        byte[] saved = codec.writeEdited(large, AUTHOR).getBytes(StandardCharsets.UTF_8);
        assertEquals(43, ((Program) service().prepare(AUTHOR, saved, DesignKind.PROGRAM, request("private")).document()).nodes().size());
    }

    @Test void requestRejectsInvalidIdsVersionsAndSharing() {
        for (String id : List.of("../bad", "author:../bad", "author:" + "a".repeat(96), "UPPER:name"))
            assertThrows(IllegalArgumentException.class, () -> DesignExportService.Request.parse(id, "1.0.0", "private"));
        for (String version : List.of("", "../bad", "a".repeat(65), "1 0"))
            assertThrows(IllegalArgumentException.class, () -> DesignExportService.Request.parse("author:ok", version, "private"));
        for (String sharing : List.of("public", "PRIVATE", "", "clone"))
            assertThrows(IllegalArgumentException.class, () -> request(sharing));
    }

    @Test void confirmationCopiesSavedBytesChecksOwnerAndRejectsSavedChangesAndDoubleApply() throws Exception {
        byte[] saved = bytes(DesignKind.PROGRAM), original = saved.clone();
        var confirm = new DesignExportService.Confirmation(AUTHOR, DesignKind.PROGRAM, request("private"), saved);
        saved[0] ^= 1;
        assertThrows(SecurityException.class, () -> confirm.apply(OTHER, service(), original));
        assertThrows(IllegalStateException.class, () -> confirm.apply(AUTHOR, service(), saved));
        assertThrows(IllegalStateException.class, () -> confirm.apply(AUTHOR, service(), null));
        assertFalse(Files.exists(directory.resolve("design-exports")));
        var exported = confirm.apply(AUTHOR, service(), original);
        assertTrue(Files.isRegularFile(directory.resolve("design-exports").resolve(exported.fileName())));
        assertThrows(IllegalStateException.class, () -> confirm.apply(AUTHOR, service(), original));
        assertArrayEquals(original, bytes(DesignKind.PROGRAM));
    }

    @Test void failedStorageCanRetrySameConfirmation() throws Exception {
        byte[] saved = bytes(DesignKind.PROGRAM);
        var confirm = new DesignExportService.Confirmation(AUTHOR, DesignKind.PROGRAM, request("cloneable"), saved);
        Path path = directory.resolve("design-exports"); Files.writeString(path, "occupied");
        assertThrows(java.io.IOException.class, () -> confirm.apply(AUTHOR, service(), saved));
        assertEquals("occupied", Files.readString(path)); Files.delete(path);
        assertFalse(confirm.apply(AUTHOR, service(), saved).existing());
    }

    private DesignDocument example(DesignKind kind) throws Exception {
        return codec.load(Files.readString(Path.of("../stargenesis-design/src/main/resources/examples/" + kind.name().toLowerCase(Locale.ROOT) + ".json")));
    }
    private byte[] bytes(DesignKind kind) throws Exception { return codec.write(example(kind)).getBytes(StandardCharsets.UTF_8); }
    private DesignDocument withMetadata(DesignDocument source, DesignMetadata metadata) {
        if (source instanceof Blueprint b) return new Blueprint(metadata, b.components(), b.connections());
        Program p = (Program) source; return new Program(metadata, p.nodes(), p.edges(), p.maxInstructionsPerStep());
    }
}
