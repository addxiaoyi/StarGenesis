package dev.stargenesis.design;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.networknt.schema.*;
import dev.stargenesis.api.design.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.*;

class DesignCodecTest {
    private final DesignCodec codec = new DesignCodec();
    private final ObjectMapper json = new ObjectMapper();

    @Test void protocolDefinitionAndSchemaRejectIdsThatCannotBePersistedOrSent() throws IOException {
        String boundary = "a".repeat(32) + ":" + "b".repeat(94);
        JsonSchema schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
                .getSchema(json.readTree(resource("/schemas/protocol.schema.json")));
        ObjectNode example = (ObjectNode) json.readTree(fixture(DesignKind.PROTOCOL));
        ((ObjectNode) example.path("metadata").path("id")).put("value", boundary);
        assertTrue(schema.validate(example).isEmpty());
        ((ObjectNode) example.path("metadata")).put("hash", "");
        String sealed = codec.seal(example.toString());
        Protocol protocol = (Protocol) codec.load(sealed);
        assertEquals(boundary, protocol.metadata().id().value());
        assertEquals(sealed, codec.write(protocol));
        ((ObjectNode) example.path("metadata").path("id")).put("value", boundary + "b");
        ((ObjectNode) example.path("metadata")).put("hash", "0".repeat(64));
        assertFalse(schema.validate(example).isEmpty());
        ((ObjectNode) example.path("metadata")).put("hash", "");
        assertThrows(DesignValidationException.class, () -> codec.seal(example.toString()));
        DesignMetadata meta = protocol.metadata();
        assertThrows(IllegalArgumentException.class, () -> new Protocol(new DesignMetadata(new DesignId(boundary + "b"),
                meta.schemaVersion(), meta.version(), meta.author(), meta.source(), meta.dependencies(), meta.hash(),
                meta.permissions()), protocol.fields(), protocol.maxPayloadBytes()));
    }

    @Test void contractProtocolReferenceSharesTheLimitWhileOtherDesignIdsAndDependenciesKeep128() throws IOException {
        String longest = "a".repeat(32) + ":" + "b".repeat(95);
        for (DesignKind kind : DesignKind.values()) {
            ObjectNode root = unsigned(kind);
            ((ObjectNode) root.path("metadata").path("id")).put("value", longest);
            if (kind == DesignKind.PROTOCOL) assertThrows(DesignValidationException.class, () -> codec.seal(root.toString()));
            else assertEquals(longest, codec.load(codec.seal(root.toString())).metadata().id().value());
        }
        ObjectNode root = unsigned(DesignKind.PROTOCOL);
        ((ArrayNode) root.path("metadata").path("dependencies")).addObject()
                .put("version", "1.0.0").put("hash", "0".repeat(64)).putObject("id").put("value", longest);
        assertEquals(longest, codec.load(codec.seal(root.toString())).metadata().dependencies().getLast().id().value());
        ObjectNode contract = unsigned(DesignKind.CONTRACT);
        ((ObjectNode) contract.path("protocol")).put("value", longest);
        ((ArrayNode) contract.path("metadata").path("dependencies")).addObject()
                .put("version", "1.0.0").put("hash", "0".repeat(64)).putObject("id").put("value", longest);
        assertThrows(DesignValidationException.class, () -> codec.seal(contract.toString()));
        ((ObjectNode) contract.path("metadata")).put("hash", "0".repeat(64));
        JsonSchema schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
                .getSchema(json.readTree(resource("/schemas/contract.schema.json")));
        assertFalse(schema.validate(contract).isEmpty());
        ((ObjectNode) contract.path("protocol")).put("value", longest.substring(0, 127));
        assertTrue(schema.validate(contract).isEmpty());
    }

