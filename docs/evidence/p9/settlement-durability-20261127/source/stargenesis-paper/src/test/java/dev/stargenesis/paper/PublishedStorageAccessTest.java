package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignDependency;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.DesignCodec;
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
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.*;

class PublishedStorageAccessTest {
    @TempDir Path directory;
    private final DesignCodec codec = new DesignCodec();

    @ParameterizedTest
    @ValueSource(strings = {"", "published-designs"})
    void inaccessibleParentsCannotHideReleasesDependenciesOrAuthorChecks(String parent) throws Exception {
        Fixture f = new Fixture();
        withMode(directory.resolve(parent), "rw-------", f.path, f::assertReadWriteFailure);
        f.assertRestored();
    }

    @Test
    void unreadableIdentityTraversalUsesCheckedErrorsForCommandHandlers() throws Exception {
        Fixture f = new Fixture();
        withMode(f.path.getParent(), "---------", f.path, f::assertReadWriteFailure);
        f.assertRestored();
    }

    @Test
    void unreadableReleaseCannotBeReplacedByReseedingOrPublication() throws Exception {
        Fixture f = new Fixture();
        withMode(f.path, "---------", f.path, f::assertReadWriteFailure);
        f.assertRestored();
    }

    @ParameterizedTest
    @CsvSource({"root,true", "root,false", "identity,true", "identity,false", "record,true", "record,false"})
    void symlinksAtAllOwnedLevelsAreRejectedWithoutFollowingOrReplacingThem(String level, boolean dangling)
            throws Exception {
        Fixture f = new Fixture();
        Path target = switch (level) { case "root" -> f.catalog; case "identity" -> f.path.getParent(); default -> f.path; };
        Path saved = directory.resolve("saved-" + level);
        Path savedRecord = level.equals("record") ? saved : saved.resolve(target.relativize(f.path));
        Files.move(target, saved);
        try {
            Files.createSymbolicLink(target, dangling ? directory.resolve("missing") : saved);
            f.assertReadWriteFailure();
            assertTrue(Files.isSymbolicLink(target));
            assertArrayEquals(f.original, Files.readAllBytes(savedRecord));
        } finally { Files.deleteIfExists(target); Files.move(saved, target); }
        f.assertRestored();
    }

    @Test
    void ordinaryFileAtCatalogPathIsNotAnEmptyReleaseStore() throws Exception {
        Fixture f = new Fixture(); Path saved = directory.resolve("catalog-backup");
        Files.move(f.catalog, saved);
        try {
            Files.writeString(f.catalog, "unavailable catalog");
            f.assertReadWriteFailure();
            assertEquals("unavailable catalog", Files.readString(f.catalog));
        } finally { Files.delete(f.catalog); Files.move(saved, f.catalog); }
        f.assertRestored();
    }

