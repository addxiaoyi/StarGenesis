package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.api.design.DesignPermissions;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.ArenaRulesetEditorSession;
import dev.stargenesis.design.DesignCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ArenaCloneServiceTest {
    private static final UUID AUTHOR = new UUID(0, 1), PLAYER = new UUID(0, 2), OTHER = new UUID(0, 3);
    private static final DesignPermissions PUBLIC = new DesignPermissions(true, true, Set.of(OTHER));
    private static final DesignPermissions PRIVATE = new DesignPermissions(false, false, Set.of());
    @TempDir Path directory;
    private final DesignCodec codec = new DesignCodec();
    private PublishedDesignStore store() { return new PublishedDesignStore(directory, codec); }
    private ArenaCloneService service() { return new ArenaCloneService(store()); }

    @Test void cloneRetainsExactContentAndSourceButHasPersonalIdentityAndPrivatePermissions() throws Exception {
        ArenaRuleset source = source();
        var prepared = prepare(source, null);
        var editor = ArenaRulesetEditorSession.resume(PLAYER, prepared.checkpoint(), codec);
        ArenaRuleset draft = editor.draft();
        assertEquals(PLAYER, draft.metadata().author()); assertEquals(personalId(), draft.metadata().id().value());
        assertEquals("1.0.0", draft.metadata().version()); assertEquals(PRIVATE, draft.metadata().permissions());
        assertEquals(List.of(ArenaRoom.reference(source)), draft.metadata().dependencies());
        assertEquals(source.layout(), draft.layout()); assertEquals(source.victory(), draft.victory());
        assertEquals(source.width(), draft.width()); assertEquals(source.durationSteps(), draft.durationSteps());
        assertFalse(editor.canUndo()); assertThrows(IllegalStateException.class, () -> editor.save(codec));
        editor.preview(); ArenaRuleset saved = (ArenaRuleset) codec.load(editor.save(codec));
        assertEquals(saved, store().publish(saved, PLAYER));
        assertEquals(source, store().findExact(ArenaRoom.reference(source)).orElseThrow());
        byte[] copy = prepared.checkpoint(); copy[0] ^= 1;
        assertNotEquals(copy[0], prepared.checkpoint()[0]);
    }

    @Test void exactPublicCloneLicenseIsRequiredEvenForAuthorsAndEditorsAndSurvivesNewPrivateVersions() throws Exception {
        ArenaRuleset source = source();
        stored(source.metadata().id().value(), "1.0.10", AUTHOR, PRIVATE, starter());
        assertEquals(source, prepare(source, null).source());
        for (var permissions : List.of(new DesignPermissions(true, false, Set.of(PLAYER)),
                new DesignPermissions(false, true, Set.of(PLAYER)), PRIVATE)) {
            String id = "clone:denied/" + permissions.publicRead() + "/" + permissions.allowClone();
            ArenaRuleset denied = stored(id, "1.0.0", AUTHOR, permissions, starter());
            for (UUID actor : List.of(PLAYER, AUTHOR, OTHER))
                assertThrows(SecurityException.class, () -> service().prepare(actor, id, denied.metadata().version(), null));
        }
        assertThrows(SecurityException.class, () -> service().prepare(PLAYER, source.metadata().id().value(), "1.0.10", null));
    }

    @Test void targetVersionAdvancesBeyondPersonalSavedAndPublishedVersionsAndIgnoresForeignSave() throws Exception {
        ArenaRuleset source = source();
        ArenaRuleset personal = stored(personalId(), "1.0.9", PLAYER, PRIVATE, starter());
        assertEquals("1.0.10", prepare(source, null).target().version());
        assertEquals("1.0.10", prepare(source, bytes(source)).target().version());
        assertEquals("1.0.10", prepare(source, bytes(personal)).target().version());
        ArenaRuleset newerLocal = reseal(personal, new DesignMetadata(personal.metadata().id(), 2, "2.0.1", PLAYER,
                "local", List.of(), "", PRIVATE));
        assertEquals("2.0.2", prepare(source, bytes(newerLocal)).target().version());
        ArenaRuleset exhausted = reseal(personal, new DesignMetadata(personal.metadata().id(), 2, "2.0.999999", PLAYER,
                "local", List.of(), "", PRIVATE));
        assertThrows(IllegalStateException.class, () -> prepare(source, bytes(exhausted)));
    }

    @Test void confirmationRejectsWrongOwnerChangedSavedOrDraftAndDuplicateUseWithoutWriting() throws Exception {
        ArenaRuleset source = source(); byte[] saved = bytes(source), originalSaved = saved.clone(), draft = {1};
        var prepared = prepare(source, saved);
        var confirmation = new ArenaCloneService.Confirmation(PLAYER, prepared, draft, saved);
        draft[0] = 7; saved[0] ^= 1;
        assertThrows(SecurityException.class, () -> confirmation.apply(OTHER, service(), new byte[]{1}, originalSaved, b -> fail()));
        assertThrows(IllegalStateException.class, () -> confirmation.apply(PLAYER, service(), draft, originalSaved, b -> fail()));
        assertThrows(IllegalStateException.class, () -> confirmation.apply(PLAYER, service(), new byte[]{1}, saved, b -> fail()));
        confirmation.apply(PLAYER, service(), new byte[]{1}, originalSaved, b -> assertArrayEquals(prepared.checkpoint(), b));
        assertThrows(IllegalStateException.class, () -> confirmation.apply(PLAYER, service(), new byte[]{1}, originalSaved, b -> fail()));
    }

    @Test void commitFailureCanRetryAndLostReplyCannotOverwriteACommittedDraft() throws Exception {
        ArenaRuleset source = source();
        var confirmation = new ArenaCloneService.Confirmation(PLAYER, prepare(source, null), new byte[]{1}, null);
        assertThrows(IllegalStateException.class, () -> confirmation.apply(PLAYER, service(), new byte[]{1}, null,
                b -> { throw new IllegalStateException("disk"); }));
        AtomicReference<byte[]> committed = new AtomicReference<>();
        assertThrows(IllegalStateException.class, () -> confirmation.apply(PLAYER, service(), new byte[]{1}, null,
                b -> { committed.set(b); throw new IllegalStateException("lost reply"); }));
        assertThrows(IllegalStateException.class, () -> confirmation.apply(PLAYER, service(), committed.get(), null, b -> fail()));
        var retry = new ArenaCloneService.Confirmation(PLAYER, prepare(source, null), new byte[]{1}, null);
        assertThrows(IllegalStateException.class, () -> retry.apply(PLAYER, service(), new byte[]{1}, null,
                b -> { throw new IllegalStateException("disk"); }));
        assertDoesNotThrow(() -> retry.apply(PLAYER, service(), new byte[]{1}, null, committed::set));
    }

    @Test void newPersonalPublicationInvalidatesTheDisplayedTargetVersion() throws Exception {
        ArenaRuleset source = source();
        var confirmation = new ArenaCloneService.Confirmation(PLAYER, prepare(source, null), null, null);
        stored(personalId(), "1.0.10", PLAYER, PRIVATE, starter());
        assertEquals("个人发布版本已变化，请重新发起复制。", assertThrows(IllegalStateException.class,
                () -> confirmation.apply(PLAYER, service(), null, null, b -> fail())).getMessage());
        var prepared = prepare(source, null); assertEquals("1.0.11", prepared.target().version());
        new ArenaCloneService.Confirmation(PLAYER, prepared, null, null).apply(PLAYER, service(), null, null, b ->
                assertEquals("1.0.11", ArenaRulesetEditorSession.resume(PLAYER, b, codec).draft().metadata().version()));
    }

    @Test void sourceRemovalSymlinkAndValidContentReplacementCannotAlterConfirmedProvenance() throws Exception {
        ArenaRuleset source = source();
        var confirmation = new ArenaCloneService.Confirmation(PLAYER, prepare(source, null), null, null);
        Path file = file(source); byte[] original = Files.readAllBytes(file); Files.delete(file);
        assertThrows(IllegalArgumentException.class, () -> confirmation.apply(PLAYER, service(), null, null, b -> fail()));
        Path backup = directory.resolveSibling(directory.getFileName() + "-clone.backup"); Files.write(backup, original);
        Files.createSymbolicLink(file, backup);
        try { assertThrows(IOException.class, () -> confirmation.apply(PLAYER, service(), null, null, b -> fail())); }
        finally { Files.delete(file); Files.delete(backup); }
        ArenaRuleset changed = new ArenaRuleset(source.metadata(), source.width() + 1, source.height(), source.durationSteps(),
                source.unitBudget(), source.layout(), source.victory());
        changed = (ArenaRuleset) codec.load(codec.writeEdited(changed, AUTHOR));
        Path replacement = file.getParent().resolve(changed.metadata().version() + "-" + changed.metadata().hash() + ".json");
        Files.write(replacement, bytes(changed));
        assertThrows(IllegalStateException.class, () -> confirmation.apply(PLAYER, service(), null, null, b -> fail()));
        Files.delete(replacement); Files.write(file, original);
        assertDoesNotThrow(() -> confirmation.apply(PLAYER, service(), null, null, b -> assertTrue(b.length > 0)));
    }

    @Test void ambiguousOrCorruptHistoryFailsBeforeCloningAndCanBeRepaired() throws Exception {
        ArenaRuleset source = source(); Path file = file(source); byte[] original = Files.readAllBytes(file);
        Files.writeString(file, "{}"); assertThrows(IOException.class, () -> prepare(source, null)); Files.write(file, original);
        var m = source.metadata();
        ArenaRuleset duplicate = reseal(source, new DesignMetadata(m.id(), 2, m.version(), AUTHOR,
                "conflicting-version", m.dependencies(), "", PUBLIC));
        Path duplicatePath = file.getParent().resolve(m.version() + "-" + duplicate.metadata().hash() + ".json");
        Files.write(duplicatePath, bytes(duplicate)); assertThrows(IOException.class, () -> prepare(source, null)); Files.delete(duplicatePath);
        ArenaRuleset wrongAuthor = reseal(source, new DesignMetadata(m.id(), 2, "2.0.0", OTHER,
                "conflicting-author", m.dependencies(), "", PUBLIC));
        Path wrongPath = file.getParent().resolve("2.0.0-" + wrongAuthor.metadata().hash() + ".json");
        Files.write(wrongPath, bytes(wrongAuthor)); assertThrows(IOException.class, () -> prepare(source, null)); Files.delete(wrongPath);
        assertEquals(source, prepare(source, null).source());
    }

    @Test void fullEightTeamMapAndLegacyUpgradeKeepTheExactPinnedSource() throws Exception {
        var teams = new ArrayList<ArenaRuleset.Team>();
        for (int team = 0; team < 8; team++) {
            var spawns = new ArrayList<ArenaRuleset.Cell>();
            for (int slot = 0; slot < 8; slot++) spawns.add(new ArenaRuleset.Cell(120 + slot, 120 + team));
            teams.add(new ArenaRuleset.Team("t" + team, spawns));
        }
        var starter = starter();
        var large = new ArenaRuleset(starter.metadata(), 128, 128, 16, 64,
                new ArenaRuleset.Layout(List.of(), teams, List.of(new ArenaRuleset.Cell(119, 127))), starter.victory());
        ArenaRuleset source = stored("clone:large", "1.0.0", AUTHOR, PUBLIC, large);
        var cloned = ArenaRulesetEditorSession.resume(PLAYER, prepare(source, null).checkpoint(), codec);
        cloned.preview(); var saved = (ArenaRuleset) codec.load(cloned.save(codec));
        assertEquals(source.layout(), saved.layout()); assertEquals(64, saved.unitBudget());
        ArenaRuleset legacy;
        try (var input = getClass().getResourceAsStream("/examples/arena_ruleset.json")) {
            assertNotNull(input); legacy = (ArenaRuleset) codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
        store().seedBundled(legacy);
        var old = ArenaRulesetEditorSession.resume(PLAYER, prepare(legacy, null).checkpoint(), codec);
        assertNull(old.draft().layout()); old.upgrade(codec); old.preview();
        var upgraded = (ArenaRuleset) codec.load(old.save(codec)); assertNotNull(upgraded.layout());
        assertEquals(List.of(ArenaRoom.reference(legacy)), upgraded.metadata().dependencies());
    }

    @Test void malformedInputsAndAnImpostorPersonalIdentityCannotProduceADraft() throws Exception {
        ArenaRuleset source = source();
        assertThrows(IllegalArgumentException.class, () -> service().prepare(PLAYER, "../outside", "1.0.0", null));
        assertThrows(IllegalArgumentException.class, () -> service().prepare(PLAYER, "clone:source", "1.00.0", null));
        assertThrows(IllegalArgumentException.class, () -> service().prepare(PLAYER, "clone:missing", "1.0.0", null));
        assertThrows(IllegalArgumentException.class, () -> service().prepare(PLAYER, source.metadata().id().value(), "1.0.99", null));
        assertThrows(IllegalArgumentException.class, () -> prepare(source, new byte[]{(byte) 0xff}));
        assertThrows(IllegalArgumentException.class, () -> prepare(source, "{}".getBytes(StandardCharsets.UTF_8)));
        stored(personalId(), "1.0.0", OTHER, PRIVATE, starter());
        assertThrows(SecurityException.class, () -> prepare(source, null));
    }

    private ArenaCloneService.Prepared prepare(ArenaRuleset source, byte[] saved) throws IOException {
        return service().prepare(PLAYER, source.metadata().id().value(), source.metadata().version(), saved);
    }
    private static String personalId() { return "genesis:arena/player/" + PLAYER.toString().replace("-", ""); }
    private byte[] bytes(ArenaRuleset rules) { return codec.write(rules).getBytes(StandardCharsets.UTF_8); }
    private Path file(ArenaRuleset rules) throws IOException {
        try (var paths = Files.walk(directory)) {
            return paths.filter(p -> p.toString().endsWith(rules.metadata().hash() + ".json")).findFirst().orElseThrow();
        }
    }
    private ArenaRuleset source() throws Exception {
        var starter = starter(); store().seedBundled(starter);
        var editor = ArenaRulesetEditorSession.create(AUTHOR, starter); editor.adjustWidth(1); editor.grantEditor(OTHER);
        editor.setSharing(true, true); editor.preview();
        return (ArenaRuleset) store().publish(codec.load(editor.save(codec)), AUTHOR);
    }
    private ArenaRuleset stored(String id, String version, UUID author, DesignPermissions permissions, ArenaRuleset body) throws IOException {
        ArenaRuleset rules = reseal(body, new DesignMetadata(new DesignId(id), body.metadata().schemaVersion(), version,
                author, "arena-clone-test", List.of(), "", permissions));
        return (ArenaRuleset) store().publish(rules, author);
    }
    private ArenaRuleset reseal(ArenaRuleset body, DesignMetadata metadata) {
        return (ArenaRuleset) codec.load(codec.writeEdited(new ArenaRuleset(metadata, body.width(), body.height(),
                body.durationSteps(), body.unitBudget(), body.layout(), body.victory()), metadata.author()));
    }
    private ArenaRuleset starter() throws Exception {
        try (var input = getClass().getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            assertNotNull(input); return (ArenaRuleset) codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
    }
}
