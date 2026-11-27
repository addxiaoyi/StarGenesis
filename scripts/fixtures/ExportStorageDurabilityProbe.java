package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignKind;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/** Uses the packaged production export store under external Linux syscall faults. */
public final class ExportStorageDurabilityProbe {
    private static final UUID OWNER = new UUID(0, 1);

    public static void main(String[] args) throws IOException {
        if (args.length != 3) throw new IllegalArgumentException("MODE DATA_DIRECTORY EXPECT_EXISTING");
        String mode = args[0];
        Path data = Path.of(args[1]);
        var store = new DesignExportStore(data);
        String json = canonical(data, DesignKind.PROGRAM, 0);
        boolean expectedExisting = Boolean.parseBoolean(args[2]);
        switch (mode) {
            case "write", "recover" -> {
                var result = store.write(OWNER, json);
                check(result.existing() == expectedExisting, "Wrong existence result");
                check(Files.readString(data.resolve("design-exports").resolve(result.fileName())).equals(json), "Wrong export bytes");
            }
            case "retry" -> {
                IOException failure = failure(() -> store.write(OWNER, json));
                check(!(failure instanceof DesignExportStore.CommitUncertainException), "Precommit failure paused exports");
                check(store.write(OWNER, json).existing() == expectedExisting, "Wrong retry result");
            }
            case "fence" -> {
                IOException failure = failure(() -> store.write(OWNER, json));
                check(failure instanceof DesignExportStore.CommitUncertainException, "Missing export pause");
                check(failure(() -> store.write(OWNER, json)) == failure, "Exact reuse bypassed pause");
                for (var kind : List.of(DesignKind.BLUEPRINT, DesignKind.PROGRAM, DesignKind.ARENA_RULESET)) {
                    String changed = canonical(data, kind, 1);
                    check(failure(() -> store.write(OWNER, changed)) == failure, "Another kind bypassed pause");
                }
            }
            default -> throw new IllegalArgumentException("Unknown mode");
        }
        System.out.println("PASS " + mode);
    }

    private static String canonical(Path data, DesignKind kind, int version) throws IOException {
        try (var resource = ExportStorageDurabilityProbe.class.getResourceAsStream(
                "/examples/" + kind.name().toLowerCase(java.util.Locale.ROOT) + ".json")) {
            check(resource != null, "Missing packaged example");
            return new DesignExportService(new DesignExportStore(data)).prepare(OWNER, resource.readAllBytes(), kind,
                    DesignExportService.Request.parse("export:native", "1.0." + version, "private")).canonical();
        }
    }

    private static IOException failure(Action action) throws IOException {
        try { action.run(); }
        catch (IOException expected) { return expected; }
        throw new AssertionError("Expected I/O failure");
    }
    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
    @FunctionalInterface private interface Action { void run() throws IOException; }
}
