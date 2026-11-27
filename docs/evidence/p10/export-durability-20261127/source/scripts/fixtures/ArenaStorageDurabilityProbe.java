package dev.stargenesis.paper;

import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.sim.ArenaMatchWorld.Action;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/** Runs packaged room storage under external syscall faults without a Minecraft server. */
public final class ArenaStorageDurabilityProbe {
    private static final UUID HOST = new UUID(0, 1), MEMBER = new UUID(0, 2);
    private static final UUID ROOM = new UUID(0, 100), OTHER = new UUID(0, 101), NEW = new UUID(0, 102);

    public static void main(String[] args) throws IOException {
        if (args.length != 4) throw new IllegalArgumentException("MODE OPERATION DATA_DIRECTORY EXPECT_UPDATED");
        String mode = args[0], operation = args[1];
        ArenaRoomStore store = new ArenaRoomStore(Path.of(args[2]));
        store.loadAll();
        switch (mode) {
            case "seed" -> { store.save(room(ROOM).checkpoint()); store.save(room(OTHER).checkpoint()); }
            case "run" -> apply(store, operation);
            case "retry" -> {
                IOException first = failure(() -> apply(store, operation));
                check(!(first instanceof ArenaRoomStore.CommitUncertainException), "Precommit error fenced storage");
                store.requireAvailable(); apply(store, operation);
            }
            case "read-retry" -> {
                IOException first = failure(store::loadAll);
                check(!(first instanceof ArenaRoomStore.CommitUncertainException), "Read barrier fenced storage");
                check(store.loadAll().equals(List.of(room(ROOM).checkpoint(), room(OTHER).checkpoint())), "Read retry changed state");
            }
            case "fence" -> {
                IOException first = failure(() -> apply(store, operation));
                check(first instanceof ArenaRoomStore.CommitUncertainException, "Missing uncertain commit error");
                String message = ArenaRoomStore.failureMessage(first);
                check(message.contains("已暂停") && message.contains("结果待确认") && !message.contains("旧状态仍有效"),
                        "Misleading uncertainty feedback");
                for (Operation action : List.<Operation>of(store::requireAvailable, store::loadAll,
                        () -> store.save(room(ROOM).checkpoint()), () -> store.save(room(NEW).checkpoint()),
                        () -> store.delete(ROOM), () -> store.delete(OTHER), () -> store.delete(NEW)))
                    check(failure(action) == first, "Store bypassed pause");
            }
            case "restart" -> {
                boolean updated = Boolean.parseBoolean(args[3]);
                List<ArenaRoom.Data> saved = store.loadAll();
                check(saved.contains(room(OTHER).checkpoint()), "Unrelated room changed");
                check(saved.size() == (updated && operation.equals("create") ? 3
                        : updated && operation.equals("delete") ? 1 : 2), "Wrong recovered room count");
                if (updated && operation.equals("delete"))
                    check(saved.stream().noneMatch(value -> value.id().equals(ROOM)), "Deleted room resurrected");
                else {
                    ArenaRoom expected = room(ROOM);
                    if (updated && operation.equals("save")) start(expected);
                    if (updated && operation.equals("roster")) expected.leave(MEMBER);
                    ArenaRoom.Data actual = saved.stream().filter(value -> value.id().equals(ROOM)).findFirst().orElseThrow();
                    check(actual.equals(expected.checkpoint()), "Wrong recovered room");
                    ArenaRoom restored = ArenaRoom.restore(actual, rules(), 100);
                    check(restored.snapshot().equals(expected.snapshot()), "State hash or score mismatch");
                    if (updated && operation.equals("save"))
                        check(!restored.submit(HOST, 0, Action.WAIT, 101), "Repeated pending input advanced revision");
                }
                if (updated && operation.equals("create")) check(saved.contains(room(NEW).checkpoint()), "Lost new room");
            }
            default -> throw new IllegalArgumentException("Unknown mode");
        }
        System.out.println("PASS " + mode + " " + operation);
    }

    private static void apply(ArenaRoomStore store, String operation) throws IOException {
        ArenaRoom room = room(ROOM);
        switch (operation) {
            case "save" -> { start(room); store.save(room.checkpoint()); }
            case "create" -> store.save(room(NEW).checkpoint());
            case "roster" -> { room.leave(MEMBER); store.save(room.checkpoint()); }
            case "delete" -> store.delete(ROOM);
            case "read" -> store.loadAll();
            default -> throw new IllegalArgumentException("Unknown operation");
        }
    }

    private static void start(ArenaRoom room) { room.start(HOST, 1); room.submit(HOST, 0, Action.WAIT, 2); }

    private static ArenaRoom room(UUID id) throws IOException {
        ArenaRoom room = new ArenaRoom(id, HOST, rules());
        room.join(HOST, "red:1"); room.join(MEMBER, "red:2");
        room.join(new UUID(0, 3), "blue:1"); room.join(new UUID(0, 4), "blue:2");
        return room;
    }

    private static ArenaRuleset rules() throws IOException {
        try (var input = ArenaStorageDurabilityProbe.class.getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            if (input == null) throw new IOException("Bundled arena missing");
            return (ArenaRuleset) new DesignCodec().load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static IOException failure(Operation action) throws IOException {
        try { action.run(); }
        catch (IOException expected) { return expected; }
        throw new AssertionError("Expected I/O failure");
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    @FunctionalInterface private interface Operation { void run() throws IOException; }
}
