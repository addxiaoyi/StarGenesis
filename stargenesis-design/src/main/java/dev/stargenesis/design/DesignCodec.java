package dev.stargenesis.design;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import dev.stargenesis.api.design.*;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.UUID;
import java.util.regex.Pattern;

/** Strict, bounded JSON interchange. Never loads user-supplied classes or runs code. */
public final class DesignCodec {
    public static final int SCHEMA_VERSION = 1;
    public static final int MAX_DOCUMENT_BYTES = 262_144;
    private static final Pattern CANONICAL_UUID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern CANONICAL_HASH = Pattern.compile("[0-9a-f]{64}");
    // Fully configured before publication; never reconfigure or expose this mapper.
    // Sharing its type caches avoids rebuilding bindings for each short-lived editor codec.
    // Parsed trees and document state remain local to each operation.
    private static final ObjectMapper MAPPER = createMapper();

    public DesignCodec() { }

    private static ObjectMapper createMapper() {
        JsonFactory factory = JsonFactory.builder()
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32)
                        .maxStringLength(4096).maxNumberLength(10).build()).build();
        ObjectMapper mapper = new ObjectMapper(factory);
        mapper.enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        mapper.enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);
        mapper.enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES);
        mapper.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        mapper.enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS);
        mapper.disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
        mapper.disable(MapperFeature.ALLOW_COERCION_OF_SCALARS);
        // String-valued parameters are an exact wire type, not an invitation to stringify scalars.
        mapper.coercionConfigFor(LogicalType.Textual)
                .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
        return mapper;
    }

    public DesignDocument load(String json) {
        ObjectNode root = parse(json); checkVersion(root); checkHash(root);
        return decode(root);
    }

    /** Creation/import operation: only unsigned new documents may be sealed. */
    public String seal(String unsignedJson) {
        ObjectNode root = parse(unsignedJson); checkVersion(root);
        if (!metadata(root).path("hash").isTextual() || !metadata(root).path("hash").asText().isEmpty())
            throw new DesignValidationException("New document hash must be empty; existing documents must be verified");
        decode(root);
        metadata(root).put("hash", hash(root));
        String encoded = canonicalJson(root, false);
        requireDocumentBudget(encoded);
        return encoded;
    }

    public String write(DesignDocument document) {
        Objects.requireNonNull(document, "document");
        if (!(document instanceof Blueprint || document instanceof Program || document instanceof Protocol
                || document instanceof Contract || document instanceof ArenaRuleset))
            throw new DesignValidationException("Unregistered design class");
        ObjectNode root = encode(document);
        String encoded = canonicalJson(root, false);
        load(encoded); // Never silently re-sign an object with a stale hash.
        return encoded;
    }

    /** Saves an edited design only after checking the actor against its author/editor metadata. */
    public String writeEdited(DesignDocument document, UUID actor) {
        Objects.requireNonNull(document, "document");
        Objects.requireNonNull(actor, "actor");
        DesignMetadata metadata = document.metadata();
        if (!metadata.permissions().mayEdit(actor, metadata.author())) {
            throw new SecurityException("Actor is not authorized to edit this design");
        }
        DesignMetadata unsignedMetadata = new DesignMetadata(metadata.id(), metadata.schemaVersion(), metadata.version(),
                metadata.author(), metadata.source(), metadata.dependencies(), "", metadata.permissions());
        DesignDocument unsigned = withMetadata(document, unsignedMetadata);
        return seal(json(encode(unsigned)));
    }

    private DesignDocument withMetadata(DesignDocument document, DesignMetadata metadata) {
        if (document instanceof Blueprint blueprint)
            return new Blueprint(metadata, blueprint.components(), blueprint.connections());
        if (document instanceof Program program)
            return new Program(metadata, program.nodes(), program.edges(), program.maxInstructionsPerStep());
        if (document instanceof Protocol protocol)
            return new Protocol(metadata, protocol.fields(), protocol.maxPayloadBytes());
        if (document instanceof Contract contract)
            return new Contract(metadata, contract.protocol(), contract.timeoutSteps(), contract.maxUnits());
        if (document instanceof ArenaRuleset ruleset)
            return ruleset.withMetadata(metadata);
        throw new DesignValidationException("Unregistered design class");
    }

    /** Explicit legacy migration: v0 metadata.revision is renamed to metadata.version. */
    public MigrationResult migrateV0(String legacyJson) {
        ObjectNode root = parse(legacyJson); ObjectNode meta = metadata(root);
        if (!meta.path("schemaVersion").isIntegralNumber() || !meta.path("schemaVersion").canConvertToInt()
                || meta.path("schemaVersion").intValue() != 0)
            throw new DesignValidationException("Only explicit schema 0 -> 1 migration is supported");
        checkHash(root); String originalHash = meta.path("hash").asText();
        if (!meta.path("revision").isTextual() || meta.has("version"))
            throw new DesignValidationException("Legacy schema requires revision and forbids version");
        meta.set("version", meta.remove("revision")); meta.put("schemaVersion", SCHEMA_VERSION); meta.put("hash", "");
        String migratedJson = seal(json(root)); DesignDocument document = load(migratedJson);
        return new MigrationResult(originalHash, document.metadata().hash(), migratedJson, document);
    }

    /** Upgrades a verified schema-1 arena without changing its identity, ACL or pinned dependencies. */
    public MigrationResult migrateArenaV1(String legacyJson) {
        DesignDocument document = load(legacyJson);
        if (!(document instanceof ArenaRuleset legacy) || legacy.metadata().schemaVersion() != SCHEMA_VERSION)
            throw new DesignValidationException("Expected a verified schema-1 arena ruleset");
        DesignMetadata old = legacy.metadata();
        DesignMetadata metadata = new DesignMetadata(old.id(), ArenaRuleset.SCHEMA_VERSION, nextPatch(old.version()),
                old.author(), old.source(), old.dependencies(), "", old.permissions());
        int objectiveX = legacy.width() / 2;
        int objectiveY = (legacy.height() - 1) / 2;
        int blueX = legacy.width() - 1;
        int blueY = legacy.height() - 1;
        long minimumRound = Math.max(objectiveX + objectiveY, blueX - objectiveX + blueY - objectiveY);
        long cellCount = (long) legacy.width() * legacy.height();
        long maximumRound = ArenaRulesetValidator.MAX_WORK_UNITS / (cellCount * 2);
        long duration = Math.max(minimumRound, Math.min(legacy.durationSteps(), maximumRound));
        int unitBudget = (int) Math.max(2,
                Math.min(legacy.unitBudget(), ArenaRulesetValidator.MAX_WORK_UNITS / (cellCount * duration)));
        var layout = new ArenaRuleset.Layout(List.of(), List.of(
                new ArenaRuleset.Team("red", List.of(new ArenaRuleset.Cell(0, 0))),
                new ArenaRuleset.Team("blue", List.of(new ArenaRuleset.Cell(blueX, blueY)))),
                List.of(new ArenaRuleset.Cell(objectiveX, objectiveY)));
        var victory = new ArenaRuleset.Victory(ArenaRuleset.Combination.ANY,
                List.of(new ArenaRuleset.Condition(ArenaRuleset.Metric.CONTROLLED_OBJECTIVES, 1)));
        ArenaRuleset upgraded = new ArenaRuleset(metadata, legacy.width(), legacy.height(), duration, unitBudget,
                layout, victory);
        String encoded = seal(json(encode(upgraded)));
        DesignDocument migrated = load(encoded);
        return new MigrationResult(old.hash(), migrated.metadata().hash(), encoded, migrated);
    }

    public record MigrationResult(String previousHash, String currentHash, String json, DesignDocument document) { }

    private static String nextPatch(String version) {
        String[] parts = version.split("\\.");
        int patch = Integer.parseInt(parts[2]);
        if (patch >= 999_999) throw new DesignValidationException("Arena patch version is exhausted");
        return parts[0] + "." + parts[1] + "." + (patch + 1);
    }

    private ObjectNode parse(String value) {
        requireDocumentBudget(value);
        try {
            JsonNode node = MAPPER.readTree(value);
            if (!(node instanceof ObjectNode root)) throw new DesignValidationException("Expected JSON object");
            validateUnicode(root);
            return root;
        } catch (JsonProcessingException ex) { throw new DesignValidationException("Malformed or over-budget JSON", ex); }
    }

    private static void requireDocumentBudget(String value) {
        if (value == null || value.length() > MAX_DOCUMENT_BYTES)
            throw new DesignValidationException("Document exceeds UTF-8 byte budget");
        // Each UTF-16 code unit needs at most three UTF-8 bytes; common documents need no scan.
        if (value.length() <= MAX_DOCUMENT_BYTES / 3) return;
        int bytes = value.length();
        for (int index = 0; index < value.length(); index++) {
            char unit = value.charAt(index);
            if (unit < 0x80) continue;
            if (unit < 0x800) bytes++;
            else if (!Character.isSurrogate(unit)) bytes += 2;
            else if (Character.isHighSurrogate(unit) && index + 1 < value.length()
                    && Character.isLowSurrogate(value.charAt(index + 1))) {
                bytes += 2; // Four UTF-8 bytes for the two code units already counted.
                index++;
            }
            // String.getBytes(UTF_8) replaces an unpaired surrogate with one byte.
            // Preserve that budget decision; parsing still rejects invalid Unicode.
            if (bytes > MAX_DOCUMENT_BYTES)
                throw new DesignValidationException("Document exceeds UTF-8 byte budget");
        }
    }

    private void validateUnicode(JsonNode node) {
        if (node.isTextual()) {
            String value = node.textValue();
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (Character.isHighSurrogate(c)) {
                    if (++i >= value.length() || !Character.isLowSurrogate(value.charAt(i)))
                        throw new DesignValidationException("Unpaired Unicode surrogate");
                } else if (Character.isLowSurrogate(c)) {
                    throw new DesignValidationException("Unpaired Unicode surrogate");
                }
            }
        } else if (node.isContainerNode()) {
            node.elements().forEachRemaining(this::validateUnicode);
        }
    }

    private DesignDocument decode(ObjectNode root) {
        JsonNode kindNode = root.get("kind");
        if (kindNode == null || !kindNode.isTextual()) throw new DesignValidationException("Missing design kind");
        try {
            DesignKind kind = DesignKind.valueOf(kindNode.asText());
            Class<? extends DesignDocument> type = switch (kind) {
                case BLUEPRINT -> Blueprint.class; case PROGRAM -> Program.class; case PROTOCOL -> Protocol.class;
                case CONTRACT -> Contract.class; case ARENA_RULESET -> ArenaRuleset.class;
            };
            rejectDuplicateEditors(root);
            // Deserialization only reads children; isolate the top-level discriminator removal.
            ObjectNode body = MAPPER.createObjectNode(); body.setAll(root); body.remove("kind");
            if (kind == DesignKind.ARENA_RULESET && metadata(root).path("schemaVersion").intValue() == SCHEMA_VERSION) {
                LegacyArena arena = MAPPER.treeToValue(body, LegacyArena.class);
                return new ArenaRuleset(arena.metadata(), arena.width(), arena.height(), arena.durationSteps(),
                        arena.unitBudget());
            }
            return MAPPER.treeToValue(body, type);
        } catch (JsonProcessingException | IllegalArgumentException ex) {
            throw new DesignValidationException("Invalid " + kindNode.asText() + " document", ex);
        }
    }

    private ObjectNode encode(DesignDocument document) {
        ObjectNode root = MAPPER.valueToTree(document);
        if (document instanceof ArenaRuleset arena && arena.metadata().schemaVersion() == SCHEMA_VERSION)
            root.remove(List.of("layout", "victory"));
        root.put("kind", document.kind().name());
        return root;
    }

    private record LegacyArena(DesignMetadata metadata, int width, int height, long durationSteps, int unitBudget) { }

    private void rejectDuplicateEditors(ObjectNode root) {
        if (!metadata(root).path("author").isTextual()
                || !CANONICAL_UUID.matcher(metadata(root).path("author").asText()).matches())
            throw new DesignValidationException("author must be a canonical UUID");
        JsonNode editors = metadata(root).path("permissions").path("editors");
        if (!editors.isArray()) throw new DesignValidationException("editors must be an array");
        Set<String> seen = new HashSet<>();
        for (JsonNode editor : editors) {
            if (!editor.isTextual() || !CANONICAL_UUID.matcher(editor.textValue()).matches() || !seen.add(editor.textValue()))
                throw new DesignValidationException("Invalid or duplicate editor");
        }
    }

    private ObjectNode metadata(ObjectNode root) {
        if (!(root.get("metadata") instanceof ObjectNode meta)) throw new DesignValidationException("Missing metadata");
        return meta;
    }

    private void checkVersion(ObjectNode root) {
        JsonNode version = metadata(root).get("schemaVersion");
        boolean arenaV2 = DesignKind.ARENA_RULESET.name().equals(root.path("kind").textValue())
                && version != null && version.intValue() == ArenaRuleset.SCHEMA_VERSION;
        if (version == null || !version.isIntegralNumber() || !version.canConvertToInt()
                || (version.intValue() != SCHEMA_VERSION && !arenaV2))
            throw new DesignValidationException("Unsupported schemaVersion; migration must be explicit");
    }

    private void checkHash(ObjectNode root) {
        JsonNode hashNode = metadata(root).get("hash");
        if (hashNode == null || !hashNode.isTextual() || !CANONICAL_HASH.matcher(hashNode.asText()).matches())
            throw new DesignValidationException("Missing canonical SHA-256");
        if (!MessageDigest.isEqual(hash(root).getBytes(StandardCharsets.US_ASCII),
                hashNode.asText().getBytes(StandardCharsets.US_ASCII)))
            throw new DesignValidationException("Design hash mismatch");
    }

    private String hash(ObjectNode root) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonicalJson(root, true).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) { throw new IllegalStateException("SHA-256 unavailable", ex); }
    }

    private String canonicalJson(ObjectNode root, boolean omitHash) {
        ObjectNode unsignedMetadata = omitHash ? metadata(root) : null;
        // Keep the character generator used by writeValueAsString, including its escaping and
        // subsequent UTF-8 replacement behavior. Only the root metadata hash is omitted.
        StringWriter output = new StringWriter();
        try (JsonGenerator generator = MAPPER.createGenerator(output)) {
            writeCanonical(root, generator, MAPPER.getSerializerProviderInstance(), unsignedMetadata);
        } catch (IOException ex) { throw new DesignValidationException("Cannot encode document", ex); }
        return output.toString();
    }

    private void writeCanonical(JsonNode node, JsonGenerator generator, SerializerProvider provider,
                                ObjectNode unsignedMetadata) throws IOException {
        if (node instanceof ObjectNode object) {
            String[] names = new String[object.size()];
            Iterator<String> fields = object.fieldNames();
            for (int index = 0; fields.hasNext(); index++) names[index] = fields.next();
            Arrays.sort(names);
            generator.writeStartObject();
            for (String name : names) {
                if (object == unsignedMetadata && name.equals("hash")) continue;
                generator.writeFieldName(name);
                JsonNode value = object.get(name);
                if (name.equals("editors") && value instanceof ArrayNode editors) {
                    // Preserve the wire rule at every object: editor arrays sort as text, even
                    // when hash verification precedes rejection of a malformed document.
                    String[] sorted = new String[editors.size()];
                    for (int index = 0; index < sorted.length; index++) sorted[index] = editors.get(index).asText();
                    Arrays.sort(sorted);
                    generator.writeStartArray();
                    for (String editor : sorted) generator.writeString(editor);
                    generator.writeEndArray();
                } else writeCanonical(value, generator, provider, unsignedMetadata);
            }
            generator.writeEndObject();
        } else if (node instanceof ArrayNode array) {
            generator.writeStartArray();
            for (JsonNode item : array) writeCanonical(item, generator, provider, unsignedMetadata);
            generator.writeEndArray();
        } else node.serialize(generator, provider);
    }

    private String json(JsonNode value) {
        try { return MAPPER.writeValueAsString(value); }
        catch (JsonProcessingException ex) { throw new DesignValidationException("Cannot encode document", ex); }
    }
}
