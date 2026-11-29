package dev.stargenesis.paper.blueprint;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.design.Blueprint;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.paper.runtime.EditorCommandPlayer;
import net.kyori.adventure.text.Component;
import org.bukkit.event.player.PlayerQuitEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class BlueprintControllerTest {
    private static final DesignId ID = new DesignId("player:rover");
    @TempDir Path directory;
    private final EditorCommandPlayer.Environment environment = new EditorCommandPlayer.Environment();
    private final EditorCommandPlayer owner = player(1);
    private final EditorCommandPlayer editor = player(2);
    private BlueprintStore store;
    private BlueprintController controller;

    @BeforeEach void setup() throws Exception {
        store = new BlueprintStore(directory, new DesignCodec());
        controller = new BlueprintController(environment.plugin, store);
    }

    @Test void deniedCommandsDoNotCreateOrExposeAWorkspace() throws Exception {
        owner.allowed = false;
        for (var args : List.of(new String[]{"create", ID.value()}, new String[]{"list"}, new String[]{"preview"}, new String[]{"save"})) {
            owner.clear(); assertTrue(handle(controller, owner, args));
            assertEquals(1, owner.messages.size()); assertTrue(owner.text().contains("permission denied"));
        }
        assertTrue(store.list(owner.id).isEmpty());
        owner.allowed = true; command(owner, "preview"); assertTrue(owner.text().contains("先 create 或 open"));
    }

    @Test void structureCommandsRoundTripThroughStoreAndFreshController() throws Exception {
        command(owner, "create", ID.value());
        command(owner, "add", "left", "genesis:frame", "1", "0", "0", "core");
        command(owner, "add", "right", "genesis:frame", "-1", "0", "0", "core");
        command(owner, "connect", "left", "right");
        command(owner, "disconnect", "core", "right");
        command(owner, "move", "right", "-2", "0", "0");
        command(owner, "rotate", "right", "3");
        command(owner, "version", "1.2.3");
        command(owner, "save"); assertTrue(owner.text().contains("已原子保存"));
        Blueprint saved = saved();
        assertEquals("1.2.3", saved.metadata().version());
        var right = saved.components().stream().filter(c -> c.id().equals("right")).findFirst().orElseThrow();
        assertEquals(-2, right.x()); assertEquals(3, right.rotation()); assertEquals(2, saved.connections().size());
        controller.close(); controller = new BlueprintController(environment.plugin, new BlueprintStore(directory, new DesignCodec()));
        command(owner, "open", ID.value()); command(owner, "preview");
        assertTrue(owner.text().contains("-2,0,0")); assertTrue(owner.text().contains("rotation=3"));
    }

    @Test void dirtyCloseRefusesUntilUndoReturnsToSavedStructure() throws Exception {
        command(owner, "create", ID.value()); Blueprint original = saved();
        command(owner, "add", "beam", "genesis:frame", "1", "0", "0", "core");
        command(owner, "close"); assertTrue(owner.text().contains("有未保存修改"));
        command(owner, "preview"); assertTrue(owner.text().contains("beam"));
        command(owner, "undo"); command(owner, "close"); assertTrue(owner.text().contains("已关闭"));
        command(owner, "open", ID.value()); command(owner, "preview"); assertFalse(owner.text().contains("beam"));
        assertEquals(original, saved());
    }

    @Test void removeUndoAndExplicitDiscardPreservePersistedVersion() throws Exception {
        command(owner, "create", ID.value()); command(owner, "add", "beam", "genesis:frame", "1", "0", "0", "core");
        command(owner, "save"); Blueprint original = saved();
        command(owner, "remove", "beam"); command(owner, "preview"); assertFalse(owner.text().contains("beam"));
        command(owner, "undo"); command(owner, "preview"); assertTrue(owner.text().contains("beam"));
        command(owner, "move", "beam", "2", "0", "0"); command(owner, "close", "discard");
        command(owner, "open", ID.value()); command(owner, "preview"); assertTrue(owner.text().contains("1,0,0"));
        assertEquals(original, saved());
    }

    @Test void malformedCommandsLeaveSavedAndDraftStateUnchanged() throws Exception {
        command(owner, "create", ID.value()); Blueprint original = saved();
        for (var args : List.of(new String[]{"add", "beam"}, new String[]{"move", "core", "bad", "0", "0"},
                new String[]{"rotate", "core", "4"}, new String[]{"access", "public", "maybe"},
                new String[]{"access", "editor", "not-a-uuid"}, new String[]{"version", "invalid"},
                new String[]{"preview", "0"}, new String[]{"list", "not-a-uuid"})) {
            owner.clear(); handle(controller, owner, args); assertTrue(owner.text().contains("操作未完成"), owner.text());
        }
        command(owner, "close"); assertTrue(owner.text().contains("已关闭")); assertEquals(original, saved());
    }

    @Test void privateAndPublicReadOnlyCommandsCannotGrantEditingOrCloning() throws Exception {
        command(owner, "create", ID.value());
        command(editor, "list", owner.id.toString()); assertFalse(editor.text().contains(ID.value()));
        command(editor, "open", ID.value(), owner.id.toString()); assertTrue(editor.text().contains("private"));
        command(owner, "access", "public", "on"); command(owner, "save"); Blueprint original = saved();
        command(editor, "open", ID.value(), owner.id.toString()); assertTrue(editor.text().contains("只读"));
        for (var args : List.of(new String[]{"add", "beam", "genesis:frame", "1", "0", "0", "core"},
                new String[]{"save"}, new String[]{"access", "clone", "on"}, new String[]{"version", "2.0.0"})) {
            editor.clear(); handle(controller, editor, args); assertTrue(editor.text().contains("操作未完成"));
        }
        command(editor, "close"); command(editor, "clone", owner.id.toString(), ID.value(), "player:copy");
        assertTrue(editor.text().contains("not allowed cloning")); assertTrue(store.list(editor.id).isEmpty()); assertEquals(original, saved());
    }

    @Test void collaboratorCanSaveStructureButCannotChangeAuthorMetadata() throws Exception {
        command(owner, "create", ID.value()); command(owner, "access", "editor", editor.id.toString()); command(owner, "save");
        Blueprint original = saved(); command(editor, "open", ID.value(), owner.id.toString());
        command(editor, "access", "public", "on"); assertTrue(editor.text().contains("仅原作者"));
        command(editor, "version", "2.0.0"); assertTrue(editor.text().contains("仅原作者"));
        command(editor, "add", "beam", "genesis:frame", "1", "0", "0", "core"); command(editor, "save");
        Blueprint changed = saved(); assertEquals(2, changed.components().size());
        assertEquals(original.metadata().permissions(), changed.metadata().permissions());
        assertEquals(original.metadata().version(), changed.metadata().version()); assertEquals(owner.id, changed.metadata().author());
    }

    @Test void persistedRevocationRejectsOldEditorSaveAndRetainsDraft() throws Exception {
        command(owner, "create", ID.value()); command(owner, "access", "editor", editor.id.toString()); command(owner, "save");
        command(editor, "open", ID.value(), owner.id.toString()); command(editor, "add", "beam", "genesis:frame", "1", "0", "0", "core");
        command(owner, "access", "revoke", editor.id.toString()); command(owner, "save"); Blueprint revoked = saved();
        command(editor, "save"); assertTrue(editor.text().contains("操作未完成")); assertEquals(revoked, saved());
        command(editor, "close"); assertTrue(editor.text().contains("有未保存修改"));
        command(editor, "close", "discard"); command(editor, "open", ID.value(), owner.id.toString());
        assertTrue(editor.text().contains("private"));
    }

    @Test void permittedCloneUsesNewPrivateIdentityAndExactSavedProvenance() throws Exception {
        command(owner, "create", ID.value()); command(owner, "access", "public", "on");
        command(owner, "access", "clone", "on"); command(owner, "version", "1.1.0"); command(owner, "save");
        Blueprint source = saved(); command(editor, "clone", owner.id.toString(), ID.value(), "player:copy");
        Blueprint copy = store.load(editor.id, new DesignId("player:copy")).orElseThrow();
        assertEquals(source.components(), copy.components()); assertEquals(editor.id, copy.metadata().author());
        assertFalse(copy.metadata().permissions().publicRead()); assertFalse(copy.metadata().permissions().allowClone());
        assertEquals("clone:" + owner.id + ":" + ID.value() + "@1.1.0#" + source.metadata().hash(), copy.metadata().source());
        command(editor, "close"); command(editor, "clone", owner.id.toString(), ID.value(), "player:copy");
        assertTrue(editor.text().contains("操作未完成")); assertEquals(copy, store.load(editor.id, copy.metadata().id()).orElseThrow());
        command(editor, "open", "player:copy"); assertTrue(editor.text().contains("已打开"));
    }

    @Test void failedInitialSaveDoesNotOccupyTheWorkspaceAndCanRetry() throws Exception {
        var fail = new AtomicBoolean(true); failingWriter(fail);
        command(owner, "create", ID.value()); assertTrue(owner.text().contains("存档未能读写")); assertTrue(store.list(owner.id).isEmpty());
        fail.set(false); command(owner, "create", ID.value()); assertTrue(owner.text().contains("已创建并打开")); assertEquals(1, saved().components().size());
    }

    @Test void failedSavePreservesOriginalAndEditedDraftUntilRetry() throws Exception {
        var fail = new AtomicBoolean(false); failingWriter(fail); command(owner, "create", ID.value()); Blueprint original = saved();
        command(owner, "add", "beam", "genesis:frame", "1", "0", "0", "core"); fail.set(true);
        command(owner, "save"); assertTrue(owner.text().contains("存档未能读写")); assertEquals(original, saved());
        command(owner, "preview"); assertTrue(owner.text().contains("beam")); command(owner, "close"); assertTrue(owner.text().contains("有未保存修改"));
        fail.set(false); command(owner, "save"); assertEquals(2, saved().components().size());
        command(owner, "undo"); assertTrue(owner.text().contains("没有可撤销"));
    }

    @Test void competingCommandSessionsCannotOverwriteACommittedEdit() throws Exception {
        command(owner, "create", ID.value());
        var second = new BlueprintController(environment.plugin, new BlueprintStore(directory, new DesignCodec()));
        handle(second, owner, new String[]{"open", ID.value()});
        command(owner, "add", "first", "genesis:frame", "1", "0", "0", "core"); command(owner, "save"); Blueprint committed = saved();
        handle(second, owner, new String[]{"add", "second", "genesis:frame", "-1", "0", "0", "core"});
        owner.clear(); handle(second, owner, new String[]{"save"}); assertTrue(owner.text().contains("操作未完成"));
        assertEquals(committed, saved()); owner.clear(); handle(second, owner, new String[]{"preview"}); assertTrue(owner.text().contains("second")); second.close();
    }

    @Test void disconnectAndServiceCloseDiscardUncommittedChanges() throws Exception {
        command(owner, "create", ID.value()); Blueprint original = saved();
        command(owner, "add", "beam", "genesis:frame", "1", "0", "0", "core");
        controller.onQuit(new PlayerQuitEvent(owner.player, Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED));
        command(owner, "preview"); assertTrue(owner.text().contains("先 create 或 open"));
        command(owner, "open", ID.value()); command(owner, "preview"); assertFalse(owner.text().contains("beam"));
        controller.close(); command(owner, "create", "player:after_close"); assertTrue(owner.messages.isEmpty());
        assertEquals(List.of(original), store.list(owner.id));
    }

    @Test void previewPaginatesThirteenComponentsAndRejectsInvalidPage() throws Exception {
        command(owner, "create", ID.value());
        for (int index = 1; index <= 12; index++) command(owner, "add", String.format("p%02d", index), "genesis:frame", Integer.toString(index), "0", "0", "core");
        command(owner, "preview", "1"); assertTrue(owner.text().contains("结构坐标页 1/2")); assertFalse(owner.text().contains("p12 ·"));
        command(owner, "preview", "2"); assertTrue(owner.text().contains("p12 ·")); assertFalse(owner.text().contains("p11 ·"));
        command(owner, "preview", "3"); assertEquals(1, owner.messages.size()); assertTrue(owner.text().contains("页码范围"));
        command(owner, "save"); assertEquals(13, saved().components().size());
    }


    @Test void disabledPluginCannotCreateEditorDocuments() throws Exception {
        environment.enabled = false; command(owner, "create", ID.value());
        assertTrue(store.list(owner.id).isEmpty()); assertTrue(owner.messages.isEmpty());
    }

    @Test void offlinePlayerCannotCreateEditorDocuments() throws Exception {
        owner.online = false; command(owner, "create", ID.value());
        assertTrue(store.list(owner.id).isEmpty());
    }

    @Test void replacedPlayerObjectCannotStartEditorCommand() throws Exception {
        var original = owner.player; owner.player = owner.newPlayer();
        environment.onRegion(owner, () -> controller.handle(original, new String[]{"create", ID.value()}));
        assertTrue(store.list(owner.id).isEmpty());
    }

    @Test void wrongRegionFailsBeforeMutablePlayerAccess() throws Exception {
        assertDoesNotThrow(() -> controller.handle(owner.player, new String[]{"create", ID.value()}));
        assertTrue(store.list(owner.id).isEmpty());
    }

    @Test void permissionLookupFailureCannotEscapeOrWriteDocument() throws Exception {
        owner.failPermission = true;
        assertDoesNotThrow(() -> command(owner, "create", ID.value()));
        assertTrue(store.list(owner.id).isEmpty());
    }

    @Test void permissionLossStopsMultiLineEditorResponse() throws Exception {
        command(owner, "create", ID.value()); owner.onSend = () -> owner.allowed = false;
        command(owner, "preview"); assertEquals(1, owner.messages.size());
    }

    @Test void ioFailureIsLoggedWithoutDisclosingPathAndRetryKeepsEdits() throws Exception {
        var fail = new AtomicBoolean(false); failingWriter(fail); command(owner, "create", ID.value());
        var original = saved(); command(owner, "add", "beam", "genesis:frame", "1", "0", "0", "core"); fail.set(true);
        command(owner, "save"); var response = List.copyOf(owner.messages); assertEquals(original, saved());
        fail.set(false); command(owner, "save"); assertEquals(2, saved().components().size());
        assertTrue(response.stream().noneMatch(s -> s.contains("private-path") || s.contains(directory.toString())), response.toString());
        assertTrue(environment.logs.stream().anyMatch(r -> r.getThrown() instanceof IOException));
    }

    @Test void malformedEditorInputProducesBoundedPlainText() throws Exception {
        command(owner, "create", ID.value());
        command(owner, "move", "core", "§\n" + "x".repeat(1000), "0", "0");
        assertEquals(1, owner.messages.size()); EditorCommandPlayer.assertPlain(owner.messages);
    }

    @Test void responseFailureDoesNotEscapeAfterSuccessfulSave() throws Exception {
        command(owner, "create", ID.value()); command(owner, "add", "beam", "genesis:frame", "1", "0", "0", "core"); owner.failSend = true;
        assertDoesNotThrow(() -> command(owner, "save")); assertEquals(2, saved().components().size());
    }

    @Test void unexpectedWriterFailureIsContainedAndLogged() throws Exception {
        store = new BlueprintStore(directory, new DesignCodec(), (path, bytes) -> { throw new UnsupportedOperationException("private-path"); });
        controller = new BlueprintController(environment.plugin, store);
        assertDoesNotThrow(() -> command(owner, "create", ID.value()));
        assertTrue(store.list(owner.id).isEmpty());
        assertTrue(environment.logs.stream().anyMatch(r -> r.getThrown() instanceof UnsupportedOperationException));
        assertFalse(owner.text().contains("private-path"));
    }


    @Test void serverReplacementRejectsEditorCommand() throws Exception {
        environment.sameServer = false; command(owner, "create", ID.value());
        assertTrue(store.list(owner.id).isEmpty()); assertTrue(owner.messages.isEmpty());
    }

    @Test void playerReplacementDuringReplyStopsRemainingLines() throws Exception {
        owner.onSend = () -> owner.player = owner.newPlayer();
        command(owner); assertEquals(1, owner.messages.size());
    }

    @Test void firstDeliveryFailureStopsAllRemainingLinesWithoutRetry() throws Exception {
        owner.sendFailures = 1; assertDoesNotThrow(() -> command(owner)); assertTrue(owner.messages.isEmpty());
        command(owner); assertTrue(owner.messages.size() > 1);
    }

    @Test void permissionCallbackDisconnectRejectsBeforeStorage() throws Exception {
        owner.onPermission = () -> owner.online = false; command(owner, "create", ID.value());
        assertTrue(store.list(owner.id).isEmpty()); assertTrue(owner.messages.isEmpty());
    }

    @Test void closeDuringReplyStopsRemainingHelpLines() throws Exception {
        owner.onSend = controller::close; command(owner); assertEquals(1, owner.messages.size());
        command(owner, "create", ID.value()); assertTrue(owner.messages.isEmpty()); assertTrue(store.list(owner.id).isEmpty());
    }

    @Test void completedWriteRemainsSavedWhenPermissionIsRevokedBeforeReply() throws Exception {
        var revoke = new AtomicBoolean(false);
        store = new BlueprintStore(directory, new DesignCodec(), (path, bytes) -> {
            BlueprintStore.writeAtomic(path, bytes); if (revoke.get()) owner.allowed = false;
        });
        controller = new BlueprintController(environment.plugin, store); command(owner, "create", ID.value()); command(owner, "add", "beam", "genesis:frame", "1", "0", "0", "core");
        revoke.set(true); command(owner, "save"); assertEquals(2, saved().components().size()); assertTrue(owner.messages.isEmpty());
        revoke.set(false); owner.allowed = true; command(owner, "preview"); assertFalse(owner.messages.isEmpty());
    }

    @Test void successfulWriteRemainsSavedWhenOriginalPlayerIsReplaced() throws Exception {
        var replace = new AtomicBoolean(false);
        store = new BlueprintStore(directory, new DesignCodec(), (path, bytes) -> {
            BlueprintStore.writeAtomic(path, bytes); if (replace.get()) owner.player = owner.newPlayer();
        });
        controller = new BlueprintController(environment.plugin, store); command(owner, "create", ID.value()); command(owner, "add", "beam", "genesis:frame", "1", "0", "0", "core");
        replace.set(true); command(owner, "save"); assertEquals(2, saved().components().size()); assertTrue(owner.messages.isEmpty());
    }

    @Test void permissionDenialCannotEscapeWhenDeliveryAlsoFails() throws Exception {
        owner.allowed = false; owner.failSend = true;
        assertDoesNotThrow(() -> command(owner, "create", ID.value())); assertTrue(store.list(owner.id).isEmpty());
    }

    private Blueprint saved() throws Exception { return store.load(owner.id, ID).orElseThrow(); }
    private void command(EditorCommandPlayer actor, String... args) { actor.clear(); assertTrue(handle(controller, actor, args)); }
    private EditorCommandPlayer player(long id) { return environment.player(id, "stargenesis.blueprint"); }
    private boolean handle(BlueprintController target, EditorCommandPlayer actor, String[] args) {
        return environment.onRegion(actor, () -> target.handle(actor.player, args));
    }

    private void failingWriter(AtomicBoolean fail) throws IOException {
        store = new BlueprintStore(directory, new DesignCodec(), (path, bytes) -> {
            if (fail.get()) throw new IOException("injected save failure; private-path: " + path);
            BlueprintStore.writeAtomic(path, bytes);
        });
        controller = new BlueprintController(environment.plugin, store);
    }
}