    @Test
    void directoryAtReleasePathIsNotReadOrReplaced() throws Exception {
        Fixture f = new Fixture(); Files.delete(f.path); Files.createDirectory(f.path);
        f.assertReadWriteFailure();
        assertTrue(Files.isDirectory(f.path));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 262145})
    void releaseReadsStayWithinTheDesignByteLimit(int size) throws Exception {
        Fixture f = new Fixture(); Files.write(f.path, new byte[size]);
        f.assertReadWriteFailure();
        assertEquals(size, Files.size(f.path));
    }

    @Test
    void renamedValidReleaseCannotSupplyCatalogOrLatestPermissions() throws Exception {
        Fixture f = new Fixture();
        Path renamed = f.path.resolveSibling("0.0.0-" + "0".repeat(64) + ".json");
        Files.move(f.path, renamed);
        assertThrows(IOException.class, () -> f.store.list(f.rules.kind()));
        assertThrows(IOException.class, () -> f.store.findArenaByHash(f.rules.metadata().hash()));
        assertThrows(IOException.class, () -> f.store.requireCanEdit(f.rules, f.rules.metadata().author()));
        assertThrows(IOException.class, () -> f.store.seedBundled(f.rules));
        assertArrayEquals(f.original, Files.readAllBytes(renamed));
    }

    @Test
    void validReleaseUnderAnotherDesignIdentityCannotEnterTheCatalog() throws Exception {
        Fixture f = new Fixture(); Path wrong = f.catalog.resolve("0".repeat(64));
        Files.move(f.path.getParent(), wrong);
        assertThrows(IOException.class, () -> f.store.list(f.rules.kind()));
        assertThrows(IOException.class, () -> f.store.findArenaByHash(f.rules.metadata().hash()));
        assertArrayEquals(f.original, Files.readAllBytes(wrong.resolve(f.path.getFileName())));
    }

    @Test
    void genuinelyMissingCatalogSupportsInitialPublicationAndExactLookup() throws Exception {
        PublishedDesignStore store = new PublishedDesignStore(directory.resolve("new-catalog"), codec);
        ArenaRuleset rules = starter();
        DesignDependency dependency = new DesignDependency(rules.metadata().id(), rules.metadata().version(), rules.metadata().hash());
        assertTrue(store.list(rules.kind()).isEmpty());
        assertTrue(store.findExact(dependency).isEmpty());
        assertTrue(store.findArenaByHash(rules.metadata().hash()).isEmpty());
        store.seedBundled(rules);
        assertEquals(rules, store.findExact(dependency).orElseThrow());
        assertEquals(List.of(rules), store.list(rules.kind()));
    }

    @Test
    void fullVersionDirectoryStillAllowsAnIdenticalSeedButRefusesNewVersions() throws Exception {
        Fixture f = new Fixture();
        for (int i = 0; i < 255; i++) f.store.seedBundled(version(f.rules, "2.0." + i));
        assertEquals(256, f.store.list(f.rules.kind()).size());
        f.store.seedBundled(f.rules);
        assertArrayEquals(f.original, Files.readAllBytes(f.path));
        assertThrows(IOException.class, () -> f.store.seedBundled(version(f.rules, "2.0.255")));
        assertEquals(256, f.store.list(f.rules.kind()).size());
    }

    private ArenaRuleset version(ArenaRuleset source, String value) {
        var old = source.metadata();
        var metadata = new DesignMetadata(old.id(), old.schemaVersion(), value, old.author(), old.source(),
                old.dependencies(), "", old.permissions());
        var rules = new ArenaRuleset(metadata, source.width(), source.height(), source.durationSteps(),
                source.unitBudget(), source.layout(), source.victory());
        return (ArenaRuleset) codec.load(codec.writeEdited(rules, old.author()));
    }

    private ArenaRuleset starter() throws IOException {
        try (var input = getClass().getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            assertNotNull(input);
            return (ArenaRuleset) codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private void withMode(Path path, String deniedMode, Path unreadable, Operation assertions) throws Exception {
        assumeTrue(Files.getFileStore(path).supportsFileAttributeView("posix"));
        var original = Files.getPosixFilePermissions(path);
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(deniedMode));
            assumeFalse(Files.isReadable(unreadable), "Requires enforced POSIX permissions");
            assertions.run();
        } finally { Files.setPosixFilePermissions(path, original); }
    }

    @FunctionalInterface private interface Operation { void run() throws Exception; }

    private final class Fixture {
        final Path catalog = directory.resolve("published-designs");
        final PublishedDesignStore store = new PublishedDesignStore(catalog, codec);
        final ArenaRuleset rules = starter();
        final DesignDependency dependency = new DesignDependency(rules.metadata().id(), rules.metadata().version(), rules.metadata().hash());
        final Path path;
        final byte[] original;
        Fixture() throws Exception {
            store.seedBundled(rules);
            String id = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(rules.metadata().id().value().getBytes(StandardCharsets.UTF_8)));
            path = catalog.resolve(id).resolve(rules.metadata().version() + "-" + rules.metadata().hash() + ".json");
            original = Files.readAllBytes(path);
        }
        void assertReadWriteFailure() {
            assertThrows(IOException.class, () -> store.list(rules.kind()));
            assertThrows(IOException.class, () -> store.findArenaByHash(rules.metadata().hash()));
            assertThrows(IOException.class, () -> store.findExact(dependency));
            assertThrows(IOException.class, () -> store.requireCanEdit(rules, rules.metadata().author()));
            assertThrows(IOException.class, () -> store.validateSubmission(rules, rules.metadata().author()));
            assertThrows(IOException.class, () -> store.publish(rules, rules.metadata().author()));
            assertThrows(IOException.class, () -> store.seedBundled(rules));
        }
        void assertRestored() throws IOException {
            assertArrayEquals(original, Files.readAllBytes(path));
            assertEquals(List.of(rules), store.list(rules.kind()));
            assertEquals(rules, store.findArenaByHash(rules.metadata().hash()).orElseThrow());
            assertEquals(rules, store.findExact(dependency).orElseThrow());
            store.seedBundled(rules);
            assertArrayEquals(original, Files.readAllBytes(path));
        }
    }
}
