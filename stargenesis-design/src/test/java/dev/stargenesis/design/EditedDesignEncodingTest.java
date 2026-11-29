package dev.stargenesis.design;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.stargenesis.api.design.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class EditedDesignEncodingTest {
    private final DesignCodec codec = new DesignCodec();
    private final ObjectMapper json = new ObjectMapper();
    private static final UUID EDITOR = new UUID(0, 701);
    private static final UUID STRANGER = new UUID(0, 702);

    @ParameterizedTest
    @ValueSource(strings = {"blueprint", "program", "protocol", "contract", "arena_ruleset", "arena_ruleset-v2"})
    void editingSealsFreshTreeAndPreservesEveryOriginalField(String fixture) throws Exception {
        DesignDocument original = example(fixture);
        for (String suppliedHash : new String[] {"", "f".repeat(64), original.metadata().hash()}) {
            DesignMetadata metadata = original.metadata();
            DesignDocument edited = metadata(original, new DesignMetadata(metadata.id(), metadata.schemaVersion(),
                    metadata.version(), metadata.author(), "source-界-🚀-\"-\\-\n-\u0000", metadata.dependencies(), suppliedHash,
                    new DesignPermissions(false, false, Set.of(EDITOR))));
            // Independently assemble the unsigned interchange, keeping the schema-1 arena shape.
            ObjectNode expected = json.valueToTree(edited);
            if (fixture.equals("arena_ruleset")) expected.remove(java.util.List.of("layout", "victory"));
            expected.put("kind", edited.kind().name());
            ((ObjectNode) expected.path("metadata")).put("hash", "");
            String sealed = codec.seal(expected.toString());
            String before = json.writeValueAsString(edited);
            assertEquals(sealed, codec.writeEdited(edited, metadata.author()));
            assertEquals(sealed, codec.writeEdited(edited, EDITOR));
            assertEquals(before, json.writeValueAsString(edited));
            assertEquals(suppliedHash, edited.metadata().hash());
            assertEquals(sealed, codec.write(codec.load(sealed)));
            assertThrows(SecurityException.class, () -> codec.writeEdited(edited, STRANGER));
            assertThrows(DesignValidationException.class, () -> codec.write(edited), "An edit must not silently modify the original hash");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"blueprint", "program", "protocol", "contract", "arena_ruleset", "arena_ruleset-v2"})
    void authorizationStillPrecedesUnicodeRejectionAndFailedEncodingDoesNotMutateInput(String fixture) throws Exception {
        DesignDocument original = example(fixture);
        for (String invalid : new String[] {"x\ud800", "x\udfff", "x\ud800z\udc00", "x\udc00\ud800"}) {
            DesignMetadata metadata = original.metadata();
            DesignDocument edited = metadata(original, new DesignMetadata(metadata.id(), metadata.schemaVersion(),
                    metadata.version(), metadata.author(), invalid, metadata.dependencies(), metadata.hash(), metadata.permissions()));
            String before = json.writeValueAsString(edited);
            assertEquals("Unpaired Unicode surrogate", assertThrows(DesignValidationException.class,
                    () -> codec.writeEdited(edited, metadata.author())).getMessage());
            assertThrows(SecurityException.class, () -> codec.writeEdited(edited, STRANGER));
            assertEquals(before, json.writeValueAsString(edited));
        }
    }

    @Test
    void unregisteredDesignIsRejectedBeforeItsPropertiesCanBeSerialized() throws Exception {
        DesignMetadata metadata = example("blueprint").metadata();
        DesignDocument custom = new DesignDocument() {
            @Override public DesignMetadata metadata() { return metadata; }
            @Override public DesignKind kind() { throw new AssertionError("Unregistered kind accessed"); }
            public String getExecutable() { throw new AssertionError("Unregistered bean serialized"); }
        };
        assertEquals("Unregistered design class", assertThrows(DesignValidationException.class,
                () -> codec.writeEdited(custom, metadata.author())).getMessage());
        assertEquals("Unregistered design class", assertThrows(DesignValidationException.class,
                () -> codec.write(custom)).getMessage());
        assertThrows(SecurityException.class, () -> codec.writeEdited(custom, STRANGER));
    }

    private DesignDocument example(String name) throws IOException {
        try (var input = getClass().getResourceAsStream("/examples/" + name + ".json")) {
            assertNotNull(input);
            return codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static DesignDocument metadata(DesignDocument document, DesignMetadata metadata) {
        return switch (document) {
            case Blueprint value -> new Blueprint(metadata, value.components(), value.connections());
            case Program value -> new Program(metadata, value.nodes(), value.edges(), value.maxInstructionsPerStep());
            case Protocol value -> new Protocol(metadata, value.fields(), value.maxPayloadBytes());
            case Contract value -> new Contract(metadata, value.protocol(), value.timeoutSteps(), value.maxUnits());
            case ArenaRuleset value -> new ArenaRuleset(metadata, value.width(), value.height(), value.durationSteps(),
                    value.unitBudget(), value.layout(), value.victory());
            default -> throw new AssertionError(document.kind());
        };
    }
}
