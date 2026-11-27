package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignKind;
import dev.stargenesis.design.DesignCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class DesignExportDurabilityTest {
    private static final UUID OWNER = new UUID(0, 1);
    @TempDir Path temporary;
    private Path data() { return temporary.resolve("plugins/StarGenesis"); }
    private Path exports() { return data().resolve("design-exports"); }
    private byte[] saved(DesignKind kind) throws IOException {
        return Files.readAllBytes(Path.of("../stargenesis-design/src/main/resources/examples/"
                + kind.name().toLowerCase(java.util.Locale.ROOT) + ".json"));
    }
    private String canonical(DesignKind kind, int version) throws IOException {
        return new DesignExportService(new DesignExportStore(data())).prepare(OWNER, saved(kind), kind,
                DesignExportService.Request.parse("export:durable", "1.0." + version, "private")).canonical();
    }
    private Path target(String json) {
        var doc = new DesignCodec().load(json);
        return exports().resolve(OWNER + "-" + doc.kind().name().toLowerCase(java.util.Locale.ROOT)
                + "-" + doc.metadata().hash() + ".json");
    }

    enum Fault { LINK_BEFORE, LINK_AFTER, LINK_RUNTIME_AFTER, CLEANUP_BEFORE, CLEANUP_AFTER,
        SYNC_BEFORE, SYNC_AFTER, SYNC_RUNTIME_AFTER }

    @ParameterizedTest @EnumSource(Fault.class)
    void uncertainPublicationPausesEveryExportUntilRestart(Fault fault) throws Exception {
        String original = canonical(DesignKind.PROGRAM, 0);
        String attempted = canonical(DesignKind.PROGRAM, 1);
        new DesignExportStore(data()).write(OWNER, original);
        byte[] preserved = Files.readAllBytes(target(original));
        var operations = new DesignExportStore.FileOperations() {
            boolean published;
            @Override void link(Path target, Path source) throws IOException {
                if (fault == Fault.LINK_BEFORE) throw new IOException("injected link uncertainty");
                super.link(target, source);
                published = true;
                if (fault == Fault.LINK_AFTER) throw new IOException("link completed before error");
                if (fault == Fault.LINK_RUNTIME_AFTER) throw new IllegalStateException("link runtime error");
            }
            @Override void removeTemporary(Path path) throws IOException {
                if (published && fault == Fault.CLEANUP_BEFORE) throw new IOException("cleanup before unlink");
                super.removeTemporary(path);
                if (published && fault == Fault.CLEANUP_AFTER) throw new IOException("cleanup after unlink");
            }
            @Override void forceDirectory(Path path) throws IOException {
                if (published && fault == Fault.SYNC_BEFORE) throw new IOException("directory sync failed");
                super.forceDirectory(path);
                if (published && fault == Fault.SYNC_AFTER) throw new IOException("directory sync completed before error");
                if (published && fault == Fault.SYNC_RUNTIME_AFTER) throw new IllegalStateException("sync runtime error");
            }
        };
        var store = new DesignExportStore(data(), operations);
        var failure = assertThrows(DesignExportStore.CommitUncertainException.class, () -> store.write(OWNER, attempted));
        assertArrayEquals(preserved, Files.readAllBytes(target(original)));
        assertEquals(fault != Fault.LINK_BEFORE, Files.exists(target(attempted)));
        for (var kind : List.of(DesignKind.BLUEPRINT, DesignKind.PROGRAM, DesignKind.ARENA_RULESET)) {
            String next = canonical(kind, 2);
            assertSame(failure, assertThrows(DesignExportStore.CommitUncertainException.class, () -> store.write(OWNER, next)));
            assertFalse(Files.exists(target(next)));
        }
        assertSame(failure, assertThrows(DesignExportStore.CommitUncertainException.class, () -> store.write(OWNER, original)));
        assertSame(failure, assertThrows(DesignExportStore.CommitUncertainException.class, () -> store.write(OWNER, attempted)));
        if (fault == Fault.CLEANUP_BEFORE || fault == Fault.CLEANUP_AFTER) assertEquals(1, failure.getSuppressed().length);
        var restarted = new DesignExportStore(data());
        assertTrue(restarted.write(OWNER, original).existing());
        assertEquals(fault != Fault.LINK_BEFORE, restarted.write(OWNER, attempted).existing());
        assertEquals(attempted, Files.readString(target(attempted)));
        assertArrayEquals(preserved, Files.readAllBytes(target(original)));
    }

    @Test void newParentsArePrivateAndConfirmedBeforePublishing() throws Exception {
        List<Path> synced = new ArrayList<>();
        var store = new DesignExportStore(data(), new DesignExportStore.FileOperations() {
            @Override void forceDirectory(Path path) throws IOException { super.forceDirectory(path); synced.add(path); }
            @Override void link(Path target, Path source) throws IOException {
                assertTrue(synced.containsAll(List.of(temporary, temporary.resolve("plugins"), data(), exports())));
                super.link(target, source);
            }
        });
        String json = canonical(DesignKind.PROGRAM, 0);
        assertFalse(store.write(OWNER, json).existing());
        assertEquals(exports(), synced.getLast());
        if (temporary.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            for (Path path : List.of(temporary.resolve("plugins"), data(), exports()))
                assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(path));
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(target(json)));
        }
        try (var paths = Files.list(exports())) { assertEquals(List.of(target(json)), paths.toList()); }
    }

    @Test void failedParentCreationBarrierIsRetriedEvenWhenDirectoryNowExists() throws Exception {
        List<Path> synced = new ArrayList<>();
        boolean[] fail = {true};
        String json = canonical(DesignKind.PROGRAM, 0);
        var store = new DesignExportStore(data(), new DesignExportStore.FileOperations() {
            @Override void forceDirectory(Path path) throws IOException {
                synced.add(path);
                if (fail[0] && path.equals(temporary.resolve("plugins"))) throw new IOException("parent sync failed");
                super.forceDirectory(path);
            }
        });
        assertThrows(IOException.class, () -> store.write(OWNER, json));
        assertTrue(Files.isDirectory(data()));
        assertFalse(Files.exists(target(json)));
        fail[0] = false; synced.clear();
        assertFalse(store.write(OWNER, json).existing());
        assertTrue(synced.containsAll(List.of(temporary.resolve("plugins"), data(), exports())));
    }

    @Test void exactExistingFileCannotBypassRecoveryBarrierAndIsNotRewritten() throws Exception {
        String json = canonical(DesignKind.PROGRAM, 0);
        new DesignExportStore(data()).write(OWNER, json);
        var timestamp = Files.getLastModifiedTime(target(json));
        for (Path barrier : List.of(temporary.resolve("plugins"), data(), exports())) {
            boolean[] fail = {true};
            var store = new DesignExportStore(data(), new DesignExportStore.FileOperations() {
                @Override void forceDirectory(Path path) throws IOException {
                    if (fail[0] && path.equals(barrier)) throw new IOException("recovery barrier failed");
                    super.forceDirectory(path);
                }
                @Override void link(Path target, Path source) { fail("Exact retry must not replace an export"); }
            });
            assertThrows(IOException.class, () -> store.write(OWNER, json));
            fail[0] = false;
            assertTrue(store.write(OWNER, json).existing());
            assertEquals(json, Files.readString(target(json)));
            assertEquals(timestamp, Files.getLastModifiedTime(target(json)));
        }
    }

    @Test void prepublicationDirectoryFailureLeavesNoFileAndCanRetry() throws Exception {
        String json = canonical(DesignKind.PROGRAM, 0);
        boolean[] fail = {true};
        var store = new DesignExportStore(data(), new DesignExportStore.FileOperations() {
            @Override void forceDirectory(Path path) throws IOException {
                if (fail[0] && path.equals(exports())) throw new IOException("prepublication sync failed");
                super.forceDirectory(path);
            }
        });
        assertThrows(IOException.class, () -> store.write(OWNER, json));
        assertFalse(Files.exists(target(json)));
        fail[0] = false;
        assertFalse(store.write(OWNER, json).existing());
    }

    @Test void unsupportedHardLinksRemainRetryableWithoutPause() throws Exception {
        String json = canonical(DesignKind.PROGRAM, 0);
        boolean[] fail = {true};
        var store = new DesignExportStore(data(), new DesignExportStore.FileOperations() {
            @Override void link(Path target, Path source) throws IOException {
                if (fail[0]) throw new UnsupportedOperationException("no hard links");
                super.link(target, source);
            }
        });
        assertFalse(assertThrows(IOException.class, () -> store.write(OWNER, json)) instanceof DesignExportStore.CommitUncertainException);
        try (var entries = Files.list(exports())) { assertEquals(0, entries.count()); }
        fail[0] = false;
        assertFalse(store.write(OWNER, json).existing());
    }

    @Test void competingIdenticalFileIsReusedAndNeverReplaced() throws Exception {
        String json = canonical(DesignKind.PROGRAM, 0);
        var store = new DesignExportStore(data(), new DesignExportStore.FileOperations() {
            @Override void link(Path target, Path source) throws IOException {
                super.link(target, source);
                super.link(target, source);
            }
        });
        assertTrue(store.write(OWNER, json).existing());
        assertEquals(json, Files.readString(target(json)));
    }

    @Test void competingDifferentFileRemainsUntouchedAndDoesNotPause() throws Exception {
        String json = canonical(DesignKind.PROGRAM, 0);
        boolean[] race = {true};
        var store = new DesignExportStore(data(), new DesignExportStore.FileOperations() {
            @Override void link(Path target, Path source) throws IOException {
                if (race[0]) Files.writeString(target, "competing content");
                super.link(target, source);
            }
        });
        assertFalse(assertThrows(IOException.class, () -> store.write(OWNER, json)) instanceof DesignExportStore.CommitUncertainException);
        assertEquals("competing content", Files.readString(target(json)));
        Files.delete(target(json)); race[0] = false;
        assertFalse(store.write(OWNER, json).existing());
    }

    @Test void ordinaryPluginDirectoryAndExportDirectoryModesArePreserved() throws Exception {
        assumeTrue(temporary.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Files.createDirectories(exports());
        var permissions = PosixFilePermissions.fromString("rwxr-x---");
        Files.setPosixFilePermissions(data(), permissions);
        Files.setPosixFilePermissions(exports(), permissions);
        new DesignExportStore(data()).write(OWNER, canonical(DesignKind.PROGRAM, 0));
        assertEquals(permissions, Files.getPosixFilePermissions(data()));
        assertEquals(permissions, Files.getPosixFilePermissions(exports()));
    }

    @Test void openConfirmationCannotReportSuccessAfterUncertainCommitButRestartCanRecover() throws Exception {
        byte[] original = saved(DesignKind.PROGRAM);
        var request = DesignExportService.Request.parse("export:confirmation", "1.0.0", "private");
        var confirmation = new DesignExportService.Confirmation(OWNER, DesignKind.PROGRAM, request, original);
        var service = new DesignExportService(new DesignExportStore(data(), new DesignExportStore.FileOperations() {
            boolean published;
            @Override void link(Path target, Path source) throws IOException { super.link(target, source); published = true; }
            @Override void forceDirectory(Path path) throws IOException {
                if (published) throw new IOException("final sync failed");
                super.forceDirectory(path);
            }
        }));
        assertThrows(DesignExportStore.CommitUncertainException.class, () -> confirmation.apply(OWNER, service, original));
        assertThrows(DesignExportStore.CommitUncertainException.class, () -> confirmation.apply(OWNER, service, original));
        var recoveredService = new DesignExportService(new DesignExportStore(data()));
        assertTrue(confirmation.apply(OWNER, recoveredService, original).existing());
        assertThrows(IllegalStateException.class, () -> confirmation.apply(OWNER, recoveredService, original));
        assertEquals(new String(original, StandardCharsets.UTF_8), new String(saved(DesignKind.PROGRAM), StandardCharsets.UTF_8));
    }
}
