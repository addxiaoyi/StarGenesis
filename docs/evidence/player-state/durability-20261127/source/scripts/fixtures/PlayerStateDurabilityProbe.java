package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;

/** Exercises the packaged store with real syscalls; fault injection is external via strace. */
public final class PlayerStateDurabilityProbe {
    private static final UUID OWNER = new UUID(0, 1);

    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("MODE DATA_DIRECTORY VALUE");
        var store = new PlayerStateFileStore(Path.of(args[1]));
        int value = Integer.parseInt(args[2]);
        switch (args[0]) {
            case "write" -> store.save(OWNER, "program", fields(value));
            case "read" -> read(store, value);
            case "retry-write" -> {
                expectRetryable(() -> store.save(OWNER, "program", fields(value)));
                store.save(OWNER, "program", fields(value));
            }
            case "retry-read" -> {
                expectRetryable(() -> read(store, value));
                read(store, value);
            }
            case "fence" -> {
                expectUncertain(() -> store.save(OWNER, "program", fields(value)));
                expectUncertain(() -> store.save(OWNER, "program", fields(99)));
                expectUncertain(() -> store.load(OWNER, "program"));
                expectUncertain(() -> store.save(new UUID(0, 2), "laboratory", fields(99)));
                expectUncertain(() -> store.load(new UUID(0, 2), "laboratory"));
            }
            default -> throw new IllegalArgumentException("Unknown probe mode");
        }
        System.out.println("PASS " + args[0] + " " + value);
    }

    private static void read(PlayerStateFileStore store, int value) throws IOException {
        var actual = store.load(OWNER, "program").orElseThrow();
        var expected = fields(value);
        if (!actual.keySet().equals(expected.keySet())) throw new AssertionError("Incorrect recovered fields");
        expected.forEach((key, bytes) -> {
            if (!Arrays.equals(bytes, actual.get(key))) throw new AssertionError("Incorrect recovered " + key);
        });
    }

    private static void expectRetryable(Operation operation) throws IOException {
        try { operation.run(); }
        catch (PlayerStateFileStore.CommitUncertainException unexpected) {
            throw new AssertionError("Pre-commit or read-only failure must allow retry", unexpected);
        } catch (IOException expected) { return; }
        throw new AssertionError("The injected failure did not reach the store");
    }

    private static void expectUncertain(Operation operation) throws IOException {
        try { operation.run(); }
        catch (PlayerStateFileStore.CommitUncertainException expected) { return; }
        throw new AssertionError("An uncertain commit must fence subsequent reads and writes");
    }

    private static Map<String, byte[]> fields(int value) {
        return Map.of("draft", new byte[] {(byte) value}, "saved", new byte[] {(byte) (value + 10)});
    }

    @FunctionalInterface private interface Operation { void run() throws IOException; }
}