    private String resource(String name) throws IOException {
        try (InputStream input = getClass().getResourceAsStream(name)) {
            assertNotNull(input, name); return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
    private String fixture(DesignKind kind) throws IOException { return resource("/examples/"+kind.name().toLowerCase(Locale.ROOT)+".json"); }
    private ObjectNode unsigned(DesignKind kind) throws IOException {
        ObjectNode node = (ObjectNode) json.readTree(fixture(kind));
        ((ObjectNode) node.path("metadata")).put("hash", ""); return node;
    }
    private void rejects(DesignKind kind, Consumer<ObjectNode> change) throws IOException {
        ObjectNode root = unsigned(kind); change.accept(root);
        assertThrows(DesignValidationException.class, () -> codec.seal(root.toString()));
    }

    @ParameterizedTest @EnumSource(DesignKind.class)
    void signedExamplesLoadAndRoundTrip(DesignKind kind) throws IOException {
        DesignDocument design = codec.load(fixture(kind));
        assertEquals(kind, design.kind()); assertEquals(1, design.metadata().schemaVersion());
        assertEquals(design, codec.load(codec.write(design)));
    }

    @ParameterizedTest @EnumSource(DesignKind.class)
    void schemasLoadValidateExamplesAndRejectWrongKind(DesignKind kind) throws IOException {
        JsonSchema schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
                .getSchema(json.readTree(resource("/schemas/"+kind.name().toLowerCase(Locale.ROOT)+".schema.json")));
        ObjectNode example = (ObjectNode) json.readTree(fixture(kind));
        assertTrue(schema.validate(example).isEmpty(), () -> schema.validate(example).toString());
        example.put("kind", "COMMAND"); assertFalse(schema.validate(example).isEmpty());
    }

    @ParameterizedTest @EnumSource(DesignKind.class)
    void newDocumentsCanBeSealedAndHashesAreStable(DesignKind kind) throws IOException {
        String sealed = codec.seal(unsigned(kind).toString());
        assertEquals(codec.load(fixture(kind)), codec.load(sealed));
        assertEquals(sealed, codec.write(codec.load(sealed)));
    }

    @ParameterizedTest @EnumSource(DesignKind.class)
    void unknownFieldsAndMissingMetadataAreRejected(DesignKind kind) throws IOException {
        rejects(kind, root -> root.put("executeCommand", "op someone"));
        rejects(kind, root -> root.remove("metadata"));
        rejects(kind, root -> ((ObjectNode) root.path("metadata")).put("schemaVersion", 2));
    }

    @Test void hashTamperingAndSilentResigningAreRejected() throws IOException {
        String signed = fixture(DesignKind.ARENA_RULESET);
        assertThrows(DesignValidationException.class, () -> codec.load(signed.replace("\"width\": 16", "\"width\": 17")));
        assertThrows(DesignValidationException.class, () -> codec.seal(signed));
        assertThrows(DesignValidationException.class, () -> codec.load(unsigned(DesignKind.BLUEPRINT).toString()));
    }

    @Test void jsonOrderWhitespaceAndEditorSetOrderDoNotChangeHash() throws IOException {
        ObjectNode source = unsigned(DesignKind.BLUEPRINT);
        ArrayNode editors = (ArrayNode) source.path("metadata").path("permissions").path("editors");
        editors.add("00000000-0000-0000-0000-000000000003"); editors.add("00000000-0000-0000-0000-000000000002");
        String first = codec.seal(source.toPrettyString());
        editors.removeAll(); editors.add("00000000-0000-0000-0000-000000000002"); editors.add("00000000-0000-0000-0000-000000000003");
        assertEquals(first, codec.seal(source.toString()));
    }

    @ParameterizedTest @ValueSource(strings={"/canonical-blueprint.json", "/canonical-blueprint-unicode.json"})
    void canonicalWireBytesMatchPreviouslySignedDocuments(String path) throws IOException {
        // Golden documents were produced by the original tree-copying codec. They include
        // control characters, Unicode, ordered dependencies and an unordered editor set.
        String expected = resource(path);
        DesignDocument document = codec.load(expected);
        assertEquals(expected, codec.write(document));
        assertEquals(expected, codec.writeEdited(document, document.metadata().author()));
        ObjectNode root = (ObjectNode) json.readTree(expected);
        ((ObjectNode) root.path("metadata")).put("hash", "");
        ArrayNode editors = (ArrayNode) root.path("metadata").path("permissions").path("editors");
        List<JsonNode> reversed = new ArrayList<>();
        editors.forEach(reversed::add); Collections.reverse(reversed);
        editors.removeAll(); reversed.forEach(editors::add);
        assertEquals(expected, codec.seal(root.toPrettyString()));
        assertEquals(expected, codec.write(document));
    }

    @Test void canonicalHashCoversNestedHashesAndDependencyOrder() throws IOException {
        String original = resource("/canonical-blueprint.json");
        ObjectNode root = (ObjectNode) json.readTree(original);
        ArrayNode dependencies = (ArrayNode) root.path("metadata").path("dependencies");
        ((ObjectNode) dependencies.get(0)).put("hash", "f".repeat(64));
        ObjectNode tampered = root;
        assertEquals("Design hash mismatch", assertThrows(DesignValidationException.class,
                () -> codec.load(tampered.toString())).getMessage());

        root = (ObjectNode) json.readTree(original);
        dependencies = (ArrayNode) root.path("metadata").path("dependencies");
        JsonNode first = dependencies.remove(0); dependencies.add(first);
        ObjectNode reordered = root;
        assertEquals("Design hash mismatch", assertThrows(DesignValidationException.class,
                () -> codec.load(reordered.toString())).getMessage());
        ((ObjectNode) root.path("metadata")).put("hash", "");
        DesignDocument sealed = codec.load(codec.seal(root.toString()));
        assertNotEquals(codec.load(original).metadata().hash(), sealed.metadata().hash());
        assertEquals("probe:dep-1", sealed.metadata().dependencies().getFirst().id().value());
        assertEquals("probe:dep-2", sealed.metadata().dependencies().getLast().id().value());
    }

    @Test void malformedOverdeepOversizedAndDuplicateJsonAreRejected() {
        for (String bad : List.of("", "[]", "null", "{}{}", "{\"kind\":\"BLUEPRINT\",\"kind\":\"PROGRAM\"}",
                "[".repeat(40)+"0"+"]".repeat(40), " ".repeat(DesignCodec.MAX_DOCUMENT_BYTES+1))) {
            assertThrows(DesignValidationException.class, () -> codec.load(bad));
        }
    }

    @Test void utf8BudgetIsNotOnlyACharacterBudget() {
        String oversized = "\""+"界".repeat(100_000)+"\"";
        assertTrue(oversized.length() < DesignCodec.MAX_DOCUMENT_BYTES);
        assertThrows(DesignValidationException.class, () -> codec.load(oversized));
    }

    @Test void exactUtf8BoundaryPreservesSealingAndLoading() throws IOException {
        for (String source : List.of("ascii", "é".repeat(200), "界".repeat(200), "🚀".repeat(200))) {
            ObjectNode root = unsigned(DesignKind.BLUEPRINT);
            ((ObjectNode) root.path("metadata")).put("source", source);
            String document = root.toString();
            String atLimit = document + " ".repeat(DesignCodec.MAX_DOCUMENT_BYTES
                    - document.getBytes(StandardCharsets.UTF_8).length);
            assertEquals(DesignCodec.MAX_DOCUMENT_BYTES, atLimit.getBytes(StandardCharsets.UTF_8).length);
            String sealed = codec.seal(document);
            assertEquals(sealed, codec.seal(atLimit));
            String signedAtLimit = sealed + " ".repeat(DesignCodec.MAX_DOCUMENT_BYTES
                    - sealed.getBytes(StandardCharsets.UTF_8).length);
            assertEquals(codec.load(sealed), codec.load(signedAtLimit));
            assertEquals("Document exceeds UTF-8 byte budget",
                    assertThrows(DesignValidationException.class, () -> codec.seal(atLimit + " ")).getMessage());
            assertEquals("Document exceeds UTF-8 byte budget",
                    assertThrows(DesignValidationException.class, () -> codec.load(signedAtLimit + " ")).getMessage());
        }
    }

    @Test void malformedSurrogatesKeepBudgetAndUnicodeRejectionOrder() throws IOException {
        ObjectNode root = unsigned(DesignKind.BLUEPRINT);
        ((ObjectNode) root.path("metadata")).put("source", "UNICODE_MARKER");
        String template = root.toString();
        for (String invalid : List.of("\ud800", "\udc00", "\ud800\ud800", "\udc00\ud800", "\ud800A\udc00",
                "é\ud800界", "\ud800\ud800\udc00")) {
            String document = template.replace("UNICODE_MARKER", invalid);
            String atLimit = document + " ".repeat(DesignCodec.MAX_DOCUMENT_BYTES
                    - document.getBytes(StandardCharsets.UTF_8).length);
            assertEquals("Unpaired Unicode surrogate",
                    assertThrows(DesignValidationException.class, () -> codec.seal(atLimit)).getMessage());
            assertEquals("Document exceeds UTF-8 byte budget",
                    assertThrows(DesignValidationException.class, () -> codec.seal(atLimit + " ")).getMessage());
        }
    }

    @Test void denseMultibyteInputKeepsTheExactByteBoundary() {
        for (String symbol : List.of("é", "界", "🚀")) {
            int width = symbol.getBytes(StandardCharsets.UTF_8).length;
            String text = "\"" + symbol.repeat((DesignCodec.MAX_DOCUMENT_BYTES - 2) / width) + "\"";
            String atLimit = text + " ".repeat(DesignCodec.MAX_DOCUMENT_BYTES
                    - text.getBytes(StandardCharsets.UTF_8).length);
            // Under the byte limit, the independent JSON string limit still rejects this input.
            assertNotEquals("Document exceeds UTF-8 byte budget",
                    assertThrows(DesignValidationException.class, () -> codec.load(atLimit)).getMessage());
            assertEquals("Document exceeds UTF-8 byte budget",
                    assertThrows(DesignValidationException.class, () -> codec.load(atLimit + " ")).getMessage());
        }
    }

    @ParameterizedTest @ValueSource(strings={"../escape", "genesis:../escape", "genesis:trailing/", "A:bad"})
    void pathLikeOrUnboundedIdsAreRejected(String id) throws IOException {
        rejects(DesignKind.BLUEPRINT, root -> ((ObjectNode) root.path("metadata").path("id")).put("value", id));
    }

    @Test void metadataAndPermissionCoercionIsRejected() throws IOException {
        rejects(DesignKind.BLUEPRINT, root -> ((ObjectNode) root.path("metadata")).put("author", "1-1-1-1-1"));
        rejects(DesignKind.BLUEPRINT, root -> ((ObjectNode) root.path("metadata")).put("source", "   "));
        rejects(DesignKind.BLUEPRINT, root -> ((ObjectNode) root.path("metadata")).put("version", "1.0"));
        rejects(DesignKind.BLUEPRINT, root -> ((ObjectNode) root.path("metadata").path("permissions")).put("publicRead", "true"));
        rejects(DesignKind.BLUEPRINT, root -> {
            ArrayNode editors = (ArrayNode) root.path("metadata").path("permissions").path("editors");
            editors.add("00000000-0000-0000-0000-000000000001"); editors.add("00000000-0000-0000-0000-000000000001");
        });
    }

    @Test void blueprintRejectsOverlapDisconnectedAndUnknownConnections() throws IOException {
        rejects(DesignKind.BLUEPRINT, root -> {
            ArrayNode components = (ArrayNode) root.path("components");
            ObjectNode duplicate = components.get(0).deepCopy(); duplicate.put("id", "second"); components.add(duplicate);
        });
        rejects(DesignKind.BLUEPRINT, root -> {
            ArrayNode components = (ArrayNode) root.path("components");
            ObjectNode second = components.get(0).deepCopy(); second.put("id", "second"); second.put("x", 1); components.add(second);
        });
        rejects(DesignKind.BLUEPRINT, root -> ((ArrayNode)root.path("connections")).addObject().put("from", "core").put("to", "missing"));
        rejects(DesignKind.BLUEPRINT, root -> ((ObjectNode)root.path("components").get(0)).put("rotation", 4));
    }

    @Test void programRejectsArbitraryCodeCyclesAndTypeMismatch() throws IOException {
        rejects(DesignKind.PROGRAM, root -> ((ObjectNode)root.path("nodes").get(0)).put("operation", "RUN_JAVA"));
        rejects(DesignKind.PROGRAM, root -> ((ArrayNode)root.path("edges")).addObject().put("from", "wait").put("to", "wait"));
        rejects(DesignKind.PROGRAM, root -> ((ObjectNode)root.path("nodes").get(0)).put("outputType", "BOOLEAN"));
        rejects(DesignKind.PROGRAM, root -> root.put("maxInstructionsPerStep", Integer.MAX_VALUE));
        rejects(DesignKind.PROGRAM, root -> {
            ArrayNode nodes = (ArrayNode)root.path("nodes");
            ObjectNode second = nodes.get(0).deepCopy(); second.put("id", "compare"); second.put("operation", "COMPARE");
            second.put("inputType", "INTEGER"); second.put("outputType", "BOOLEAN"); nodes.add(second);
            ((ArrayNode)root.path("edges")).addObject().put("from", "wait").put("to", "compare");
        });
    }

    @Test void protocolAndContractBoundsAreEnforced() throws IOException {
        rejects(DesignKind.PROTOCOL, root -> root.put("maxPayloadBytes", 0));
        rejects(DesignKind.PROTOCOL, root -> ((ArrayNode)root.path("fields")).add(root.path("fields").get(0).deepCopy()));
        rejects(DesignKind.CONTRACT, root -> root.put("timeoutSteps", 0));
        rejects(DesignKind.CONTRACT, root -> ((ArrayNode)root.path("metadata").path("dependencies")).removeAll());
        rejects(DesignKind.CONTRACT, root -> root.put("maxUnits", 0));
    }

    @Test void numericNullFloatAndStringCoercionAreRejected() throws IOException {
        rejects(DesignKind.ARENA_RULESET, root -> root.put("width", "16"));
        rejects(DesignKind.ARENA_RULESET, root -> root.put("width", 16.1));
        rejects(DesignKind.ARENA_RULESET, root -> root.putNull("width"));
        rejects(DesignKind.ARENA_RULESET, root -> root.remove("width"));
        rejects(DesignKind.ARENA_RULESET, root -> root.put("durationSteps", 72_001));
    }

    @Test void enumOrdinalsAndStringParameterCoercionAreRejected() throws IOException {
        rejects(DesignKind.PROGRAM, root -> ((ObjectNode) root.path("nodes").get(0)).put("operation", 8));
        rejects(DesignKind.PROGRAM, root -> ((ObjectNode) root.path("nodes").get(0)).put("inputType", 0));
        rejects(DesignKind.PROTOCOL, root -> ((ObjectNode) root.path("fields").get(0)).put("type", 0));
        rejects(DesignKind.PROGRAM, root -> ((ObjectNode) root.path("nodes").get(0).path("parameters")).put("ticks", 1));
        rejects(DesignKind.PROGRAM, root -> ((ObjectNode) root.path("nodes").get(0).path("parameters")).put("ticks", true));
    }

    @Test void unpairedSurrogatesAreRejectedBeforeHashing() throws IOException {
        rejects(DesignKind.BLUEPRINT, root -> ((ObjectNode) root.path("metadata")).put("source", "bad-" + (char) 0xd800));
        rejects(DesignKind.BLUEPRINT, root -> ((ObjectNode) root.path("metadata")).put("source", "bad-" + (char) 0xdc00));
        ObjectNode valid = unsigned(DesignKind.BLUEPRINT);
        ((ObjectNode) valid.path("metadata")).put("source", "public-" + new String(Character.toChars(0x1f680)));
        assertEquals(codec.load(codec.seal(valid.toString())), codec.load(codec.seal(valid.toPrettyString())));
    }

    @ParameterizedTest @EnumSource(DesignKind.class)
    void schemaRejectsUnknownFieldsMissingFieldsAndWrongScalars(DesignKind kind) throws IOException {
        JsonSchema schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
                .getSchema(json.readTree(resource("/schemas/" + kind.name().toLowerCase(Locale.ROOT) + ".schema.json")));
        ObjectNode example = (ObjectNode) json.readTree(fixture(kind));
        example.put("executeCommand", "op someone"); assertFalse(schema.validate(example).isEmpty());
        example.remove("executeCommand"); example.remove("metadata"); assertFalse(schema.validate(example).isEmpty());
        example = (ObjectNode) json.readTree(fixture(kind));
        ((ObjectNode) example.path("metadata").path("permissions")).put("publicRead", "true");
        assertFalse(schema.validate(example).isEmpty());
    }

    @Test void legacyMigrationIsExplicitHashVerifiedAndRepeatable() throws IOException {
        String legacy = resource("/examples/legacy-blueprint-v0.json");
        assertThrows(DesignValidationException.class, () -> codec.load(legacy));
        DesignCodec.MigrationResult result = codec.migrateV0(legacy);
        assertNotEquals(result.previousHash(), result.currentHash());
        assertEquals(codec.load(fixture(DesignKind.BLUEPRINT)), result.document());
        assertEquals(result, codec.migrateV0(legacy));
        assertThrows(DesignValidationException.class, () -> codec.migrateV0(result.json()));
        assertThrows(DesignValidationException.class, () -> codec.migrateV0(legacy.replace("genesis:core", "genesis:fake")));
    }

    @Test void overflowingLegacyVersionCannotWrapToZero() throws Exception {
        ObjectNode root = (ObjectNode) json.readTree(resource("/examples/legacy-blueprint-v0.json"));
        ObjectNode meta = (ObjectNode) root.path("metadata");
        meta.put("schemaVersion", 4_294_967_296L);
        meta.remove("hash");
        String hash = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(sorted(root).toString().getBytes(StandardCharsets.UTF_8)));
        meta.put("hash", hash);
        assertThrows(DesignValidationException.class, () -> codec.migrateV0(root.toString()));
    }

    private JsonNode sorted(JsonNode input) {
        if (input.isObject()) {
            ObjectNode result = json.createObjectNode();
            List<String> names = new ArrayList<>(); input.fieldNames().forEachRemaining(names::add);
            Collections.sort(names); for (String name : names) result.set(name, sorted(input.get(name)));
            return result;
        }
        if (input.isArray()) {
            ArrayNode result = json.createArrayNode(); input.forEach(n -> result.add(sorted(n))); return result;
        }
        return input;
    }

    @Test void modelsAreDeeplyImmutableAndProgramsAreNeverExecuted() throws IOException {
        Blueprint blueprint = (Blueprint)codec.load(fixture(DesignKind.BLUEPRINT));
        assertThrows(UnsupportedOperationException.class, () -> blueprint.components().clear());
        assertThrows(UnsupportedOperationException.class, () -> blueprint.metadata().dependencies().clear());
        assertThrows(UnsupportedOperationException.class, () -> blueprint.metadata().permissions().editors().clear());
        Program program = (Program)codec.load(fixture(DesignKind.PROGRAM));
        assertThrows(UnsupportedOperationException.class, () -> program.nodes().getFirst().parameters().put("java", "code"));
    }

    @Test void sharedCodecPreservesHashesAndEditorsDuringConcurrentRoundTrips() throws Exception {
        ObjectNode blueprint = unsigned(DesignKind.BLUEPRINT);
        ArrayNode editors = (ArrayNode) blueprint.path("metadata").path("permissions").path("editors");
        editors.add("00000000-0000-0000-0000-000000000003");
        editors.add("00000000-0000-0000-0000-000000000002");
        List<String> encoded = new ArrayList<>();
        encoded.add(codec.seal(blueprint.toString()));
        for (DesignKind kind : DesignKind.values()) encoded.add(codec.write(codec.load(fixture(kind))));
        encoded.add(codec.write(codec.load(resource("/examples/arena_ruleset-v2.json"))));
        List<DesignDocument> documents = encoded.stream().map(codec::load).toList();
        List<String> unsigned = new ArrayList<>();
        for (String source : encoded) {
            ObjectNode node = (ObjectNode) json.readTree(source);
            ((ObjectNode) node.path("metadata")).put("hash", "");
            unsigned.add(node.toString());
        }
        CountDownLatch ready = new CountDownLatch(4), start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newFixedThreadPool(4)) {
            List<Future<?>> tasks = new ArrayList<>();
            for (int worker = 0; worker < 4; worker++) tasks.add(executor.submit(() -> {
                ready.countDown();
                assertTrue(start.await(10, TimeUnit.SECONDS));
                for (int repeat = 0; repeat < 20; repeat++) {
                    for (int i = 0; i < documents.size(); i++) {
                        DesignDocument document = documents.get(i);
                        assertEquals(document, codec.load(encoded.get(i)));
                        assertEquals(encoded.get(i), codec.write(document));
                        assertEquals(encoded.get(i), codec.writeEdited(document, document.metadata().author()));
                        assertEquals(encoded.get(i), codec.seal(unsigned.get(i)));
                    }
                }
                return null;
            }));
            try { assertTrue(ready.await(10, TimeUnit.SECONDS)); }
            finally { start.countDown(); }
            for (Future<?> task : tasks) task.get(30, TimeUnit.SECONDS);
        }
        for (int i = 0; i < documents.size(); i++) assertEquals(documents.get(i), codec.load(encoded.get(i)));
    }

