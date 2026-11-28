package dev.stargenesis.paper.design;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.stargenesis.api.design.*;
import dev.stargenesis.design.*;
import dev.stargenesis.paper.blueprint.BlueprintStore;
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

class SignedBlueprintImportServiceTest {
    private static final DesignId SOURCE = new DesignId("publisher:source"), TARGET = new DesignId("player:copy");
    @TempDir Path root;

    @Test void licensedCopyIsPrivateEditableAndKeepsExactProvenanceAndDependencyPins() throws Exception {
        var f = new Fixture();
        var dependency = new DesignDependency(new DesignId("publisher:component"), "2.0.0", "a".repeat(64));
        var original = f.stage(blueprint(OTHER, new DesignPermissions(true, true, Set.of(OTHER)), List.of(dependency)));
        var before = savedData(root.resolve("imports"));
        var copy = f.service.cloneBlueprint(OWNER, SOURCE, TARGET);
        assertEquals(copy, new BlueprintStore(root.resolve("blueprints"), new DesignCodec()).loadFor(OWNER, OWNER, TARGET).orElseThrow());
        assertEquals(OWNER, copy.metadata().author());
        assertEquals("1.0.0", copy.metadata().version());
        assertEquals(new DesignPermissions(false, false, Set.of()), copy.metadata().permissions());
        assertEquals(List.of(dependency), copy.metadata().dependencies());
        assertEquals(original.components(), copy.components());
        assertEquals(original.connections(), copy.connections());
        assertEquals("signed-clone:" + KEY + ":" + OTHER + ":publisher:source@2.3.4#" + original.metadata().hash(), copy.metadata().source());
        assertNotEquals(original.metadata().hash(), copy.metadata().hash());
        assertEquals(before, savedData(root.resolve("imports")));
        assertThrows(SecurityException.class, () -> f.blueprints.loadFor(OTHER, OWNER, TARGET));
        var workspace = new BlueprintWorkspace(copy);
        workspace.move("core", 2, 0, 0);
        var edited = f.blueprints.save(OWNER, workspace.current(), copy.metadata().hash());
        assertEquals(2, edited.components().getFirst().x());
        assertEquals(copy.metadata().source(), edited.metadata().source());
    }

    @Test void owningAnImportDoesNotGrantReadAccess() throws Exception {
        var f = new Fixture();
        f.stage(blueprint(OTHER, new DesignPermissions(false, true, Set.of()), List.of()));
        assertThrows(SecurityException.class, () -> f.service.cloneBlueprint(OWNER, SOURCE, TARGET));
        assertTrue(f.blueprints.list(OWNER).isEmpty());
    }

    @Test void publicReadDoesNotGrantCloning() throws Exception {
        var f = new Fixture();
        f.stage(blueprint(OTHER, new DesignPermissions(true, false, Set.of()), List.of()));
        assertThrows(SecurityException.class, () -> f.service.cloneBlueprint(OWNER, SOURCE, TARGET));
        assertTrue(f.blueprints.list(OWNER).isEmpty());
    }

    @Test void editorNeedsExplicitCloningPermission() throws Exception {
        var f = new Fixture();
        f.stage(blueprint(OTHER, new DesignPermissions(false, false, Set.of(OWNER)), List.of()));
        assertThrows(SecurityException.class, () -> f.service.cloneBlueprint(OWNER, SOURCE, TARGET));
        assertTrue(f.blueprints.list(OWNER).isEmpty());
    }

    @Test void privateSignedEditorGrantAndCloneLicenseAllowASeparatePrivateCopy() throws Exception {
        var f = new Fixture();
        f.stage(blueprint(OTHER, new DesignPermissions(false, true, Set.of(OWNER)), List.of()));
        assertEquals(OWNER, f.service.cloneBlueprint(OWNER, SOURCE, TARGET).metadata().author());
    }

    @Test void originalAuthorMayCopyOwnPrivateDesignWithoutACloneGrant() throws Exception {
        var f = new Fixture();
        f.stage(blueprint(OWNER, new DesignPermissions(false, false, Set.of()), List.of()));
        assertEquals(OWNER, f.service.cloneBlueprint(OWNER, SOURCE, TARGET).metadata().author());
    }

    @Test void anotherPlayersPrivateImportCannotBeUsedEvenWithAPublicLicense() throws Exception {
        var f = new Fixture(); f.shared();
        assertThrows(IOException.class, () -> f.service.cloneBlueprint(new UUID(0, 999), SOURCE, TARGET));
        assertTrue(f.blueprints.list(new UUID(0, 999)).isEmpty());
    }

    @Test void identicalSourceAndTargetAreRejectedBeforeReadingStorage() {
        var service = new SignedBlueprintImportService((owner, id) -> { fail("Must reject before reading"); return null; },
                copy -> { fail("Must not save"); return null; });
        assertThrows(IllegalArgumentException.class, () -> service.cloneBlueprint(OWNER, SOURCE, SOURCE));
    }

