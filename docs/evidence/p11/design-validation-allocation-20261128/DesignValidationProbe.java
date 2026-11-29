import dev.stargenesis.api.design.*;
import dev.stargenesis.design.Program;
import dev.stargenesis.internal.jackson.databind.ObjectMapper;

import java.nio.file.*;
import java.util.*;

/** Compares public model acceptance and diagnostics across packaged plugin versions. */
public final class DesignValidationProbe {
    public static void main(String[] args) throws Exception {
        var json = new ObjectMapper();
        var cases = json.readTree(Files.readString(Path.of(args[0])));
        var results = new TreeMap<String, Object>();
        var owner = new UUID(0, 1);
        var id = new DesignId("probe:validation");
        var permissions = new DesignPermissions(false, false, Set.of());
        for (var test : cases) {
            String name = test.path("name").asText(), validator = test.path("validator").asText();
            String value = test.path("value").isNull() ? null : test.path("value").textValue();
            var outcome = new TreeMap<String, Object>();
            try {
                switch (validator) {
                    case "id" -> {
                        if (!Objects.equals(value, new DesignId(value).value())) throw new AssertionError(name);
                    }
                    case "version" -> DesignMetadata.requireVersion(value);
                    case "metadata-hash" -> new DesignMetadata(id, 1, "1.0.0", owner, "probe", List.of(), value, permissions);
                    case "dependency-hash" -> new DesignDependency(id, "1.0.0", value);
                    case "token" -> {
                        var node = new Program.Node(value, Program.Operation.CONSTANT, Program.ValueType.NONE,
                                Program.ValueType.INTEGER, Map.of("value", "1"));
                        if (!Objects.equals(value, node.id())) throw new AssertionError(name);
                    }
                    default -> throw new AssertionError(validator);
                }
                outcome.put("accepted", true);
            } catch (IllegalArgumentException | NullPointerException expected) {
                outcome.put("accepted", false);
                outcome.put("exception", expected.getClass().getName());
                outcome.put("message", expected.getMessage());
            }
            if (!Objects.equals(outcome.get("accepted"), test.path("accepted").asBoolean()))
                throw new AssertionError(name + ": " + outcome);
            if (results.put(name, outcome) != null) throw new AssertionError("Duplicate case: " + name);
        }
        Files.writeString(Path.of(args[1]), json.writeValueAsString(results), StandardOpenOption.CREATE_NEW);
        System.out.println("Verified " + results.size() + " model cases");
    }
}
