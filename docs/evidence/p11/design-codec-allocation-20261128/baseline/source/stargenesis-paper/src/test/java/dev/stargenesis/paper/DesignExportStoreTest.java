package dev.stargenesis.paper;

import dev.stargenesis.api.design.*;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.Program;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class DesignExportStoreTest {
    @TempDir Path directory;
    private static final UUID OWNER = new UUID(0, 1), OTHER = new UUID(0, 2);
    private final DesignCodec codec = new DesignCodec();
    private DesignExportStore store() { return new DesignExportStore(directory); }
    private Path exports() { return directory.resolve("design-exports"); }
    private String canonical(UUID owner, int revision) throws IOException {
        Program p = (Program) codec.load(Files.readString(Path.of("../stargenesis-design/src/main/resources/examples/program.json")));
        var m = p.metadata();
        return codec.writeEdited(new Program(new DesignMetadata(m.id(), m.schemaVersion(), "1.0." + revision, owner, m.source(),
                m.dependencies(), "", new DesignPermissions(false, false, Set.of())), p.nodes(), p.edges(), p.maxInstructionsPerStep()), owner);
    }
    private Path target(String json, UUID owner) { return exports().resolve(owner + "-program-" + codec.load(json).metadata().hash() + ".json"); }
    private long count() throws IOException { try (var files = Files.list(exports())) { return files.count(); } }

    @Test void durableCanonicalPrivateFileIsReusedWithoutReplacement() throws Exception {
        String json = canonical(OWNER, 0); var written = store().write(OWNER, json);
        Path target = exports().resolve(written.fileName()); var timestamp = Files.getLastModifiedTime(target);
        assertEquals(json, Files.readString(target)); assertFalse(written.existing());
        assertTrue(store().write(OWNER, json).existing()); assertEquals(timestamp, Files.getLastModifiedTime(target)); assertEquals(1, count());
        if (directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(exports()));
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(target));
        }
    }

    @Test void rejectsNoncanonicalWrongOwnerAndUnsupportedKindBeforeCreatingDirectory() throws Exception {
        String json = canonical(OWNER, 0);
        assertThrows(IllegalArgumentException.class, () -> store().write(OWNER, json + "\n"));
        assertThrows(SecurityException.class, () -> store().write(OTHER, json));
        String protocol = codec.write(codec.load(Files.readString(Path.of("../stargenesis-design/src/main/resources/examples/protocol.json"))));
        assertThrows(IllegalArgumentException.class, () -> store().write(OWNER, protocol));
        assertFalse(Files.exists(exports()));
    }

    @Test void tamperedOrOversizedExistingFileIsNeverOverwritten() throws Exception {
        String json = canonical(OWNER, 0); store().write(OWNER, json); Path target = target(json, OWNER);
        for (byte[] bad : List.of("tampered".getBytes(java.nio.charset.StandardCharsets.UTF_8), new byte[DesignCodec.MAX_DOCUMENT_BYTES + 1])) {
            Files.write(target, bad);
            assertThrows(IOException.class, () -> store().write(OWNER, json));
            assertArrayEquals(bad, Files.readAllBytes(target)); assertEquals(1, count());
        }
    }

    @Test void rejectsDirectoryAndFinalTargetLinksWithoutTouchingTheirDestinations() throws Exception {
        String json = canonical(OWNER, 0); Path outside = Files.createDirectory(directory.resolve("outside"));
        Files.createSymbolicLink(exports(), outside);
        assertThrows(IOException.class, () -> store().write(OWNER, json)); Files.delete(exports());
        Files.createDirectory(exports()); Path backing = directory.resolve("backing.json"); Files.writeString(backing, json);
        Files.createSymbolicLink(target(json, OWNER), backing);
        assertThrows(IOException.class, () -> store().write(OWNER, json)); assertEquals(json, Files.readString(backing));
        Files.delete(target(json, OWNER)); Files.createDirectory(target(json, OWNER));
        assertThrows(IOException.class, () -> store().write(OWNER, json));
    }

    @Test void rejectsSymlinkedPluginDirectoryBeforeCreatingAnExport() throws Exception {
        String json = canonical(OWNER, 0);
        Path outside = Files.createDirectory(directory.resolve("outside"));
        Path link = directory.resolve("plugin-link");
        Files.createSymbolicLink(link, outside);
        assertThrows(IOException.class, () -> new DesignExportStore(link).write(OWNER, json));
        assertFalse(Files.exists(outside.resolve("design-exports")));
    }

    @Test void rejectsUnexpectedFilesAndSubdirectoriesBeforeWriting() throws Exception {
        String json = canonical(OWNER, 0); Files.createDirectory(exports()); Path unknown = exports().resolve("unexpected");
        Files.writeString(unknown, "keep"); assertThrows(IOException.class, () -> store().write(OWNER, json));
        assertEquals("keep", Files.readString(unknown)); Files.delete(unknown); Files.createDirectory(unknown);
        assertThrows(IOException.class, () -> store().write(OWNER, json)); assertEquals(1, count());
    }

    @Test void perOwnerQuotaAllowsExactRetryAndAnotherOwner() throws Exception {
        for (int i = 0; i < DesignExportStore.MAX_PER_OWNER; i++) store().write(OWNER, canonical(OWNER, i));
        assertThrows(IOException.class, () -> store().write(OWNER, canonical(OWNER, 16)));
        assertTrue(store().write(OWNER, canonical(OWNER, 0)).existing());
        assertFalse(store().write(OTHER, canonical(OTHER, 0)).existing()); assertEquals(17, count());
    }

    @Test void globalQuotaAllowsExactRetryButRejectsNewOwner() throws Exception {
        for (int i = 0; i < DesignExportStore.MAX_EXPORTS; i++) { UUID owner = new UUID(0, i + 1); store().write(owner, canonical(owner, 0)); }
        assertThrows(IOException.class, () -> store().write(new UUID(0, 999), canonical(new UUID(0, 999), 0)));
        assertTrue(store().write(OWNER, canonical(OWNER, 0)).existing()); assertEquals(256, count());
    }

    @Test void arenaBlueprintAndProgramShareTheSameOwnerQuotaAndRetryAtCapacity() throws Exception {
        List<String> documents = new ArrayList<>();
        for (int i = 0; i < DesignExportStore.MAX_PER_OWNER; i++) {
            var kind = List.of(DesignKind.ARENA_RULESET, DesignKind.BLUEPRINT, DesignKind.PROGRAM).get(i % 3);
            String json = exported(kind, OWNER, i); documents.add(json);
            assertFalse(store().write(OWNER, json).existing());
        }
        for (var kind : List.of(DesignKind.ARENA_RULESET, DesignKind.BLUEPRINT, DesignKind.PROGRAM))
            assertThrows(IOException.class, () -> store().write(OWNER, exported(kind, OWNER, 99)));
        for (String json : documents) assertTrue(store().write(OWNER, json).existing());
        assertFalse(store().write(OTHER, exported(DesignKind.ARENA_RULESET, OTHER, 0)).existing());
        assertEquals(17, count());
    }

    @Test void arenaExportsConsumeGlobalCapacityAlongsideOtherKinds() throws Exception {
        for (int i = 0; i < DesignExportStore.MAX_EXPORTS; i++) {
            UUID owner = new UUID(0, i + 1);
            if (i % 2 == 0) store().write(owner, exported(DesignKind.ARENA_RULESET, owner, 0));
            else store().write(owner, canonical(owner, 0));
        }
        UUID newOwner = new UUID(0, 999);
        assertThrows(IOException.class, () -> store().write(newOwner, exported(DesignKind.ARENA_RULESET, newOwner, 0)));
        assertTrue(store().write(OWNER, exported(DesignKind.ARENA_RULESET, OWNER, 0)).existing());
        assertEquals(256, count());
    }

    private String exported(DesignKind kind, UUID owner, int revision) throws IOException {
        byte[] saved = Files.readAllBytes(Path.of("../stargenesis-design/src/main/resources/examples/"
                + kind.name().toLowerCase(Locale.ROOT) + ".json"));
        var service = new DesignExportService(store());
        var document = service.prepare(OWNER, saved, kind,
                DesignExportService.Request.parse("export:mixed", "1.0." + revision, "private")).document();
        if (document instanceof dev.stargenesis.design.ArenaRuleset a) {
            var m = a.metadata();
            document = new dev.stargenesis.design.ArenaRuleset(new DesignMetadata(m.id(), m.schemaVersion(), m.version(), owner,
                    m.source(), m.dependencies(), "", m.permissions()), a.width(), a.height(), a.durationSteps(), a.unitBudget(), a.layout(), a.victory());
        }
        return codec.writeEdited(document, owner);
    }

    @Test void orphanTemporariesAreBoundedAndNeverConsumedAsExports() throws Exception {
        Files.createDirectory(exports());
        for (int i = 0; i < 32; i++) Files.writeString(exports().resolve(".export-" + i + ".tmp"), "orphan");
        store().write(OWNER, canonical(OWNER, 0)); assertEquals(33, count());
        Files.writeString(exports().resolve(".export-32.tmp"), "orphan");
        assertThrows(IOException.class, () -> store().write(OWNER, canonical(OWNER, 1)));
        assertEquals(34, count()); assertTrue(store().write(OWNER, canonical(OWNER, 0)).existing());
    }

    @Test void excessiveDirectoryEntriesRejectWithoutCreatingTarget() throws Exception {
        Files.createDirectory(exports());
        for (int i = 0; i < 289; i++) Files.writeString(exports().resolve(".export-" + i + ".tmp"), "orphan");
        assertThrows(IOException.class, () -> store().write(OWNER, canonical(OWNER, 0))); assertEquals(289, count());
    }

    @Test void accessAndWriteFaultsPreserveExistingBytesAndPermitRetry() throws Exception {
        assumeTrue(directory.getFileSystem().supportedFileAttributeViews().contains("posix"));
        assumeTrue(!System.getProperty("user.name").equals("root"));
        String json = canonical(OWNER, 0); store().write(OWNER, json); Path target = target(json, OWNER);
        var permissions = Files.getPosixFilePermissions(exports());
        try {
            Files.setPosixFilePermissions(exports(), PosixFilePermissions.fromString("---------"));
            assertThrows(IOException.class, () -> store().write(OWNER, json));
            assertThrows(IOException.class, () -> store().write(OWNER, canonical(OWNER, 1)));
            Files.setPosixFilePermissions(exports(), PosixFilePermissions.fromString("r-x------"));
            assertTrue(store().write(OWNER, json).existing());
            assertThrows(IOException.class, () -> store().write(OWNER, canonical(OWNER, 1)));
        } finally { Files.setPosixFilePermissions(exports(), permissions); }
        assertEquals(json, Files.readString(target)); assertEquals(1, count());
        assertFalse(store().write(OWNER, canonical(OWNER, 1)).existing()); assertEquals(2, count());
    }
}
