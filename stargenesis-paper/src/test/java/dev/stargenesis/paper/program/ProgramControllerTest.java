package dev.stargenesis.paper.program;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.sim.SimulationBudget;
import dev.stargenesis.design.PrimitiveCatalog.Operation;
import dev.stargenesis.design.TypedProgramCodec;
import dev.stargenesis.design.TypedProgramDocument;
import dev.stargenesis.paper.runtime.EditorCommandPlayer;
import net.kyori.adventure.text.Component;
import org.bukkit.event.player.PlayerQuitEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class ProgramControllerTest {
    private static final DesignId ID = new DesignId("player:controller");
    @TempDir Path directory;
    private final EditorCommandPlayer.Environment environment = new EditorCommandPlayer.Environment();
    private final EditorCommandPlayer owner = player(1);
    private final EditorCommandPlayer other = player(2);
    private ProgramStore store;
    private ProgramController controller;

    @BeforeEach void setup() throws Exception {
        store = new ProgramStore(directory, new TypedProgramCodec());
        controller = new ProgramController(environment.plugin, store, SimulationBudget.defaults());
    }

    @Test void deniedCommandsCannotCreateReadOrExecuteAProgram() throws Exception {
        owner.allowed = false;
        for (var args : List.of(new String[]{"create", ID.value()}, new String[]{"list"},
                new String[]{"show"}, new String[]{"run"}, new String[]{"simulate"}, new String[]{"save"})) {
            command(owner, args);
            assertEquals(1, owner.messages.size()); assertTrue(owner.text().contains("permission denied"));
        }
        assertTrue(store.list(owner.id).isEmpty());
        owner.allowed = true; command(owner, "status"); assertTrue(owner.text().contains("先 create 或 open"));
    }

    @Test void typedEditsPersistAndExecuteAfterOpeningAFreshController() throws Exception {
        ok(owner, "create", ID.value());
        ok(owner, "replace", "start", "constant_integer", "-", "value=7");
        ok(owner, "add", "sum", "ADD_INTEGER", "start,start", "-");
        ok(owner, "add", "bounded", "CLAMP_INTEGER", "sum", "max=10,min=0");
        ok(owner, "save");
        var saved = saved(); var instructions = saved.program().instructions();
        assertEquals(List.of("start", "sum", "bounded"), instructions.stream().map(i -> i.id()).toList());
        assertEquals(Operation.CONSTANT_INTEGER, instructions.getFirst().operation());
        assertEquals(List.of("start", "start"), instructions.get(1).inputs());
        assertEquals(Map.of("min", "0", "max", "10"), instructions.get(2).parameters());
        assertEquals(256, saved.program().maxInstructionsPerStep());
        controller.close(); controller = new ProgramController(environment.plugin, new ProgramStore(directory, new TypedProgramCodec()), SimulationBudget.defaults());
        ok(owner, "open", ID.value()); ok(owner, "show"); assertTrue(owner.text().contains("bounded"));
        ok(owner, "run"); assertTrue(owner.text().contains("调试器 COMPLETE · 已执行=3"));
        assertTrue(owner.text().contains("IntegerValue[value=10]")); assertEquals(saved, saved());
    }

    @Test void personalProgramsAreNotListedOrOpenedForAnotherPlayer() throws Exception {
        ok(owner, "create", ID.value());
        ok(other, "list"); assertFalse(other.text().contains(ID.value()));
        command(other, "open", ID.value()); assertTrue(other.text().contains("找不到个人程序"));
        command(other, "open", ID.value(), owner.id.toString()); assertTrue(other.text().contains("参数数量"));
        ok(other, "create", ID.value());
        ok(other, "replace", "start", "CONSTANT_INTEGER", "-", "value=2"); ok(other, "save");
        assertEquals(Operation.WAIT, saved().program().instructions().getFirst().operation());
        assertEquals(Operation.CONSTANT_INTEGER, store.load(other.id, ID).orElseThrow().program().instructions().getFirst().operation());
    }

    @Test void malformedOrIllTypedEditsPreserveTheDraftAndUndoHistory() throws Exception {
        ok(owner, "create", ID.value());
        ok(owner, "replace", "start", "CONSTANT_INTEGER", "-", "value=7");
        ok(owner, "add", "sum", "ADD_INTEGER", "start,start", "-"); ok(owner, "save");
        var original = saved(); ok(owner, "show"); var before = List.copyOf(owner.messages);
        for (var args : List.of(new String[]{"add", "missing"},
                new String[]{"add", "bad", "UNKNOWN", "-", "-"},
                new String[]{"add", "bad", "CONSTANT_INTEGER", "-", "value=1,value=2"},
                new String[]{"add", "bad", "CONSTANT_INTEGER", "-", "value="},
                new String[]{"add", "bad", "CONSTANT_INTEGER", "-", "=1"},
                new String[]{"add", "bad", "CONSTANT_INTEGER", "-", "value"},
                new String[]{"add", "bad", "CONSTANT_INTEGER", "-", "value=1,"},
                new String[]{"add", "bad", "ADD_INTEGER", "start,missing", "-"},
                new String[]{"add", "bad", "ADD_INTEGER", "start,", "-"},
                new String[]{"add", "bad", "AND_BOOLEAN", "start,start", "-"},
                new String[]{"replace", "start", "CONSTANT_BOOLEAN", "-", "value=true"},
                new String[]{"remove", "start"}, new String[]{"remove", "missing"})) {
            command(owner, args); assertTrue(owner.text().contains("操作未完成"), owner.text());
            ok(owner, "show"); assertEquals(before, owner.messages);
        }
        ok(owner, "status"); assertTrue(owner.text().contains("undo=0 · 已保存"));
        assertEquals(original, saved());
    }

    @Test void dirtyCloseRequiresSaveUndoOrExplicitDiscard() throws Exception {
        ok(owner, "create", ID.value()); var original = saved();
        ok(owner, "add", "wait2", "WAIT", "-", "-");
        command(owner, "close"); assertTrue(owner.text().contains("有未保存修改"));
        ok(owner, "undo"); ok(owner, "close");
        ok(owner, "open", ID.value()); ok(owner, "replace", "start", "CONSTANT_INTEGER", "-", "value=7");
        ok(owner, "close", "discard"); ok(owner, "open", ID.value());
        ok(owner, "show"); assertTrue(owner.text().contains("WAIT")); assertEquals(original, saved());
    }

    @Test void breakpointStopsBeforeInstructionAndContinueExecutesItOnce() throws Exception {
        arithmetic(); ok(owner, "breakpoint", "sum", "on");
        ok(owner, "run"); assertTrue(owner.text().contains("BREAKPOINT · 已执行=2 · next=sum"));
        assertFalse(owner.text().contains("IntegerValue[value=3]"));
        ok(owner, "continue"); assertTrue(owner.text().contains("COMPLETE · 已执行=3"));
        assertEquals(1, owner.messages.stream().filter(line -> line.contains("sum · ADD_INTEGER")).count());
        assertTrue(owner.text().contains("IntegerValue[value=3]"));
        command(owner, "continue"); assertTrue(owner.text().contains("Only a yielded or breakpoint execution can resume"));
        ok(owner, "remove", "sum"); ok(owner, "status");
        assertTrue(owner.text().contains("断点 0")); assertFalse(owner.text().contains("调试器"));
        ok(owner, "undo"); ok(owner, "run"); assertTrue(owner.text().contains("COMPLETE · 已执行=3"));
    }

    @Test void stepAndContinueShareTheHostInstructionBudget() throws Exception {
        controller = new ProgramController(environment.plugin, store, new SimulationBudget(2, 1, 0, 20, 1, 0));
        arithmetic(); ok(owner, "save"); var original = saved();
        ok(owner, "step"); assertTrue(owner.text().contains("YIELDED · 已执行=1 · next=two"));
        ok(owner, "step"); assertTrue(owner.text().contains("YIELDED · 已执行=2 · next=sum"));
        ok(owner, "continue"); assertTrue(owner.text().contains("BUDGET_EXCEEDED · 已执行=2 · next=sum"));
        command(owner, "continue"); assertTrue(owner.text().contains("操作未完成"));
        ok(owner, "status"); assertTrue(owner.text().contains("调试器 BUDGET_EXCEEDED"));
        assertEquals(original, saved()); assertEquals(256, original.program().maxInstructionsPerStep());
    }

    @Test void allSensorTypesAndClockReachTheVirtualDebugger() throws Exception {
        ok(owner, "create", ID.value());
        ok(owner, "replace", "start", "SENSE_INTEGER", "-", "key=energy");
        ok(owner, "add", "flag", "SENSE_BOOLEAN", "-", "key=ready");
        ok(owner, "add", "position", "SENSE_VECTOR", "-", "key=target");
        ok(owner, "add", "resource", "SENSE_RESOURCE", "-", "key=item");
        ok(owner, "add", "signal", "READ_SIGNAL", "-", "channel=ready");
        ok(owner, "sensor", "energy", "integer", "-7"); ok(owner, "sensor", "ready", "boolean", "true");
        ok(owner, "sensor", "target", "vector", "-16,0,16"); ok(owner, "sensor", "item", "resource", "ore");
        ok(owner, "signal", "ready", "2147483647"); ok(owner, "context", "-42", "123");
        ok(owner, "status"); assertTrue(owner.text().contains("seed=-42 tick=123"));
        ok(owner, "run"); assertTrue(owner.text().contains("COMPLETE · 已执行=5"));
        for (String value : List.of("IntegerValue[value=-7]", "BooleanValue[value=true]",
                "VectorValue[x=-16, y=0, z=16]", "ResourceValue[id=ore]", "IntegerValue[value=2147483647]"))
            assertTrue(owner.text().contains(value), owner.text());
    }

    @Test void resourceAndSignalContextsStayIsolatedBetweenPlayers() throws Exception {
        for (var actor : List.of(owner, other)) {
            ok(actor, "create", ID.value()); ok(actor, "replace", "start", "SENSE_RESOURCE", "-", "key=item");
            ok(actor, "add", "available", "HAS_RESOURCE", "start", "-");
            ok(actor, "add", "signal", "READ_SIGNAL", "-", "channel=ready");
            ok(actor, "sensor", "item", "resource", "ore");
        }
        ok(owner, "resource", "ore", "1000000"); ok(owner, "signal", "ready", "-2147483648");
        ok(owner, "run"); assertTrue(owner.text().contains("BooleanValue[value=true]"));
        assertTrue(owner.text().contains("IntegerValue[value=-2147483648]"));
        ok(other, "run"); assertTrue(other.text().contains("BooleanValue[value=false]"));
        assertTrue(other.text().contains("IntegerValue[value=0]"));
        ok(owner, "resource", "ore", "0"); ok(owner, "continue"); assertTrue(owner.text().contains("BooleanValue[value=false]"));
    }

    @Test void invalidContextCommandsPreserveSuspendedExecutionAndValidChangesRestartIt() throws Exception {
        ok(owner, "create", ID.value()); ok(owner, "replace", "start", "SENSE_INTEGER", "-", "key=energy");
        ok(owner, "add", "wait2", "WAIT", "-", "-"); ok(owner, "sensor", "energy", "integer", "3");
        ok(owner, "step"); assertTrue(owner.text().contains("YIELDED · 已执行=1 · next=wait2"));
        ok(owner, "status"); var before = List.copyOf(owner.messages);
        for (var args : List.of(new String[]{"sensor", "energy", "boolean", "yes"},
                new String[]{"sensor", "energy", "vector", "1,2"}, new String[]{"sensor", "energy", "vector", "17,0,0"},
                new String[]{"sensor", "energy", "integer", "9223372036854775808"},
                new String[]{"sensor", "energy", "resource", "bad!"}, new String[]{"sensor", "bad!", "integer", "4"},
                new String[]{"context", "1", "-1"}, new String[]{"resource", "ore", "1000001"},
                new String[]{"resource", "ore", "-1"}, new String[]{"signal", "ready", "2147483648"},
                new String[]{"breakpoint", "unknown", "on"}, new String[]{"breakpoint", "start", "yes"})) {
            command(owner, args); assertTrue(owner.text().contains("操作未完成"), owner.text());
            ok(owner, "status"); assertEquals(before, owner.messages);
        }
        ok(owner, "sensor", "energy", "integer", "4"); ok(owner, "status"); assertFalse(owner.text().contains("调试器"));
        ok(owner, "continue"); assertTrue(owner.text().contains("COMPLETE · 已执行=2"));
        assertTrue(owner.text().contains("IntegerValue[value=4]"));
    }

    @Test void failedInitialWriteAllowsCreateToBeRetried() throws Exception {
        var fail = new AtomicBoolean(true); failingWriter(fail);
        command(owner, "create", ID.value()); assertTrue(owner.text().contains("存档未能读写"));
        assertTrue(store.list(owner.id).isEmpty());
        fail.set(false); ok(owner, "create", ID.value()); assertEquals(1, saved().program().instructions().size());
    }

    @Test void failedSavePreservesDraftDebuggerAndStoredProgramUntilRetry() throws Exception {
        var fail = new AtomicBoolean(false); failingWriter(fail);
        ok(owner, "create", ID.value()); var original = saved();
        ok(owner, "add", "wait2", "WAIT", "-", "-"); ok(owner, "step");
        ok(owner, "status"); var before = List.copyOf(owner.messages);
        fail.set(true); command(owner, "save"); assertTrue(owner.text().contains("存档未能读写"));
        assertEquals(original, saved()); ok(owner, "status"); assertEquals(before, owner.messages);
        command(owner, "close"); assertTrue(owner.text().contains("有未保存修改"));
        fail.set(false); ok(owner, "save"); assertEquals(2, saved().program().instructions().size());
        ok(owner, "status"); assertTrue(owner.text().contains("undo=0 · 已保存")); assertFalse(owner.text().contains("调试器"));
        command(owner, "undo"); assertTrue(owner.text().contains("没有可撤销"));
    }

    @Test void competingCommandSessionsCannotOverwriteNewerStoredInstructions() throws Exception {
        ok(owner, "create", ID.value());
        var second = new ProgramController(environment.plugin, new ProgramStore(directory, new TypedProgramCodec()), SimulationBudget.defaults());
        handle(second, owner, new String[]{"open", ID.value()});
        ok(owner, "replace", "start", "CONSTANT_INTEGER", "-", "value=1"); ok(owner, "save"); var committed = saved();
        handle(second, owner, new String[]{"replace", "start", "CONSTANT_INTEGER", "-", "value=2"});
        owner.clear(); handle(second, owner, new String[]{"save"}); assertTrue(owner.text().contains("操作未完成"));
        assertEquals(committed, saved()); owner.clear(); handle(second, owner, new String[]{"show"});
        assertTrue(owner.text().contains("value=2")); second.close();
    }

    @Test void playerQuitAndControllerCloseDiscardOnlyUnsavedState() throws Exception {
        ok(owner, "create", ID.value()); var original = saved();
        ok(owner, "add", "wait2", "WAIT", "-", "-"); ok(owner, "sensor", "energy", "integer", "3");
        controller.onQuit(new PlayerQuitEvent(owner.player, Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED));
        command(owner, "show"); assertTrue(owner.text().contains("先 create 或 open"));
        ok(owner, "open", ID.value()); ok(owner, "show"); assertFalse(owner.text().contains("wait2"));
        ok(owner, "status"); assertTrue(owner.text().contains("传感器 0"));
        controller.close(); command(owner, "create", "player:after_close"); assertTrue(owner.messages.isEmpty());
        assertEquals(List.of(original), store.list(owner.id));
    }

    @Test void instructionAndCatalogPagesHaveBoundedDistinctEntries() throws Exception {
        ok(owner, "create", ID.value());
        for (int index = 1; index <= 8; index++) ok(owner, "add", "wait" + index, "WAIT", "-", "-");
        ok(owner, "show", "1"); assertEquals(9, owner.messages.size()); assertTrue(owner.text().contains("1/2"));
        assertFalse(owner.text().contains("wait8"));
        ok(owner, "show", "2"); assertEquals(2, owner.messages.size()); assertTrue(owner.text().contains("wait8"));
        command(owner, "show", "3"); assertEquals(1, owner.messages.size()); assertTrue(owner.text().contains("页码范围"));
        ok(owner, "catalog", "1"); assertEquals(9, owner.messages.size()); assertTrue(owner.text().contains("CONSTANT_BOOLEAN"));
        assertFalse(owner.text().contains("RANDOM_INTEGER"));
        ok(owner, "catalog", "5"); assertTrue(owner.text().contains("RANDOM_INTEGER")); assertTrue(owner.messages.size() <= 9);
        command(owner, "catalog", "6"); assertEquals(1, owner.messages.size()); assertTrue(owner.text().contains("页码范围"));
    }

    @Test void boundedSandboxCommandsVerifyReplayWithoutChangingTheEditorOrStore() throws Exception {
        ok(owner, "create", ID.value()); var original = saved(); ok(owner, "status"); var before = List.copyOf(owner.messages);
        for (String ticks : List.of("1", "20")) {
            ok(owner, "simulate", "123", ticks);
            assertTrue(owner.text().contains("seed=123 · tick=" + ticks));
            assertTrue(owner.text().contains("replay=verified"), owner.text());
            ok(owner, "status"); assertEquals(before, owner.messages); assertEquals(original, saved());
        }
        for (var args : List.of(new String[]{"simulate", "123", "0"}, new String[]{"simulate", "123", "21"},
                new String[]{"simulate", "bad"}, new String[]{"simulate", "123", "1", "extra"})) {
            command(owner, args); assertEquals(1, owner.messages.size()); assertTrue(owner.text().contains("操作未完成"));
        }
        ok(owner, "status"); assertEquals(before, owner.messages); assertEquals(original, saved());
    }

    private void arithmetic() {
        ok(owner, "create", ID.value()); ok(owner, "replace", "start", "CONSTANT_INTEGER", "-", "value=1");
        ok(owner, "add", "two", "CONSTANT_INTEGER", "-", "value=2"); ok(owner, "add", "sum", "ADD_INTEGER", "start,two", "-");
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
        command(owner, "status"); assertEquals(1, owner.messages.size());
    }

    @Test void ioFailureIsLoggedWithoutDisclosingPathAndRetryKeepsEdits() throws Exception {
        var fail = new AtomicBoolean(false); failingWriter(fail); command(owner, "create", ID.value());
        var original = saved(); command(owner, "add", "wait2", "WAIT", "-", "-"); fail.set(true);
        command(owner, "save"); var response = List.copyOf(owner.messages); assertEquals(original, saved());
        fail.set(false); command(owner, "save"); assertEquals(2, saved().program().instructions().size());
        assertTrue(response.stream().noneMatch(s -> s.contains("private-path") || s.contains(directory.toString())), response.toString());
        assertTrue(environment.logs.stream().anyMatch(r -> r.getThrown() instanceof IOException));
    }

    @Test void malformedEditorInputProducesBoundedPlainText() throws Exception {
        command(owner, "create", ID.value());
        command(owner, "context", "§\n" + "x".repeat(1000), "0");
        assertEquals(1, owner.messages.size()); EditorCommandPlayer.assertPlain(owner.messages);
    }

    @Test void responseFailureDoesNotEscapeAfterSuccessfulSave() throws Exception {
        command(owner, "create", ID.value()); command(owner, "add", "wait2", "WAIT", "-", "-"); owner.failSend = true;
        assertDoesNotThrow(() -> command(owner, "save")); assertEquals(2, saved().program().instructions().size());
    }

    @Test void unexpectedWriterFailureIsContainedAndLogged() throws Exception {
        store = new ProgramStore(directory, new TypedProgramCodec(), (path, bytes) -> { throw new UnsupportedOperationException("private-path"); });
        controller = new ProgramController(environment.plugin, store, SimulationBudget.defaults());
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
        store = new ProgramStore(directory, new TypedProgramCodec(), (path, bytes) -> {
            ProgramStore.writeAtomic(path, bytes); if (revoke.get()) owner.allowed = false;
        });
        controller = new ProgramController(environment.plugin, store, SimulationBudget.defaults()); command(owner, "create", ID.value()); command(owner, "add", "wait2", "WAIT", "-", "-");
        revoke.set(true); command(owner, "save"); assertEquals(2, saved().program().instructions().size()); assertTrue(owner.messages.isEmpty());
        revoke.set(false); owner.allowed = true; command(owner, "status"); assertFalse(owner.messages.isEmpty());
    }

    @Test void successfulWriteRemainsSavedWhenOriginalPlayerIsReplaced() throws Exception {
        var replace = new AtomicBoolean(false);
        store = new ProgramStore(directory, new TypedProgramCodec(), (path, bytes) -> {
            ProgramStore.writeAtomic(path, bytes); if (replace.get()) owner.player = owner.newPlayer();
        });
        controller = new ProgramController(environment.plugin, store, SimulationBudget.defaults()); command(owner, "create", ID.value()); command(owner, "add", "wait2", "WAIT", "-", "-");
        replace.set(true); command(owner, "save"); assertEquals(2, saved().program().instructions().size()); assertTrue(owner.messages.isEmpty());
    }

    @Test void permissionDenialCannotEscapeWhenDeliveryAlsoFails() throws Exception {
        owner.allowed = false; owner.failSend = true;
        assertDoesNotThrow(() -> command(owner, "create", ID.value())); assertTrue(store.list(owner.id).isEmpty());
    }

    private TypedProgramDocument saved() throws Exception { return store.load(owner.id, ID).orElseThrow(); }
    private void command(EditorCommandPlayer actor, String... args) { actor.clear(); assertTrue(handle(controller, actor, args)); }
    private void ok(EditorCommandPlayer actor, String... args) { command(actor, args); assertFalse(actor.text().contains("操作未完成"), actor.text()); }
    private EditorCommandPlayer player(long id) { return environment.player(id, "stargenesis.program"); }
    private boolean handle(ProgramController target, EditorCommandPlayer actor, String[] args) {
        return environment.onRegion(actor, () -> target.handle(actor.player, args));
    }

    private void failingWriter(AtomicBoolean fail) throws IOException {
        store = new ProgramStore(directory, new TypedProgramCodec(), (path, bytes) -> {
            if (fail.get()) throw new IOException("injected save failure; private-path: " + path);
            ProgramStore.writeAtomic(path, bytes);
        });
        controller = new ProgramController(environment.plugin, store, SimulationBudget.defaults());
    }
}
