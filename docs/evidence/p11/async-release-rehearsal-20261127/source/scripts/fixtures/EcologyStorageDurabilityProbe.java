package dev.stargenesis.paper;

import dev.stargenesis.sim.EcologyWorld;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/** Exercises packaged shared ecology persistence with externally injected Linux syscall failures. */
public final class EcologyStorageDurabilityProbe {
    private static final UUID OWNER = new UUID(0, 1), MEMBER = new UUID(0, 2);
    private static final UUID GROUP = new UUID(0, 100), OTHER = new UUID(0, 101), NEW = new UUID(0, 102);

    public static void main(String[] args) throws IOException {
        if (args.length != 4) throw new IllegalArgumentException("MODE OPERATION DATA_DIRECTORY EXPECT_UPDATED");
        String mode = args[0], operation = args[1];
        EcologyGroupStore store = new EcologyGroupStore(Path.of(args[2]));
        SharedEcologyCommands commands = new SharedEcologyCommands(store);
        switch (mode) {
            case "seed" -> { store.save(group(GROUP)); store.save(group(OTHER)); }
            case "run" -> apply(store, operation);
            case "retry" -> {
                IOException first = failure(() -> apply(store, operation));
                check(!(first instanceof EcologyGroupStore.CommitUncertainException), "Precommit error fenced storage");
                store.requireAvailable(); apply(store, operation);
            }
            case "read-retry" -> {
                IOException first = failure(store::loadAll);
                check(!(first instanceof EcologyGroupStore.CommitUncertainException), "Read barrier fenced storage");
                check(store.loadAll().equals(List.of(group(GROUP), group(OTHER))), "Read retry changed state");
            }
            case "fence" -> {
                IOException first = failure(() -> apply(store, operation));
                check(first instanceof EcologyGroupStore.CommitUncertainException, "Missing uncertain commit error");
                String message = EcologyGroupStore.failureMessage(first);
                check(message.contains("已暂停") && message.contains("结果待确认") && !message.contains("旧状态仍有效"),
                        "Misleading uncertainty feedback");
                for (Action action : List.<Action>of(store::requireAvailable, store::loadAll,
                        () -> store.load(GROUP), () -> store.load(OTHER),
                        () -> store.save(group(GROUP)), () -> store.save(group(NEW)),
                        () -> store.delete(GROUP), () -> store.delete(OTHER),
                        () -> commands.groupsFor(OWNER), () -> commands.execute(OWNER, new String[] {"list"}),
                        () -> commands.execute(OWNER, new String[] {"step", OTHER.toString(), "0"})))
                    check(failure(action) == first, "Store or cached command bypassed pause");
            }
            case "restart" -> {
                boolean updated = Boolean.parseBoolean(args[3]);
                check(store.load(OTHER).orElseThrow().equals(group(OTHER)), "Unrelated group changed");
                check(store.loadAll().size() == (updated && operation.equals("create") ? 3
                        : updated && operation.equals("delete") ? 1 : 2), "Wrong recovered group count");
                if (updated && operation.equals("delete")) check(store.load(GROUP).isEmpty(), "Deleted group resurrected");
                else {
                    EcologyGroupRecord expected = group(GROUP);
                    if (updated && operation.equals("save")) expected = advanced(expected);
                    if (updated && operation.equals("roster")) expected = expected.removeMember(OWNER, MEMBER);
                    check(store.load(GROUP).orElseThrow().equals(expected), "Wrong recovered group");
                }
                if (updated && operation.equals("create")) check(store.load(NEW).orElseThrow().equals(group(NEW)), "Lost new group");
                if (updated && operation.equals("save")) {
                    try { commands.execute(OWNER, new String[] {"step", GROUP.toString(), "0"}); }
                    catch (IllegalArgumentException expected) { System.out.println("PASS " + mode + " " + operation); return; }
                    throw new AssertionError("Stale tick replayed");
                }
                if (updated && operation.equals("roster"))
                    check(commands.groupsFor(MEMBER).stream().noneMatch(g -> g.id().equals(GROUP)), "Revoked access survived restart");
            }
            default -> throw new IllegalArgumentException("Unknown mode");
        }
        System.out.println("PASS " + mode + " " + operation);
    }

    private static void apply(EcologyGroupStore store, String operation) throws IOException {
        switch (operation) {
            case "save" -> store.save(advanced(group(GROUP)));
            case "create" -> store.save(group(NEW));
            case "roster" -> store.save(group(GROUP).removeMember(OWNER, MEMBER));
            case "delete" -> store.delete(GROUP);
            case "read" -> store.loadAll();
            default -> throw new IllegalArgumentException("Unknown operation");
        }
    }

    private static EcologyGroupRecord group(UUID id) {
        try (var world = new EcologyWorld(EcologySession.sharedSettings(id))) {
            return new EcologyGroupRecord(id, OWNER, List.of(OWNER, MEMBER), world.checkpoint());
        }
    }

    private static EcologyGroupRecord advanced(EcologyGroupRecord group) {
        try (var world = EcologyWorld.restore(group.checkpoint())) {
            world.step(); return group.withCheckpoint(world.checkpoint());
        }
    }

    private static IOException failure(Action action) {
        try { action.run(); }
        catch (IOException expected) { return expected; }
        throw new AssertionError("Expected I/O failure");
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    @FunctionalInterface private interface Action { void run() throws IOException; }
}
