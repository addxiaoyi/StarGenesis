package dev.stargenesis.paper;

import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.DesignExchange;
import dev.stargenesis.design.DesignSigningTrust;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.*;

class DesignArchiveAccessTest {
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"", "design-library"})
    void deniedSearchCannotHidePackagesOrSilentlyAcceptDuplicateImports(String parent) throws Exception {
        Fixture f = new Fixture();
        withMode(directory.resolve(parent), "rw-------", f.path, f::assertReadImportFailure);
        f.assertRestored();
    }

    @Test
    void unreadablePackageIsAnErrorAndCannotBeReplacedByReimport() throws Exception {
        Fixture f = new Fixture();
        withMode(f.path, "---------", f.path, f::assertReadImportFailure);
        f.assertRestored();
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void archiveAndRecordLinksNeverProvidePackagesOrAcceptImports(boolean archive, boolean dangling) throws Exception {
        Fixture f = new Fixture(); Path path = archive ? f.path.getParent() : f.path;
        Path saved = directory.resolve("saved"); Path savedRecord = archive ? saved.resolve(f.path.getFileName()) : saved;
        Files.move(path, saved);
        try {
            Files.createSymbolicLink(path, dangling ? directory.resolve("missing") : saved);
            f.assertReadImportFailure();
            assertTrue(Files.isSymbolicLink(path));
            assertArrayEquals(f.encoded, Files.readAllBytes(savedRecord));
        } finally { Files.deleteIfExists(path); Files.move(saved, path); }
        f.assertRestored();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 262657})
    void emptyOrOversizePackagesRejectLookupListingAndDuplicateImport(int size) throws Exception {
        Fixture f = new Fixture(); Files.write(f.path, new byte[size]);
        f.assertReadImportFailure();
        assertEquals(size, Files.size(f.path));
    }

    @Test
    void directoryInPlaceOfPackageCannotBeReadOrReplaced() throws Exception {
        Fixture f = new Fixture(); Files.delete(f.path); Files.createDirectory(f.path);
        f.assertReadImportFailure();
        assertTrue(Files.isDirectory(f.path));
    }

    @Test
    void permissionRepairDoesNotGrantTrustToAnArchivedKey() throws Exception {
        Fixture f = new Fixture();
        withMode(f.path.getParent(), "rw-------", f.path, f::assertReadImportFailure);
        assertEquals(f.imported, f.store.find(f.imported.artifactHash()).orElseThrow());
        assertEquals(List.of(f.imported), f.store.list());
        assertThrows(SecurityException.class, () -> f.store.importSigned(f.encoded, id -> Optional.empty()));
        assertArrayEquals(f.encoded, Files.readAllBytes(f.path));
    }

    @Test
    void absentArchiveStillAllowsItsFirstTrustedImport() throws Exception {
        Fixture f = new Fixture();
        SignedDesignArchiveStore empty = new SignedDesignArchiveStore(directory.resolve("new-data"), f.exchange);
        assertTrue(empty.list().isEmpty());
        assertTrue(empty.find(f.imported.artifactHash()).isEmpty());
        assertEquals(f.imported, empty.importSigned(f.encoded, f.trust));
        assertEquals(f.imported, empty.find(f.imported.artifactHash()).orElseThrow());
    }

    private void withMode(Path path, String mode, Path unreadable, Operation assertions) throws Exception {
        assumeTrue(Files.getFileStore(path).supportsFileAttributeView("posix"));
        var original = Files.getPosixFilePermissions(path);
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode));
            assumeFalse(Files.isReadable(unreadable), "Requires enforced POSIX permissions");
            assertions.run();
        } finally { Files.setPosixFilePermissions(path, original); }
    }

    @FunctionalInterface private interface Operation { void run() throws Exception; }

    private final class Fixture {
        final DesignCodec codec = new DesignCodec();
        final DesignExchange exchange = new DesignExchange(codec);
        final SignedDesignArchiveStore store = new SignedDesignArchiveStore(directory, exchange);
        final DesignSigningTrust trust;
        final byte[] encoded;
        final SignedDesignArchiveStore.ImportedDesign imported;
        final Path path;
        Fixture() throws IOException {
            String json;
            try (var input = getClass().getResourceAsStream("/examples/blueprint.json")) {
                assertNotNull(input); json = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            }
            var key = DesignExchange.newSigningKey();
            var author = codec.load(json).metadata().author();
            trust = id -> author.equals(id) ? Optional.of(key.getPublic().getEncoded()) : Optional.empty();
            encoded = exchange.sign(json, key).encode();
            imported = store.importSigned(encoded, trust);
            path = directory.resolve("design-library").resolve(imported.artifactHash() + ".sgdesign");
        }
        void assertReadImportFailure() {
            assertThrows(IOException.class, store::list);
            assertThrows(IOException.class, () -> store.find(imported.artifactHash()));
            assertThrows(IOException.class, () -> store.importSigned(encoded, trust));
        }
        void assertRestored() throws IOException {
            assertArrayEquals(encoded, Files.readAllBytes(path));
            assertEquals(List.of(imported), store.list());
            assertEquals(imported, store.find(imported.artifactHash()).orElseThrow());
            assertEquals(imported, store.importSigned(encoded, trust));
            assertArrayEquals(encoded, Files.readAllBytes(path));
        }
    }
}
