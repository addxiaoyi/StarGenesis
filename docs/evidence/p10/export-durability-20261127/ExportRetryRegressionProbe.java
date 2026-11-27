package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.UUID;

public final class ExportRetryRegressionProbe {
    public static void main(String[] args) throws IOException {
        String json;
        try (var resource = ExportRetryRegressionProbe.class.getResourceAsStream("/examples/program.json")) {
            json = new dev.stargenesis.design.DesignCodec().write(new dev.stargenesis.design.DesignCodec()
                    .load(new String(resource.readAllBytes(), StandardCharsets.UTF_8)));
        }
        var store = new DesignExportStore(Path.of(args[1]));
        var owner = new UUID(0, 1);
        if (args[0].equals("normal")) { store.write(owner, json); return; }
        try { store.write(owner, json); throw new AssertionError("Expected directory sync failure"); }
        catch (IOException expected) { System.out.println("First export reported I/O failure"); }
        try {
            store.write(owner, json);
            throw new AssertionError("Retry reported success after an uncertain export commit");
        } catch (IOException expected) { System.out.println("PASS retry withheld until restart"); }
    }
}