    @Test void revokedPublisherIsRecheckedBeforeEveryCopyAndLeavesEarlierCopyIntact() throws Exception {
        var f = new Fixture(); f.shared();
        var saved = f.service.cloneBlueprint(OWNER, SOURCE, TARGET);
        new PublisherKeyStore(root.resolve("trusted-publishers")).revoke(KEY, "withdrawn");
        assertThrows(IOException.class, () -> f.service.cloneBlueprint(OWNER, SOURCE, new DesignId("player:later")));
        assertEquals(saved, f.blueprints.load(OWNER, TARGET).orElseThrow());
        assertEquals(1, f.blueprints.list(OWNER).size());
    }

    @Test void tamperedEnvelopeIsRejectedWithoutCreatingAnEditorDocument() throws Exception {
        var f = new Fixture(); f.shared();
        Path file;
        try (var files = Files.list(root.resolve("imports").resolve(OWNER.toString()))) { file = files.findFirst().orElseThrow(); }
        var mapper = new ObjectMapper();
        var manifest = (ObjectNode) mapper.readTree(Files.readString(file));
        var envelope = (ObjectNode) mapper.readTree(manifest.path("signedEnvelope").asText());
        envelope.put("signature", java.util.Base64.getEncoder().encodeToString(new byte[64]));
        manifest.put("signedEnvelope", mapper.writeValueAsString(envelope));
        Files.writeString(file, mapper.writeValueAsString(manifest));
        assertThrows(IOException.class, () -> f.service.cloneBlueprint(OWNER, SOURCE, TARGET));
        assertTrue(f.blueprints.list(OWNER).isEmpty());
    }

    @Test void manifestPublisherCannotBeSubstitutedForSignedProvenance() throws Exception {
        var f = new Fixture(); f.shared();
        Path file;
        try (var files = Files.list(root.resolve("imports").resolve(OWNER.toString()))) { file = files.findFirst().orElseThrow(); }
        Files.writeString(file, Files.readString(file).replaceFirst(KEY, "publisher.substituted"));
        assertThrows(IOException.class, () -> f.service.cloneBlueprint(OWNER, SOURCE, TARGET));
        assertTrue(f.blueprints.list(OWNER).isEmpty());
    }

    @Test void signedProgramCannotBeImplicitlyConvertedOrExecutedAsABlueprint() throws Exception {
        var f = new Fixture();
        var metadata = blueprint(OTHER, new DesignPermissions(true, true, Set.of()), List.of()).metadata();
        f.stageDocument(new Program(metadata, List.of(new Program.Node("wait", Program.Operation.WAIT,
                Program.ValueType.NONE, Program.ValueType.NONE, Map.of())), List.of(), 1));
        assertThrows(IOException.class, () -> f.service.cloneBlueprint(OWNER, SOURCE, TARGET));
        assertTrue(f.blueprints.list(OWNER).isEmpty());
    }

    @Test void existingBlueprintIncludingUnsavedEditorBaseCannotBeOverwritten() throws Exception {
        var f = new Fixture(); f.shared();
        var existing = f.blueprints.save(OWNER, f.blueprints.newBlueprint(OWNER, TARGET), "");
        var workspace = new BlueprintWorkspace(existing);
        workspace.move("core", 3, 0, 0);
        var before = savedData(root.resolve("blueprints"));
        assertThrows(IOException.class, () -> f.service.cloneBlueprint(OWNER, SOURCE, TARGET));
        assertEquals(before, savedData(root.resolve("blueprints")));
        assertEquals(3, f.blueprints.save(OWNER, workspace.current(), existing.metadata().hash()).components().getFirst().x());
    }

    @Test void fullDestinationCannotBeBypassedByUsingASignedImport() throws Exception {
        var f = new Fixture(); f.shared();
        for (int i = 0; i < BlueprintStore.MAX_BLUEPRINTS_PER_PLAYER; i++)
            f.blueprints.save(OWNER, f.blueprints.newBlueprint(OWNER, new DesignId("player:existing-" + i)), "");
        assertThrows(IOException.class, () -> f.service.cloneBlueprint(OWNER, SOURCE, TARGET));
        assertEquals(BlueprintStore.MAX_BLUEPRINTS_PER_PLAYER, f.blueprints.list(OWNER).size());
    }

    @Test void writeFailureBeforePublicationCanRetryWithoutChangingSource() throws Exception {
        var f = new Fixture(); f.shared();
        var before = savedData(root.resolve("imports"));
        var failing = new SignedBlueprintImportService(f.imports::loadVerified, copy -> { throw new IOException("Injected before publication"); });
        assertThrows(IOException.class, () -> failing.cloneBlueprint(OWNER, SOURCE, TARGET));
        assertTrue(f.blueprints.list(OWNER).isEmpty());
        assertNotNull(f.service.cloneBlueprint(OWNER, SOURCE, TARGET));
        assertEquals(before, savedData(root.resolve("imports")));
    }

