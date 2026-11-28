package dev.stargenesis.design;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class TypedProgramCodecTest {
    private final TypedProgramCodec codec = new TypedProgramCodec();
    private final ObjectMapper json = new ObjectMapper();
    private final UUID author = UUID.fromString("00000000-0000-0000-0000-000000000021");

    private ProgramIR program() {
        return new ProgramIR(List.of(
                new ProgramIR.Instruction("value", PrimitiveCatalog.Operation.CONSTANT_INTEGER, List.of(), Map.of("value", "3")),
                new ProgramIR.Instruction("wait", PrimitiveCatalog.Operation.WAIT, List.of(), Map.of())), 64);
    }

    @Test void typedProgramSealsLoadsAndRoundTripsWithStableHash() {
        String encoded = codec.seal(new dev.stargenesis.api.design.DesignId("player:typed"), author, program());
        TypedProgramDocument loaded = codec.load(encoded);

        assertEquals("player:typed", loaded.id().value());
        assertEquals(author, loaded.author());
        assertEquals(program(), loaded.program());
        assertEquals(encoded, codec.write(loaded));
    }

    @Test void typedProgramSchemaValidatesDocumentAndRejectsUnknownFields() throws Exception {
        String encoded = codec.seal(new dev.stargenesis.api.design.DesignId("player:typed"), author, program());
        var schemaJson = resource("/schemas/typed_program.schema.json");
        var schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(json.readTree(schemaJson));
        assertTrue(schema.validate(json.readTree(encoded)).isEmpty());

        ObjectNode malformed = (ObjectNode) json.readTree(encoded);
        malformed.put("executeCommand", "op someone");
        assertFalse(schema.validate(malformed).isEmpty());
        assertThrows(DesignValidationException.class, () -> codec.load(malformed.toString()));
    }

    @Test void hashTamperingDuplicateKeysAndUnsignedDocumentsAreRejected() throws Exception {
        String encoded = codec.seal(new dev.stargenesis.api.design.DesignId("player:typed"), author, program());
        ObjectNode tampered = (ObjectNode) json.readTree(encoded);
        ((ObjectNode) tampered.path("instructions").get(0).path("parameters")).put("value", "4");
        assertThrows(DesignValidationException.class, () -> codec.load(tampered.toString()));

        String duplicate = encoded.replace("\"hash\":", "\"hash\":\"" + "0".repeat(64) + "\",\"hash\":");
        assertThrows(DesignValidationException.class, () -> codec.load(duplicate));

        var unsigned = new TypedProgramDocument(new dev.stargenesis.api.design.DesignId("player:typed"), author,
                TypedProgramCodec.SCHEMA_VERSION, "", program());
        assertThrows(DesignValidationException.class, () -> codec.write(unsigned));
    }

    @Test void unknownSchemaVersionsAndInvalidDocumentIdentityFailClosed() {
        String encoded = codec.seal(new dev.stargenesis.api.design.DesignId("player:typed"), author, program());
        assertThrows(DesignValidationException.class, () -> codec.load(encoded.replace("\"schemaVersion\":1", "\"schemaVersion\":2")));
        assertThrows(IllegalArgumentException.class, () -> new TypedProgramDocument(
                new dev.stargenesis.api.design.DesignId("player:typed"), author, 2, "", program()));
    }

    @Test void originalV1CanonicalBytesAndHashRemainStable() {
        String golden = "{\"author\":\"00000000-0000-0000-0000-000000000021\",\"hash\":\"e378fdac6ce4de162266f3ffa7c88228c7ba12d32f3f325403c85ef3ac0392ae\",\"id\":\"player:typed\",\"instructions\":[{\"id\":\"value\",\"inputs\":[],\"operation\":\"CONSTANT_INTEGER\",\"parameters\":{\"value\":\"3\"}},{\"id\":\"wait\",\"inputs\":[],\"operation\":\"WAIT\",\"parameters\":{}}],\"kind\":\"TYPED_PROGRAM\",\"maxInstructionsPerStep\":64,\"schemaVersion\":1}";
        assertEquals(golden, codec.seal(new dev.stargenesis.api.design.DesignId("player:typed"), author, program()));
        assertEquals(golden, codec.write(codec.load(golden)));
        assertNull(codec.load(golden).origin());
    }

    @Test void v2RoundTripPreservesSourceAndDependencyDeclarationsWithSeparateSchema() throws Exception {
        String encoded = imported();
        var loaded = codec.load(encoded);
        assertEquals(2, loaded.schemaVersion()); assertEquals(origin(), loaded.origin());
        assertEquals(program(), loaded.program()); assertEquals(encoded, codec.write(loaded));
        assertEquals(loaded, codec.load(rehash((ObjectNode) json.readTree(encoded))));
        var factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
        var v2 = factory.getSchema(json.readTree(resource("/schemas/typed_program_v2.schema.json")));
        var v1 = factory.getSchema(json.readTree(resource("/schemas/typed_program.schema.json")));
        assertTrue(v2.validate(json.readTree(encoded)).isEmpty());
        assertFalse(v1.validate(json.readTree(encoded)).isEmpty());
        ObjectNode unknown = (ObjectNode) json.readTree(encoded);
        ((ObjectNode) unknown.get("origin")).put("trustedForever", true);
        assertFalse(v2.validate(unknown).isEmpty());
        assertThrows(DesignValidationException.class, () -> codec.load(rehash(unknown)));
    }

    @Test void originAndInstructionTamperingInvalidateTheSameEnvelopeHash() throws Exception {
        for (String field : List.of("publisherKeyId", "author", "id", "version", "hash", "compiler")) {
            ObjectNode value = (ObjectNode) json.readTree(imported());
            ((ObjectNode) value.get("origin")).put(field, "tampered");
            assertThrows(DesignValidationException.class, () -> codec.load(value.toString()), field);
        }
        ObjectNode dependencies = (ObjectNode) json.readTree(imported());
        ((ObjectNode) dependencies.path("origin").path("dependencies").get(0)).put("hash", "b".repeat(64));
        assertThrows(DesignValidationException.class, () -> codec.load(dependencies.toString()));
        ObjectNode instruction = (ObjectNode) json.readTree(imported());
        ((ObjectNode) instruction.path("instructions").get(0).path("parameters")).put("value", "8");
        assertThrows(DesignValidationException.class, () -> codec.load(instruction.toString()));
    }

    @Test void everyOriginFieldIsRequiredAndCannotBeNullEvenWithARecomputedHash() throws Exception {
        for (String field : List.of("publisherKeyId", "author", "id", "version", "hash", "compiler", "dependencies")) {
            for (boolean missing : List.of(false, true)) {
                ObjectNode value = (ObjectNode) json.readTree(imported()); var origin = (ObjectNode) value.get("origin");
                if (missing) origin.remove(field); else origin.putNull(field);
                assertThrows(DesignValidationException.class, () -> codec.load(rehash(value)), field);
            }
        }
    }

    @Test void invalidOriginScalarsAndDependencyFieldsFailEvenWithARecomputedHash() throws Exception {
        var invalid = Map.of("publisherKeyId", "../key", "author", "0-0-0-0-2", "id", "../source",
                "version", "01.0.0", "hash", "A".repeat(64), "compiler", "stargenesis:program-compiler-v2");
        for (var entry : invalid.entrySet()) {
            ObjectNode value = (ObjectNode) json.readTree(imported());
            ((ObjectNode) value.get("origin")).put(entry.getKey(), entry.getValue());
            assertThrows(DesignValidationException.class, () -> codec.load(rehash(value)), entry.getKey());
        }
        for (String field : List.of("id", "version", "hash")) {
            ObjectNode value = (ObjectNode) json.readTree(imported());
            ((ObjectNode) value.path("origin").path("dependencies").get(0)).remove(field);
            assertThrows(DesignValidationException.class, () -> codec.load(rehash(value)), field);
        }
        ObjectNode unknown = (ObjectNode) json.readTree(imported());
        ((ObjectNode) unknown.path("origin").path("dependencies").get(0)).put("resolve", true);
        assertThrows(DesignValidationException.class, () -> codec.load(rehash(unknown)));
    }

    @Test void duplicateOrExcessiveSourceDependencyIdsAreRejected() throws Exception {
        ObjectNode duplicate = (ObjectNode) json.readTree(imported());
        var dependencies = (com.fasterxml.jackson.databind.node.ArrayNode) duplicate.path("origin").path("dependencies");
        dependencies.add(dependencies.get(0).deepCopy());
        ((ObjectNode) dependencies.get(1)).put("version", "2.0.0");
        assertThrows(DesignValidationException.class, () -> codec.load(rehash(duplicate)));
        ObjectNode excessive = (ObjectNode) json.readTree(imported());
        var many = (com.fasterxml.jackson.databind.node.ArrayNode) excessive.path("origin").path("dependencies");
        for (int i = 1; i < 65; i++) {
            ObjectNode dependency = many.get(0).deepCopy(); dependency.put("id", "publisher:dependency-" + i); many.add(dependency);
        }
        assertThrows(DesignValidationException.class, () -> codec.load(rehash(excessive)));
    }

    @Test void originCannotBeSmuggledIntoV1OrOmittedFromV2() throws Exception {
        ObjectNode versionOne = (ObjectNode) json.readTree(imported()); versionOne.put("schemaVersion", 1);
        assertThrows(DesignValidationException.class, () -> codec.load(rehash(versionOne)));
        for (boolean missing : List.of(false, true)) {
            ObjectNode versionTwo = (ObjectNode) json.readTree(imported());
            if (missing) versionTwo.remove("origin"); else versionTwo.putNull("origin");
            assertThrows(DesignValidationException.class, () -> codec.load(rehash(versionTwo)));
        }
        assertThrows(IllegalArgumentException.class, () -> new TypedProgramDocument(
                new dev.stargenesis.api.design.DesignId("player:typed"), author, 1, "", program(), origin()));
    }

    @Test void v2RejectsCoercionDuplicateKeysAndUnknownVersions() throws Exception {
        for (String version : List.of("3", "2.0", "\"2\"", "null", "4294967298"))
            assertThrows(DesignValidationException.class, () -> codec.load(imported().replace("\"schemaVersion\":2", "\"schemaVersion\":" + version)));
        String duplicate = imported().replace("\"publisherKeyId\":", "\"publisherKeyId\":\"other\",\"publisherKeyId\":");
        assertThrows(DesignValidationException.class, () -> codec.load(duplicate));
        for (String scalar : List.of("123", "1.5", "true")) {
            ObjectNode value = (ObjectNode) json.readTree(imported());
            ((ObjectNode) value.get("origin")).set("publisherKeyId", json.readTree(scalar));
            assertThrows(DesignValidationException.class, () -> codec.load(rehash(value)));
        }
    }

    @Test void instructionStringParametersCannotBeCoercedFromNumbersOrBooleansInEitherVersion() throws Exception {
        for (String encoded : List.of(imported(), codec.seal(new dev.stargenesis.api.design.DesignId("player:typed"), author, program()))) {
            ObjectNode numeric = (ObjectNode) json.readTree(encoded);
            ((ObjectNode) numeric.path("instructions").get(0).path("parameters")).put("value", 3);
            assertThrows(DesignValidationException.class, () -> codec.load(rehash(numeric)));
            ObjectNode booleanValue = (ObjectNode) json.readTree(encoded);
            ((ObjectNode) booleanValue.path("instructions").get(0)).put("operation", "CONSTANT_BOOLEAN");
            ((ObjectNode) booleanValue.path("instructions").get(0).path("parameters")).put("value", true);
            assertThrows(DesignValidationException.class, () -> codec.load(rehash(booleanValue)));
        }
    }

    private ProgramOrigin origin() {
        return new ProgramOrigin("publisher.test", new UUID(0, 2), new dev.stargenesis.api.design.DesignId("publisher:source"),
                "2.3.4", "1".repeat(64), ProgramCompiler.IDENTITY,
                List.of(new dev.stargenesis.api.design.DesignDependency(new dev.stargenesis.api.design.DesignId("publisher:dep"), "1.0.0", "2".repeat(64))));
    }

    private String imported() { return codec.seal(new dev.stargenesis.api.design.DesignId("player:typed"), author, program(), origin()); }

    // Mutated structure is signed with its own correct checksum, so rejection must come from validation.
    private String rehash(ObjectNode value) throws Exception {
        value.remove("hash");
        String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(sorted(value).toString().getBytes(StandardCharsets.UTF_8)));
        value.put("hash", hash); return value.toString();
    }

    private com.fasterxml.jackson.databind.JsonNode sorted(com.fasterxml.jackson.databind.JsonNode value) {
        if (value.isObject()) {
            ObjectNode result = json.createObjectNode(); var keys = new java.util.TreeSet<String>();
            value.fieldNames().forEachRemaining(keys::add); keys.forEach(key -> result.set(key, sorted(value.get(key)))); return result;
        }
        if (value.isArray()) { var result = json.createArrayNode(); value.forEach(item -> result.add(sorted(item))); return result; }
        return value;
    }

    private String resource(String name) throws IOException {
        try (var input = getClass().getResourceAsStream(name)) {
            assertNotNull(input);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