    @Test void separateCodecsIsolateDocumentsAndRejectInvalidInputDuringConcurrentUse() throws Exception {
        record Input(String unsigned, String signed, DesignDocument document, String invalid) { }
        List<List<Input>> inputs = new ArrayList<>();
        for (int worker = 0; worker < 4; worker++) {
            List<Input> documents = new ArrayList<>();
            for (String name : List.of("blueprint", "program", "protocol", "contract", "arena_ruleset", "arena_ruleset-v2")) {
                ObjectNode source = (ObjectNode) json.readTree(resource("/examples/" + name + ".json"));
                ObjectNode metadata = (ObjectNode) source.path("metadata");
                metadata.put("hash", "");
                metadata.put("source", "worker-" + worker + "-" + name + "-界-🚀");
                metadata.put("author", new UUID(0, 100 + worker).toString());
                String unsigned = source.toString(), signed = new DesignCodec().seal(unsigned);
                ((ObjectNode) metadata.path("permissions")).put("publicRead", "true");
                documents.add(new Input(unsigned, signed, new DesignCodec().load(signed), source.toString()));
            }
            inputs.add(List.copyOf(documents));
        }
        CountDownLatch ready = new CountDownLatch(4), start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newFixedThreadPool(4)) {
            List<Future<?>> tasks = new ArrayList<>();
            for (List<Input> documents : inputs) tasks.add(executor.submit(() -> {
                ready.countDown();
                assertTrue(start.await(10, TimeUnit.SECONDS));
                for (int repeat = 0; repeat < 12; repeat++) {
                    for (Input input : documents) {
                        assertEquals(input.document(), new DesignCodec().load(input.signed()));
                        assertThrows(DesignValidationException.class, () -> new DesignCodec().seal(input.invalid()));
                        assertThrows(DesignValidationException.class, () -> new DesignCodec().load(
                                input.signed().replace("worker-", "other-")));
                        assertThrows(DesignValidationException.class, () -> new DesignCodec().load(
                                "{\"kind\":\"PROGRAM\"," + input.signed().substring(1)));
                        assertThrows(SecurityException.class, () -> new DesignCodec().writeEdited(
                                input.document(), new UUID(-1, -1)));
                        assertEquals(input.signed(), new DesignCodec().seal(input.unsigned()));
                        assertEquals(input.signed(), new DesignCodec().write(input.document()));
                        assertEquals(input.signed(), new DesignCodec().writeEdited(
                                input.document(), input.document().metadata().author()));
                    }
                }
                return null;
            }));
            try { assertTrue(ready.await(10, TimeUnit.SECONDS)); }
            finally { start.countDown(); }
            for (Future<?> task : tasks) task.get(30, TimeUnit.SECONDS);
        }
        for (List<Input> documents : inputs)
            for (Input input : documents) assertEquals(input.document(), new DesignCodec().load(input.signed()));
    }
}
