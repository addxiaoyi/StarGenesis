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

    @Test void allExportKindsPreserveSavedBodyAndProvenanceWithExplicitAcl() throws Exception {
        for (var kind : List.of(DesignKind.BLUEPRINT, DesignKind.PROGRAM, DesignKind.ARENA_RULESET)) {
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
                } else if (source instanceof Program p) {
                    Program q = (Program) exported;
                    assertEquals(p.nodes(), q.nodes()); assertEquals(p.edges(), q.edges()); assertEquals(p.maxInstructionsPerStep(), q.maxInstructionsPerStep());
                } else {
                    ArenaRuleset a = (ArenaRuleset) source, b = (ArenaRuleset) exported;
                    assertEquals(1, m.schemaVersion()); assertNull(b.layout()); assertNull(b.victory());
                    assertArenaBody(a, b);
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

    @Test void exportsCompiledSavedProgramBeyondOneEditorPage() throws Exception {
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

    @Test void exportsCompleteSchemaTwoMapWithoutChangingSourceOrPromotingEditors() throws Exception {
        ArenaRuleset source = arenaV2(); var old = source.metadata();
        var metadata = new DesignMetadata(old.id(), 2, old.version(), AUTHOR, old.source(),
                List.of(new DesignDependency(old.id(), old.version(), old.hash())), "", new DesignPermissions(true, true, Set.of(OTHER)));
        // Use every allowed team and 64 spawns, including coordinates outside the initial editor page.
        var teams = IntStream.range(0, 8).mapToObj(i -> new ArenaRuleset.Team("team" + i,
                IntStream.range(0, 8).mapToObj(x -> new ArenaRuleset.Cell(x, i)).toList())).toList();
        var map = new ArenaRuleset.Layout(List.of(new ArenaRuleset.Cell(30, 30)), teams, List.of(new ArenaRuleset.Cell(16, 16)));
        var victory = new ArenaRuleset.Victory(ArenaRuleset.Combination.ALL,
                List.of(new ArenaRuleset.Condition(ArenaRuleset.Metric.CONTROLLED_OBJECTIVES, 1),
                        new ArenaRuleset.Condition(ArenaRuleset.Metric.OBJECTIVE_POINTS, 2)));
        source = new ArenaRuleset(metadata, 32, 32, 128, 64, map, victory);
        byte[] saved = codec.writeEdited(source, AUTHOR).getBytes(StandardCharsets.UTF_8), original = saved.clone();
        for (String sharing : List.of("private", "cloneable")) {
            var exported = (ArenaRuleset) service().prepare(AUTHOR, saved, DesignKind.ARENA_RULESET, request(sharing)).document();
            assertArenaBody(source, exported); assertEquals(2, exported.metadata().schemaVersion());
            assertEquals(metadata.dependencies(), exported.metadata().dependencies());
            assertEquals(Set.of(), exported.metadata().permissions().editors());
        }
        assertArrayEquals(original, saved);
    }

    @Test void collaborativeArenaEditorCannotExportAsTheAuthor() throws Exception {
        ArenaRuleset source = arenaV2(); var old = source.metadata();
        var metadata = new DesignMetadata(old.id(), 2, old.version(), AUTHOR, old.source(), old.dependencies(), "",
                new DesignPermissions(true, true, Set.of(OTHER)));
        byte[] saved = codec.writeEdited(withMetadata(source, metadata), AUTHOR).getBytes(StandardCharsets.UTF_8);
        assertThrows(SecurityException.class, () -> service().prepare(OTHER, saved, DesignKind.ARENA_RULESET, request("private")));
        var confirmation = new DesignExportService.Confirmation(OTHER, DesignKind.ARENA_RULESET, request("cloneable"), saved);
        assertThrows(SecurityException.class, () -> confirmation.apply(OTHER, service(), saved));
        assertFalse(Files.exists(directory.resolve("design-exports")));
    }

    @Test void rejectsInvalidArenaWorkAndMapBeforeExport() throws Exception {
        ArenaRuleset source = arenaV2();
        var overlap = new ArenaRuleset.Layout(List.of(source.layout().teams().getFirst().spawns().getFirst()),
                source.layout().teams(), source.layout().objectives());
        for (var invalid : List.of(new ArenaRuleset(source.metadata(), 128, 128, 72000, 64, source.layout(), source.victory()),
                new ArenaRuleset(source.metadata(), source.width(), source.height(), source.durationSteps(), source.unitBudget(), overlap, source.victory()))) {
            byte[] saved = codec.writeEdited(invalid, AUTHOR).getBytes(StandardCharsets.UTF_8);
            assertThrows(IllegalArgumentException.class, () -> service().prepare(AUTHOR, saved, DesignKind.ARENA_RULESET, request("private")));
        }
        assertFalse(Files.exists(directory.resolve("design-exports")));
    }

    @Test void arenaConfirmationChecksExactSavedBytesAndRetriesStorageWithoutRewritingState() throws Exception {
        byte[] saved = codec.write(arenaV2()).getBytes(StandardCharsets.UTF_8), original = saved.clone();
        var confirmation = new DesignExportService.Confirmation(AUTHOR, DesignKind.ARENA_RULESET, request("private"), saved);
        saved[0] ^= 1;
        assertThrows(SecurityException.class, () -> confirmation.apply(OTHER, service(), original));
        assertThrows(IllegalStateException.class, () -> confirmation.apply(AUTHOR, service(), saved));
        assertThrows(IllegalStateException.class, () -> confirmation.apply(AUTHOR, service(), null));
        Path path = directory.resolve("design-exports"); Files.writeString(path, "occupied");
        assertThrows(java.io.IOException.class, () -> confirmation.apply(AUTHOR, service(), original));
        assertEquals("occupied", Files.readString(path)); Files.delete(path);
        var exported = confirmation.apply(AUTHOR, service(), original);
        assertTrue(exported.fileName().contains("-arena_ruleset-"));
        assertEquals(service().prepare(AUTHOR, original, DesignKind.ARENA_RULESET, request("private")).canonical(),
                Files.readString(path.resolve(exported.fileName())));
        assertThrows(IllegalStateException.class, () -> confirmation.apply(AUTHOR, service(), original));
        assertArrayEquals(original, codec.write(arenaV2()).getBytes(StandardCharsets.UTF_8));
    }

    private ArenaRuleset arenaV2() throws Exception {
        return (ArenaRuleset) codec.load(Files.readString(Path.of("../stargenesis-design/src/main/resources/examples/arena_ruleset-v2.json")));
    }
    private static void assertArenaBody(ArenaRuleset a, ArenaRuleset b) {
        assertEquals(a.width(), b.width()); assertEquals(a.height(), b.height());
        assertEquals(a.durationSteps(), b.durationSteps()); assertEquals(a.unitBudget(), b.unitBudget());
        assertEquals(a.layout(), b.layout()); assertEquals(a.victory(), b.victory());
    }

    private DesignDocument example(DesignKind kind) throws Exception {
        return codec.load(Files.readString(Path.of("../stargenesis-design/src/main/resources/examples/" + kind.name().toLowerCase(Locale.ROOT) + ".json")));
    }
    private byte[] bytes(DesignKind kind) throws Exception { return codec.write(example(kind)).getBytes(StandardCharsets.UTF_8); }
    private DesignDocument withMetadata(DesignDocument source, DesignMetadata metadata) {
        if (source instanceof Blueprint b) return new Blueprint(metadata, b.components(), b.connections());
        if (source instanceof ArenaRuleset a) return new ArenaRuleset(metadata, a.width(), a.height(), a.durationSteps(), a.unitBudget(), a.layout(), a.victory());
        Program p = (Program) source; return new Program(metadata, p.nodes(), p.edges(), p.maxInstructionsPerStep());
    }
}
