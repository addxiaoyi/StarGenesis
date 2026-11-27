package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.ArenaRulesetEditorSession;
import dev.stargenesis.design.DesignCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ArenaEditServiceTest {
    private static final UUID AUTHOR = new UUID(0, 10), EDITOR = new UUID(0, 20), OTHER = new UUID(0, 30);
    @TempDir Path directory;
    private final DesignCodec codec = new DesignCodec();
    private PublishedDesignStore store() { return new PublishedDesignStore(directory, codec); }
    private ArenaEditService service() { return new ArenaEditService(store()); }

    @Test void authorizedEditorPreservesAuthorshipPermissionsAndDependenciesInANewDraftVersion() throws Exception {
        ArenaRuleset source = shared();
        var prepared = service().prepare(EDITOR, source.metadata().id().value(), source.metadata().version());
        var session = ArenaRulesetEditorSession.resume(EDITOR, prepared.checkpoint(), codec);
        assertEquals(source, session.saved());
        assertEquals(source.layout(), session.draft().layout());
        assertEquals(AUTHOR, session.draft().metadata().author());
        assertEquals(source.metadata().permissions(), session.draft().metadata().permissions());
        assertEquals(source.metadata().dependencies(), session.draft().metadata().dependencies());
        assertEquals("1.0.2", session.draft().metadata().version());
        assertThrows(IllegalStateException.class, () -> session.save(codec));
        assertThrows(SecurityException.class, () -> session.grantEditor(OTHER));
        session.adjustWidth(1);
        session.preview();
        ArenaRuleset saved = (ArenaRuleset) codec.load(session.save(codec));
        assertEquals(saved, store().publish(saved, EDITOR));
        assertEquals(source, store().findExact(ArenaRoom.reference(source)).orElseThrow());
        byte[] copy = prepared.checkpoint(); copy[0] ^= 1;
        assertNotEquals(copy[0], prepared.checkpoint()[0]);
    }

    @Test void publicReadDoesNotGrantEditingAndOnlyTheLatestVersionCanBeOpened() throws Exception {
        ArenaRuleset source = shared();
        assertThrows(SecurityException.class, () -> service().prepare(OTHER, source.metadata().id().value(), source.metadata().version()));
        var owner = ArenaRulesetEditorSession.edit(AUTHOR, source);
        owner.setSharing(true, true);
        ArenaRuleset publicSource = publish(owner, AUTHOR);
        assertThrows(SecurityException.class, () -> service().prepare(OTHER, publicSource.metadata().id().value(), publicSource.metadata().version()));
        assertThrows(IllegalStateException.class, () -> service().prepare(EDITOR, source.metadata().id().value(), source.metadata().version()));
        assertDoesNotThrow(() -> service().prepare(EDITOR, publicSource.metadata().id().value(), publicSource.metadata().version()));
        assertThrows(IllegalArgumentException.class, () -> service().prepare(EDITOR, "../outside", "1.0.0"));
        assertThrows(IllegalArgumentException.class, () -> service().prepare(EDITOR, source.metadata().id().value(), "1.00.0"));
        assertThrows(IllegalArgumentException.class, () -> service().prepare(EDITOR, "absent:arena", "1.0.0"));
    }

    @Test void confirmationRejectsNewerReleaseAndRevokedAclWithoutWriting() throws Exception {
        ArenaRuleset source = shared();
        var confirmation = new ArenaEditService.Confirmation(EDITOR, source, null, null);
        var owner = ArenaRulesetEditorSession.edit(AUTHOR, source);
        owner.adjustWidth(1); owner.bumpPatchVersion();
        ArenaRuleset newer = publish(owner, AUTHOR);
        assertThrows(IllegalStateException.class, () -> confirmation.apply(EDITOR, service(), null, null, b -> fail()));
        var latestConfirmation = new ArenaEditService.Confirmation(EDITOR, newer, null, null);
        owner.revokeEditor(EDITOR); publish(owner, AUTHOR);
        assertThrows(SecurityException.class, () -> latestConfirmation.apply(EDITOR, service(), null, null, b -> fail()));
        assertThrows(SecurityException.class, () -> store().requireCanEdit(source, EDITOR));
        owner.grantEditor(EDITOR); ArenaRuleset regranted = publish(owner, AUTHOR);
        assertThrows(IllegalStateException.class, () -> latestConfirmation.apply(EDITOR, service(), null, null, b -> fail()));
        var fresh = new ArenaEditService.Confirmation(EDITOR, regranted, null, null);
        assertDoesNotThrow(() -> fresh.apply(EDITOR, service(), null, null, b -> assertTrue(b.length > 0)));
    }

    @Test void confirmationOwnsSnapshotAndRefusesStaleSavedOrDraftBytesAndWrongActor() throws Exception {
        ArenaRuleset source = shared();
        byte[] draft = {1}, saved = {2};
        var confirmation = new ArenaEditService.Confirmation(EDITOR, source, draft, saved);
        draft[0] = 7; saved[0] = 8;
        assertThrows(SecurityException.class, () -> confirmation.apply(OTHER, service(), new byte[]{1}, new byte[]{2}, b -> fail()));
        assertThrows(IllegalStateException.class, () -> confirmation.apply(EDITOR, service(), draft, new byte[]{2}, b -> fail()));
        assertThrows(IllegalStateException.class, () -> confirmation.apply(EDITOR, service(), new byte[]{1}, saved, b -> fail()));
        confirmation.apply(EDITOR, service(), new byte[]{1}, new byte[]{2}, b -> assertEquals(AUTHOR,
                ArenaRulesetEditorSession.resume(EDITOR, b, codec).draft().metadata().author()));
        assertThrows(IllegalStateException.class, () -> confirmation.apply(EDITOR, service(), new byte[]{1}, new byte[]{2}, b -> fail()));
    }

    @Test void failedCommitCanRetryButLostReplyCannotOverwriteAlreadyChangedDraft() throws Exception {
        ArenaRuleset source = shared();
        var confirmation = new ArenaEditService.Confirmation(EDITOR, source, new byte[]{1}, null);
        assertThrows(IllegalStateException.class, () -> confirmation.apply(EDITOR, service(), new byte[]{1}, null,
                b -> { throw new IllegalStateException("disk"); }));
        AtomicReference<byte[]> committed = new AtomicReference<>();
        assertThrows(IllegalStateException.class, () -> confirmation.apply(EDITOR, service(), new byte[]{1}, null,
                b -> { committed.set(b); throw new IllegalStateException("lost reply"); }));
        assertThrows(IllegalStateException.class, () -> confirmation.apply(EDITOR, service(), committed.get(), null, b -> fail()));
        assertEquals(source, ArenaRulesetEditorSession.resume(EDITOR, committed.get(), codec).saved());
        var retry = new ArenaEditService.Confirmation(EDITOR, source, new byte[]{1}, null);
        assertThrows(IllegalStateException.class, () -> retry.apply(EDITOR, service(), new byte[]{1}, null,
                b -> { throw new IllegalStateException("disk"); }));
        assertDoesNotThrow(() -> retry.apply(EDITOR, service(), new byte[]{1}, null, committed::set));
    }

    @Test void sourceRemovalAndLinkReplacementRejectTheConfirmationUntilRepaired() throws Exception {
        ArenaRuleset source = shared();
        var confirmation = new ArenaEditService.Confirmation(EDITOR, source, null, null);
        Path file;
        try (var paths = Files.walk(directory)) {
            file = paths.filter(p -> p.getFileName().toString().contains(source.metadata().hash())).findFirst().orElseThrow();
        }
        byte[] original = Files.readAllBytes(file);
        Files.delete(file);
        assertThrows(IllegalArgumentException.class, () -> confirmation.apply(EDITOR, service(), null, null, b -> fail()));
        Path backup = directory.resolve("source.backup"); Files.write(backup, original); Files.createSymbolicLink(file, backup);
        assertThrows(IOException.class, () -> confirmation.apply(EDITOR, service(), null, null, b -> fail()));
        Files.delete(file); Files.write(file, original);
        assertDoesNotThrow(() -> confirmation.apply(EDITOR, service(), null, null, b -> assertTrue(b.length > 0)));
    }

    @Test void resetRecoversPersonalVersionAfterCollaborativeSaveAndAclRevocation() throws Exception {
        ArenaRuleset source = shared();
        var personal = ArenaRulesetEditorSession.create(EDITOR, starter());
        ArenaRuleset first = publish(personal, EDITOR);
        for (int i = 0; i < 10; i++) personal.bumpPatchVersion();
        ArenaRuleset latest = publish(personal, EDITOR);
        var owner = ArenaRulesetEditorSession.edit(AUTHOR, source); owner.revokeEditor(EDITOR); publish(owner, AUTHOR);
        assertEquals(latest, service().personalPrevious(EDITOR, source));
        assertEquals(latest, service().personalPrevious(EDITOR, first));
        var reset = ArenaRulesetEditorSession.create(EDITOR, starter(), service().personalPrevious(EDITOR, source));
        assertEquals("1.0.11", reset.draft().metadata().version());
        assertEquals(EDITOR, reset.draft().metadata().author());
        assertEquals(first.metadata().id(), reset.draft().metadata().id());
        personal.bumpPatchVersion(); personal.preview();
        ArenaRuleset local = (ArenaRuleset) codec.load(personal.save(codec));
        assertEquals(local, service().personalPrevious(EDITOR, local));
        assertNull(service().personalPrevious(OTHER, source));
    }

    @Test void personalIdentityCannotBeReusedWithAnotherDeclaredAuthor() throws Exception {
        ArenaRuleset source = shared();
        var m = source.metadata();
        var impostor = new ArenaRuleset(new DesignMetadata(new DesignId("genesis:arena/player/" + OTHER.toString().replace("-", "")),
                m.schemaVersion(), m.version(), AUTHOR, m.source(), m.dependencies(), "", m.permissions()),
                source.width(), source.height(), source.durationSteps(), source.unitBudget(), source.layout(), source.victory());
        store().publish(impostor, AUTHOR);
        assertThrows(SecurityException.class, () -> service().personalPrevious(OTHER, null));
    }

    private ArenaRuleset shared() throws Exception {
        store().seedBundled(starter());
        var session = ArenaRulesetEditorSession.create(AUTHOR, starter());
        session.grantEditor(EDITOR);
        return publish(session, AUTHOR);
    }

    private ArenaRuleset publish(ArenaRulesetEditorSession session, UUID actor) throws Exception {
        session.preview();
        return (ArenaRuleset) store().publish(codec.load(session.save(codec)), actor);
    }

    private ArenaRuleset starter() throws Exception {
        try (var input = getClass().getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            assertNotNull(input);
            return (ArenaRuleset) codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
    }
}
