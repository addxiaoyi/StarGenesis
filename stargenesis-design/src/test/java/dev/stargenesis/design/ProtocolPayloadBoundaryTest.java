package dev.stargenesis.design;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.api.design.DesignPermissions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ProtocolPayloadBoundaryTest {
    private final ProtocolPayloadCodec codec = new ProtocolPayloadCodec();

    @Test
    void optionalOnlyProtocolsRejectEmptyMessagesAtEncoding() {
        for (Protocol.FieldType type : Protocol.FieldType.values()) {
            Protocol protocol = protocol(List.of(new Protocol.Field("value", type, false)), 4096);
            assertEquals("Protocol payload is empty", assertThrows(IllegalArgumentException.class,
                    () -> codec.encode(protocol, Map.of())).getMessage());
            assertThrows(IllegalArgumentException.class, () -> codec.decode(protocol, ""));
        }
        List<Protocol.Field> fields = new ArrayList<>();
        for (int i = 0; i < 32; i++) fields.add(new Protocol.Field("field" + i, Protocol.FieldType.TOKEN, false));
        assertThrows(IllegalArgumentException.class, () -> codec.encode(protocol(fields, 4096), Map.of()));
    }

    @Test
    void allNonemptyOptionalSubsetsRoundTripInCanonicalOrder() {
        var fields = List.of(new Protocol.Field("boolean", Protocol.FieldType.BOOLEAN, false),
                new Protocol.Field("integer", Protocol.FieldType.INTEGER, false),
                new Protocol.Field("position", Protocol.FieldType.POSITION, false),
                new Protocol.Field("resource", Protocol.FieldType.RESOURCE_ID, false),
                new Protocol.Field("token", Protocol.FieldType.TOKEN, false));
        String[] examples = {"true", Long.toString(Long.MIN_VALUE), "-30000:30000", "genesis:crystal", "value_A-9"};
        for (int mask = 1; mask < (1 << fields.size()); mask++) {
            Map<String, String> values = new LinkedHashMap<>();
            List<String> expected = new ArrayList<>();
            for (int i = fields.size() - 1; i >= 0; i--) if ((mask & (1 << i)) != 0) {
                String name = fields.get(i).name(), value = examples[i];
                values.put(name, value);
                expected.add(name.length() + ":" + name + "=" + value.length() + ":" + value);
            }
            Collections.reverse(expected);
            Protocol protocol = protocol(fields, 4096);
            String encoded = codec.encode(protocol, values);
            assertEquals(String.join("&", expected), encoded);
            assertEquals(values, codec.decode(protocol, encoded));
            assertThrows(UnsupportedOperationException.class, () -> codec.decode(protocol, encoded).clear());
        }
    }

    @Test
    void requiredFieldsStillFailBeforeTheEmptyMessageCheck() {
        Protocol protocol = protocol(List.of(new Protocol.Field("required", Protocol.FieldType.INTEGER, true),
                new Protocol.Field("optional", Protocol.FieldType.BOOLEAN, false)), 4096);
        assertEquals("Missing required field required", assertThrows(IllegalArgumentException.class,
                () -> codec.encode(protocol, Map.of())).getMessage());
        assertEquals(Map.of("required", "0"), codec.decode(protocol, codec.encode(protocol, Map.of("required", "0"))));
    }

    @Test
    void exactMaximumPayloadRemainsUsableAndOneByteMoreIsRejected() {
        List<Protocol.Field> fields = new ArrayList<>();
        Map<String, String> values = new LinkedHashMap<>();
        for (int i = 0; i < 32; i++) {
            String name = "f" + (i < 10 ? "0" : "") + i;
            fields.add(new Protocol.Field(name, Protocol.FieldType.TOKEN, false));
            values.put(name, "x".repeat(i == 31 ? 88 : 118));
        }
        Protocol protocol = protocol(fields, 4096);
        String maximum = codec.encode(protocol, values);
        assertEquals(4096, maximum.length());
        assertEquals(values, codec.decode(protocol, maximum));
        values.put("f31", values.get("f31") + "x");
        assertThrows(IllegalArgumentException.class, () -> codec.encode(protocol, values));
        assertThrows(IllegalArgumentException.class, () -> codec.decode(protocol, maximum + "x"));
    }

    @Test
    void smallByteBudgetStillChecksEncodedWidthAndSupportsItsExactBoundary() {
        Protocol protocol = protocol(List.of(new Protocol.Field("vv", Protocol.FieldType.TOKEN, false)), 16);
        String exact = codec.encode(protocol, Map.of("vv", "x".repeat(9)));
        assertEquals(16, exact.length());
        assertEquals(Map.of("vv", "x".repeat(9)), codec.decode(protocol, exact));
        for (String input : List.of("界".repeat(6), "é".repeat(9), "🚀".repeat(5), exact + "x")) {
            assertEquals("Protocol payload is empty or exceeds its byte budget", assertThrows(IllegalArgumentException.class,
                    () -> codec.decode(protocol, input)).getMessage());
        }
        assertThrows(IllegalArgumentException.class, () -> codec.encode(protocol, Map.of("vv", "é")));
    }

    @Test
    void overlongInputsAreRejectedWithoutPartialResultsAndCodecRemainsReusable() {
        Protocol protocol = protocol(List.of(new Protocol.Field("v", Protocol.FieldType.TOKEN, false)), 4096);
        for (String input : List.of("x".repeat(4097), "x".repeat(1_048_576), "界".repeat(65_536))) {
            assertEquals("Protocol payload is empty or exceeds its byte budget", assertThrows(IllegalArgumentException.class,
                    () -> codec.decode(protocol, input)).getMessage());
            assertEquals(Map.of("v", "ok"), codec.decode(protocol, codec.encode(protocol, Map.of("v", "ok"))));
        }
    }

    private static Protocol protocol(List<Protocol.Field> fields, int budget) {
        return new Protocol(new DesignMetadata(new DesignId("test:payload"), 1, "1.0.0", new UUID(0, 1),
                "boundaries", List.of(), "", new DesignPermissions(true, true, Set.of())), fields, budget);
    }
}