    @Test void lostResponseAfterPublicationCannotRewriteTheSavedCloneOnRetry() throws Exception {
        var f = new Fixture(); f.shared();
        var failing = new SignedBlueprintImportService(f.imports::loadVerified, copy -> {
            f.blueprints.save(OWNER, copy, ""); throw new IOException("Injected after publication");
        });
        assertThrows(IOException.class, () -> failing.cloneBlueprint(OWNER, SOURCE, TARGET));
        var before = savedData(root.resolve("blueprints"));
        assertThrows(IOException.class, () -> f.service.cloneBlueprint(OWNER, SOURCE, TARGET));
        assertEquals(before, savedData(root.resolve("blueprints")));
        assertEquals(TARGET, f.blueprints.load(OWNER, TARGET).orElseThrow().metadata().id());
    }

    @Test void releasedImportSnapshotDoesNotHoldTheImportLockDuringDestinationSave() throws Exception {
        var f = new Fixture(); f.shared();
        var service = new SignedBlueprintImportService(f.imports::loadVerified, copy -> {
            // Reenter a different store on the same thread; nested document locks would reject.
            var saved = f.blueprints.save(OWNER, copy, "");
            assertEquals(SOURCE, f.imports.load(OWNER, SOURCE).metadata().id());
            return saved;
        });
        assertNotNull(service.cloneBlueprint(OWNER, SOURCE, TARGET));
    }

    @Test void revocationAfterVerifiedSnapshotDoesNotRetroactivelyRollBackAClone() throws Exception {
        var f = new Fixture(); f.shared();
        var service = new SignedBlueprintImportService((owner, id) -> {
            var verified = f.imports.loadVerified(owner, id);
            new PublisherKeyStore(root.resolve("trusted-publishers")).revoke(KEY, "snapshot boundary");
            return verified;
        }, copy -> f.blueprints.save(OWNER, copy, ""));
        var saved = service.cloneBlueprint(OWNER, SOURCE, TARGET);
        assertEquals(saved, f.blueprints.load(OWNER, TARGET).orElseThrow());
        assertThrows(IOException.class, () -> f.service.cloneBlueprint(OWNER, SOURCE, new DesignId("player:next")));
    }

    @Test void concurrentImporterInstancesCannotOverwriteTheSameDestination() throws Exception {
        var f = new Fixture(); f.shared();
        var other = new SignedBlueprintImportService(new SignedDesignPackageStore(root), new BlueprintStore(root.resolve("blueprints"), new DesignCodec()));
        var ready = new CountDownLatch(2); var start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var tasks = List.of(f.service, other).stream().map(service -> executor.submit(() -> {
                ready.countDown(); assertTrue(start.await(5, TimeUnit.SECONDS));
                try { service.cloneBlueprint(OWNER, SOURCE, TARGET); return true; }
                catch (IOException conflict) { assertTrue(conflict.getMessage().contains("already exists")); return false; }
            })).toList();
            assertTrue(ready.await(5, TimeUnit.SECONDS)); start.countDown();
            int successes = 0;
            for (var task : tasks) if (task.get(5, TimeUnit.SECONDS)) successes++;
            assertEquals(1, successes);
            assertEquals(1, f.blueprints.list(OWNER).size());
        } finally { start.countDown(); executor.shutdownNow(); assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS)); }
    }

    private static Blueprint blueprint(UUID author, DesignPermissions permissions, List<DesignDependency> dependencies) {
        return new Blueprint(new DesignMetadata(SOURCE, 1, "2.3.4", author, "publisher-original", dependencies, "", permissions),
                List.of(new Blueprint.Component("core", "genesis:core", 0, 0, 0, 0)), List.of());
    }

    private final class Fixture {
        final KeyPair keys;
        final SignedDesignPackageStore imports;
        final BlueprintStore blueprints;
        final SignedBlueprintImportService service;
        Fixture() throws Exception {
            keys = trusted(root, KEY); imports = new SignedDesignPackageStore(root);
            blueprints = new BlueprintStore(root.resolve("blueprints"), new DesignCodec());
            service = new SignedBlueprintImportService(imports, blueprints);
        }
        void shared() throws Exception { stage(blueprint(OTHER, new DesignPermissions(true, true, Set.of()), List.of())); }
        Blueprint stage(Blueprint document) throws Exception { return (Blueprint) stageDocument(document); }
        DesignDocument stageDocument(DesignDocument document) throws Exception {
            var codec = new DesignCodec(); var sealed = codec.load(codec.seal(document));
            Files.writeString(root.resolve("design-inbox/source.json"), new SignedDesignCodec(codec).sign(sealed, KEY, keys.getPrivate()));
            imports.install(OWNER, "source"); return sealed;
        }
    }
}
