package dev.stargenesis.paper;

import dev.stargenesis.api.design.*;
import dev.stargenesis.design.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class DesignCloneServiceTest {
    private static final UUID AUTHOR = new UUID(0, 1), PLAYER = new UUID(0, 2), OTHER = new UUID(0, 3);
    @TempDir Path directory;
    private final DesignCodec codec = new DesignCodec();
    private final DesignExchange exchange = new DesignExchange(codec);
    private final java.security.KeyPair key = DesignExchange.newSigningKey();
    private SignedDesignArchiveStore archive() { return new SignedDesignArchiveStore(directory, exchange); }
    private DesignSigningTrustFileStore trust() { return new DesignSigningTrustFileStore(directory); }
    private DesignCloneService service() { return new DesignCloneService(archive(), trust(), 128); }

    @Test void bothKindsCloneToPrivateDraftWithExactProvenanceAndFreshPreviewRequired() throws Exception {
        for (DesignKind kind : List.of(DesignKind.BLUEPRINT, DesignKind.PROGRAM)) {
            DesignDocument source = example(kind);
            String hash = archive(source);
            var prepared = service().prepare(PLAYER, hash, kind);
            DesignDocument clone;
            if (kind == DesignKind.PROGRAM) {
                var editor = ProgramEditorSession.resume(PLAYER, prepared.checkpoint(), codec);
                assertThrows(IllegalStateException.class, () -> editor.save(codec));
                editor.preview(); clone = codec.load(editor.save(codec));
                assertEquals(((Program) source).nodes(), ((Program) clone).nodes());
            } else {
                var editor = BlueprintEditorSession.restoreCheckpoint(PLAYER, prepared.checkpoint(), codec, ModuleCatalog.standard(), BlueprintBudget.standard());
                assertThrows(IllegalStateException.class, () -> editor.save(codec));
                editor.preview(); clone = codec.load(editor.save(codec));
                assertEquals(((Blueprint) source).components(), ((Blueprint) clone).components());
            }
            assertEquals(PLAYER, clone.metadata().author());
            assertEquals(new DesignPermissions(false, false, Set.of()), clone.metadata().permissions());
            assertEquals(List.of(new DesignDependency(source.metadata().id(), source.metadata().version(), source.metadata().hash())), clone.metadata().dependencies());
            assertEquals(source, archive().find(hash).orElseThrow().document());
            byte[] bytes = prepared.checkpoint(); bytes[0] ^= 1;
            assertNotEquals(bytes[0], prepared.checkpoint()[0]);
        }
    }

    @Test void aclRequiresBothReadAccessAndClonePermissionIncludingForAuthors() throws Exception {
        for (DesignKind kind : List.of(DesignKind.BLUEPRINT, DesignKind.PROGRAM)) {
            for (var permission : List.of(new DesignPermissions(false, true, Set.of()), new DesignPermissions(true, false, Set.of()))) {
                String hash = archive(withPermissions(example(kind), permission));
                assertThrows(SecurityException.class, () -> service().prepare(PLAYER, hash, kind));
                if (!permission.allowClone()) assertThrows(SecurityException.class, () -> service().prepare(AUTHOR, hash, kind));
                else assertDoesNotThrow(() -> service().prepare(AUTHOR, hash, kind));
            }
            String hash = archive(withPermissions(example(kind), new DesignPermissions(false, true, Set.of(PLAYER))));
            assertDoesNotThrow(() -> service().prepare(PLAYER, hash, kind));
            assertThrows(SecurityException.class, () -> service().prepare(OTHER, hash, kind));
        }
    }

    @Test void sourceTamperCannotBecomeNewCloneProvenance() throws Exception {
        Blueprint source = (Blueprint) example(DesignKind.BLUEPRINT);
        var c = source.components().getFirst();
        List<Blueprint.Component> changed = source.components().stream().map(n -> n.id().equals(c.id())
                ? new Blueprint.Component(n.id(), n.type(), n.x(), n.y(), n.z(), (n.rotation() + 1) % 4) : n).toList();
        assertThrows(IllegalArgumentException.class, () -> BlueprintEditorSession.cloneFor(PLAYER,
                new Blueprint(source.metadata(), changed, source.connections()), ModuleCatalog.standard(), BlueprintBudget.standard()));
        Program program = (Program) example(DesignKind.PROGRAM);
        assertThrows(IllegalArgumentException.class, () -> ProgramEditorSession.cloneFor(PLAYER,
                new Program(program.metadata(), program.nodes(), program.edges(), 64)));
    }

    @Test void currentTrustIsRecheckedOnConfirmButHistoricalInspectionStillWorks() throws Exception {
        String hash = archive(example(DesignKind.PROGRAM));
        var confirmation = new DesignCloneService.Confirmation(PLAYER, hash, DesignKind.PROGRAM, null, null);
        service().prepare(PLAYER, hash, DesignKind.PROGRAM);
        trust().revoke(AUTHOR);
        assertTrue(archive().find(hash).isPresent());
        assertThrows(SecurityException.class, () -> confirmation.apply(PLAYER, service(), null, null, b -> fail("revoked")));
        trust().trust(AUTHOR, DesignExchange.newSigningKey().getPublic().getEncoded());
        assertThrows(SecurityException.class, () -> confirmation.apply(PLAYER, service(), null, null, b -> fail("rotated")));
        trust().trust(AUTHOR, key.getPublic().getEncoded());
        assertDoesNotThrow(() -> confirmation.apply(PLAYER, service(), null, null, b -> assertTrue(b.length > 0)));
    }

    @Test void confirmationChecksBothSavedAndDraftBytesAndOwnerBeforeWriting() throws Exception {
        String hash = archive(example(DesignKind.PROGRAM));
        byte[] draft = {1}, saved = {2};
        var confirmation = new DesignCloneService.Confirmation(PLAYER, hash, DesignKind.PROGRAM, draft, saved);
        draft[0] = 7; saved[0] = 8;
        assertThrows(SecurityException.class, () -> confirmation.apply(OTHER, service(), new byte[]{1}, new byte[]{2}, b -> fail()));
        assertThrows(IllegalStateException.class, () -> confirmation.apply(PLAYER, service(), draft, new byte[]{2}, b -> fail()));
        assertThrows(IllegalStateException.class, () -> confirmation.apply(PLAYER, service(), new byte[]{1}, saved, b -> fail()));
        confirmation.apply(PLAYER, service(), new byte[]{1}, new byte[]{2}, b -> assertTrue(b.length > 0));
        assertThrows(IllegalStateException.class, () -> confirmation.apply(PLAYER, service(), new byte[]{1}, new byte[]{2}, b -> fail()));
    }

    @Test void failedPersistenceCanRetryAndCommittedButLostReplyCannotOverwriteNewDraft() throws Exception {
        String hash = archive(example(DesignKind.PROGRAM));
        var confirmation = new DesignCloneService.Confirmation(PLAYER, hash, DesignKind.PROGRAM, new byte[]{1}, null);
        AtomicReference<byte[]> committed = new AtomicReference<>();
        assertThrows(IllegalStateException.class, () -> confirmation.apply(PLAYER, service(), new byte[]{1}, null,
                b -> { throw new IllegalStateException("disk"); }));
        assertThrows(IllegalStateException.class, () -> confirmation.apply(PLAYER, service(), new byte[]{1}, null,
                b -> { committed.set(b); throw new IllegalStateException("reply"); }));
        assertThrows(IllegalStateException.class, () -> confirmation.apply(PLAYER, service(), committed.get(), null, b -> fail()));
        assertEquals(PLAYER, ProgramEditorSession.resume(PLAYER, committed.get(), codec).actor());
    }

    @Test void budgetsAndUnsupportedKindsFailBeforeProducingAnEditableDraft() throws Exception {
        Program source = (Program) example(DesignKind.PROGRAM);
        String complete = archive(seal(new Program(source.metadata(), IntStream.range(0, 256).mapToObj(i ->
                new Program.Node("n" + i, Program.Operation.WAIT, Program.ValueType.NONE, Program.ValueType.NONE, Map.of())).toList(), List.of(), 128)));
        assertEquals(256, ProgramEditorSession.resume(PLAYER, service().prepare(PLAYER, complete, DesignKind.PROGRAM).checkpoint(), codec).draft().nodes().size());
        String budget = archive(seal(new Program(source.metadata(), source.nodes(), source.edges(), 129)));
        assertThrows(IllegalArgumentException.class, () -> service().prepare(PLAYER, budget, DesignKind.PROGRAM));
        String blueprint = archive(example(DesignKind.BLUEPRINT));
        assertThrows(IllegalArgumentException.class, () -> service().prepare(PLAYER, blueprint, DesignKind.PROGRAM));
        DesignDocument protocol = codec.load(Files.readString(Path.of("../stargenesis-design/src/main/resources/examples/protocol.json")));
        String protocolHash = archive(protocol);
        assertThrows(IllegalArgumentException.class, () -> service().prepare(PLAYER, protocolHash, DesignKind.PROTOCOL));
        assertThrows(IllegalArgumentException.class, () -> service().prepare(PLAYER, "0".repeat(64), DesignKind.PROGRAM));
        assertThrows(IllegalArgumentException.class, () -> service().prepare(PLAYER, "../escape", DesignKind.PROGRAM));
    }

    @Test void archiveDeletionTamperAndSymlinksRejectConfirmationAndKeepPlayerBytes() throws Exception {
        String hash = archive(example(DesignKind.PROGRAM));
        Path file = directory.resolve("design-library/" + hash + ".sgdesign");
        byte[] original = Files.readAllBytes(file);
        var confirmation = new DesignCloneService.Confirmation(PLAYER, hash, DesignKind.PROGRAM, null, null);
        Files.delete(file);
        assertThrows(IllegalArgumentException.class, () -> confirmation.apply(PLAYER, service(), null, null, b -> fail()));
        byte[] damaged = original.clone(); damaged[damaged.length - 1] ^= 1; Files.write(file, damaged);
        assertThrows(IOException.class, () -> confirmation.apply(PLAYER, service(), null, null, b -> fail()));
        Files.delete(file); Path backing = directory.resolve("original.sgdesign");Files.write(backing, original);
        Files.createSymbolicLink(file, backing);
        assertThrows(IOException.class, () -> confirmation.apply(PLAYER, service(), null, null, b -> fail()));
        Files.delete(file);Files.write(file, original);
        assertDoesNotThrow(() -> confirmation.apply(PLAYER, service(), null, null, b -> assertTrue(b.length > 0)));
        assertArrayEquals(original, Files.readAllBytes(file));
    }

    @Test void blueprintCanExtendBeyondInitialViewButMustFitPhysicalBudget() throws Exception {
        Blueprint source = (Blueprint) example(DesignKind.BLUEPRINT);
        for (int count : List.of(4, 6, 33)) {
            var components = new java.util.ArrayList<>(source.components());
            if (count == 33) components.set(0, new Blueprint.Component("core", "genesis:core", 0, 0, -16, 0));
            var connections = new java.util.ArrayList<Blueprint.Connection>();
            for (int i = 1; i < count; i++) {
                components.add(new Blueprint.Component("n" + i, "genesis:frame", count == 6 ? i : 0,
                        count == 4 ? i : 0, count == 33 ? i - 16 : 0, 0));
                connections.add(new Blueprint.Connection(i == 1 ? "core" : "n" + (i - 1), "n" + i));
            }
            String hash = archive(seal(new Blueprint(source.metadata(), components, connections)));
            if (count == 33) {
                assertThrows(IllegalArgumentException.class, () -> service().prepare(PLAYER, hash, DesignKind.BLUEPRINT));
            } else {
                var editor = BlueprintEditorSession.restoreCheckpoint(PLAYER,
                        service().prepare(PLAYER, hash, DesignKind.BLUEPRINT).checkpoint(), codec,
                        ModuleCatalog.standard(), BlueprintBudget.standard());
                assertEquals(components, editor.draft().components());
                assertTrue(editor.preview().canSave());
                assertEquals(components, ((Blueprint) codec.load(editor.save(codec))).components());
            }
        }
    }

    private DesignDocument example(DesignKind kind) throws IOException {
        return codec.load(Files.readString(Path.of("../stargenesis-design/src/main/resources/examples/"
                + kind.name().toLowerCase(java.util.Locale.ROOT) + ".json")));
    }
    private String archive(DesignDocument document) throws IOException {
        trust().trust(AUTHOR, key.getPublic().getEncoded());
        return archive().importSigned(exchange.sign(codec.write(document), key).encode(), trust()).artifactHash();
    }
    private DesignDocument seal(DesignDocument doc) { return codec.load(codec.writeEdited(doc, AUTHOR)); }
    private DesignDocument withPermissions(DesignDocument doc, DesignPermissions permissions) {
        var old = doc.metadata();
        var m = new DesignMetadata(old.id(), old.schemaVersion(), old.version(), old.author(), old.source(), old.dependencies(), "", permissions);
        if (doc instanceof Blueprint b) return seal(new Blueprint(m, b.components(), b.connections()));
        Program p = (Program) doc; return seal(new Program(m, p.nodes(), p.edges(), p.maxInstructionsPerStep()));
    }
}
