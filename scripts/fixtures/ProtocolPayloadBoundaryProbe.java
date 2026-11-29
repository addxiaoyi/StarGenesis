package dev.stargenesis.paper;

import com.sun.management.ThreadMXBean;
import dev.stargenesis.api.design.*;
import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.design.*;
import dev.stargenesis.sim.*;
import dev.stargenesis.internal.jackson.databind.ObjectMapper;
import dev.stargenesis.internal.jackson.databind.SerializationFeature;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Compile once against the baseline plugin; compare typed payloads and their complete message envelopes. */
public final class ProtocolPayloadBoundaryProbe {
    private static final UUID SENDER = new UUID(0, 81), RECIPIENT = new UUID(0, 82);
    private static final ProtocolPayloadCodec CODEC = new ProtocolPayloadCodec();
    private static volatile Object sink;

    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "verify" -> verify(Path.of(args[1]));
            case "limited" -> limited();
            case "measure" -> measure();
            default -> throw new IllegalArgumentException("verify OUTPUT | limited | measure");
        }
    }

    private static void verify(Path output) throws Exception {
        Files.createDirectory(output);
        List<Case> cases = new ArrayList<>();
        List<Protocol.Field> optional = List.of(field("boolean", Protocol.FieldType.BOOLEAN),
                field("integer", Protocol.FieldType.INTEGER), field("position", Protocol.FieldType.POSITION),
                field("resource", Protocol.FieldType.RESOURCE_ID), field("token", Protocol.FieldType.TOKEN));
        String[] values = {"true", Long.toString(Long.MIN_VALUE), "-30000:30000", "genesis:crystal", "value_A-9"};
        for (int mask = 1; mask < 32; mask++) {
            Map<String, String> selected = new LinkedHashMap<>();
            for (int i = 4; i >= 0; i--) if ((mask & (1 << i)) != 0) selected.put(optional.get(i).name(), values[i]);
            cases.add(new Case("subset-" + mask, protocol(optional, 4096), selected, null));
        }
        for (Protocol.FieldType type : Protocol.FieldType.values()) {
            cases.add(new Case("empty-optional-" + type, protocol(List.of(field("v", type)), 4096), Map.of(), null));
        }
        cases.add(new Case("empty-required", protocol(List.of(new Protocol.Field("v", Protocol.FieldType.TOKEN, true)), 4096), Map.of(), null));
        values(cases, Protocol.FieldType.INTEGER, "0", "1", "-1", "9223372036854775807", "-9223372036854775808", "9223372036854775808", "-9223372036854775809", "-0", "01", "+1", "", "1.0");
        values(cases, Protocol.FieldType.BOOLEAN, "true", "false", "TRUE", "0", "");
        values(cases, Protocol.FieldType.POSITION, "0:0", "-0:0", "30000:-30000", "30001:0", "999999:0", "1000000:0", "00:0", "0:00", "0:0:0", "");
        values(cases, Protocol.FieldType.RESOURCE_ID, "genesis:crystal", "a".repeat(32) + ":" + "b".repeat(95), "a:a/b", "a:a/", "a:a..b", "a:é", "");
        values(cases, Protocol.FieldType.TOKEN, "A-1_ok", "x".repeat(128), "x".repeat(129), "a b", "&", "é", "界", "🚀", "\ud800", "");
        Protocol small = protocol(List.of(field("vv", Protocol.FieldType.TOKEN)), 16);
        cases.add(new Case("exact-16", small, Map.of("vv", "x".repeat(9)), null));
        cases.add(new Case("over-16", small, Map.of("vv", "x".repeat(10)), null));
        cases.add(new Case("utf8-over-16", small, null, "界".repeat(6)));
        List<Protocol.Field> large = new ArrayList<>(); Map<String, String> full = new LinkedHashMap<>();
        for (int i = 0; i < 32; i++) {
            String name = "f" + (i < 10 ? "0" : "") + i;
            large.add(field(name, Protocol.FieldType.TOKEN)); full.put(name, "x".repeat(i == 31 ? 88 : 118));
        }
        cases.add(new Case("empty-optional-32", protocol(large, 4096), Map.of(), null));
        cases.add(new Case("exact-4096", protocol(large, 4096), new LinkedHashMap<>(full), null));
        full.put("f31", full.get("f31") + "x");
        cases.add(new Case("over-4096", protocol(large, 4096), full, null));
        cases.add(new Case("maximum-name", protocol(List.of(field("a".repeat(64), Protocol.FieldType.TOKEN)), 4096), Map.of("a".repeat(64), "x".repeat(128)), null));
        String[] raw = {"", "1:v=2:ok", "01:v=2:ok", "0:=2:ok", "-1:v=2:ok", "9999:v=2:ok", "1:v=0:", "1:v=02:ok", "1:v=3:ok", "1:v=2:ok&", "1:v=2:ok&1:v=2:no", "1:x=2:ok", "1:v=1:é", "1:v=1:\ud800", "x".repeat(4097), "é".repeat(2049), "界".repeat(1366)};
        Protocol token = protocol(List.of(field("v", Protocol.FieldType.TOKEN)), 4096);
        for (int i = 0; i < raw.length; i++) cases.add(new Case("decode-" + i, token, null, raw[i]));
        DesignCodec designs = new DesignCodec();
        for (Case test : cases) {
            Map<String, Object> result = new TreeMap<>();
            result.put("name", test.name); result.put("protocol", designs.writeEdited(test.protocol, SENDER));
            result.put("mode", test.values == null ? "decode" : "encode");
            result.put("input", test.values == null ? test.raw : test.values);
            try {
                String payload = test.values == null ? test.raw : CODEC.encode(test.protocol, test.values);
                result.put("accepted", true); result.put("payload", payload);
                try { result.put("decoded", CODEC.decode(test.protocol, payload)); }
                catch (IllegalArgumentException failure) {
                    if (test.values == null) throw failure;
                    result.put("roundtrip_error", failure.getMessage());
                }
                result.put("valid_message", ProtocolMessage.isValidPayload(payload));
                if (ProtocolMessage.isValidPayload(payload) && result.containsKey("decoded")) transport(test, payload, result);
            } catch (IllegalArgumentException failure) {
                result.put("accepted", false); result.put("error", failure.getClass().getName() + ": " + failure.getMessage());
            }
            Files.write(output.resolve(test.name + ".json"), Json.MAPPER.writeValueAsBytes(result), StandardOpenOption.CREATE_NEW);
        }
        System.out.println("Verified " + cases.size() + " payload cases");
    }

    private static void transport(Case test, String payload, Map<String, Object> result) {
        AgentId sender = new AgentId(SENDER), recipient = new AgentId(RECIPIENT); String id = test.protocol.metadata().id().value();
        ProtocolMailboxHub hub = new ProtocolMailboxHub(Set.of(sender, recipient), Map.of(sender, Set.of(id), recipient, Set.of(id)));
        hub.send(sender, recipient, id, payload, 120);
        byte[] checkpoint = ProtocolMailboxCheckpointCodec.encode(hub.checkpoint());
        ProtocolMailboxHub restored = ProtocolMailboxHub.restore(ProtocolMailboxCheckpointCodec.decode(checkpoint));
        var pending = restored.pendingMessages(recipient);
        if (pending.size() != 1 || !CODEC.decode(test.protocol, pending.getFirst().payload()).equals(result.get("decoded"))) throw new AssertionError("Mailbox roundtrip");
        restored.acknowledgePersisted(recipient, pending);
        if (!restored.pendingMessages(recipient).isEmpty()) throw new AssertionError("Mailbox acknowledgement");
        byte[] secret = new byte[32]; Arrays.fill(secret, (byte) 0x51); // Public fixture key, never a server credential.
        var packet = new ProtocolRelayPacket("source", "target", new UUID(0, 83), SENDER, "PayloadProbe", RECIPIENT, id, payload, 1000, 121000);
        byte[] encoded = ProtocolRelayPacketCodec.encode(packet, secret);
        if (!packet.equals(ProtocolRelayPacketCodec.decode(encoded, secret, "target", Set.of("source"), 1000))) throw new AssertionError("Relay roundtrip");
        result.put("mailbox", checkpoint); result.put("acknowledged_mailbox", ProtocolMailboxCheckpointCodec.encode(restored.checkpoint()));
        result.put("relay", encoded);
    }

    private static void limited() {
        Protocol protocol = protocol(List.of(field("v", Protocol.FieldType.TOKEN)), 4096);
        String input = "x".repeat(16 * 1024 * 1024);
        System.out.println("input_ready=" + input.length());
        try { CODEC.decode(protocol, input); System.out.println("ACCEPTED"); }
        catch (IllegalArgumentException expected) { System.out.println("REJECTED:" + expected.getMessage()); }
        catch (OutOfMemoryError failure) { System.out.println("OUT_OF_MEMORY"); }
        sink = input;
    }

    private static void measure() throws Exception {
        Protocol protocol = protocol(List.of(field("v", Protocol.FieldType.TOKEN)), 4096);
        ThreadMXBean memory = (ThreadMXBean) ManagementFactory.getThreadMXBean(); memory.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        System.out.println(Json.MAPPER.writeValueAsString(Map.of("java", System.getProperty("java.version"), "warmup_ms", 400, "sample_ms", 200, "samples", 5)));
        for (var entry : Map.of("ascii-4097", "x".repeat(4097), "ascii-65536", "x".repeat(65536), "ascii-1048576", "x".repeat(1048576), "unicode-65536", "界".repeat(65536)).entrySet().stream().sorted(Map.Entry.comparingByKey()).toList()) {
            Runnable operation = () -> {
                try { CODEC.decode(protocol, entry.getValue()); throw new AssertionError("Accepted oversized payload"); }
                catch (IllegalArgumentException expected) { sink = expected; }
            };
            long start = System.nanoTime(); int warmup = 0;
            do { operation.run(); warmup++; } while (warmup < 64 || System.nanoTime() - start < 400_000_000L);
            for (int sample = 0; sample < 5; sample++) {
                long before = memory.getThreadAllocatedBytes(thread); start = System.nanoTime(); int count = 0;
                do { operation.run(); count++; } while (count < 16 || System.nanoTime() - start < 200_000_000L);
                long elapsed = System.nanoTime() - start, allocated = memory.getThreadAllocatedBytes(thread) - before;
                System.out.println(Json.MAPPER.writeValueAsString(Map.of("case", entry.getKey(), "sample", sample, "warmup_iterations", warmup,
                        "iterations", count, "elapsed_ns", elapsed, "allocated_bytes", allocated,
                        "ns_per_op", (double) elapsed / count, "bytes_per_op", (double) allocated / count)));
            }
        }
    }

    private static Protocol.Field field(String name, Protocol.FieldType type) { return new Protocol.Field(name, type, false); }
    private static void values(List<Case> cases, Protocol.FieldType type, String... values) {
        for (int i = 0; i < values.length; i++) cases.add(new Case(type + "-" + i, protocol(List.of(field("v", type)), 4096), Map.of("v", values[i]), null));
    }
    private static Protocol protocol(List<Protocol.Field> fields, int budget) {
        return new Protocol(new DesignMetadata(new DesignId("test:payload"), 1, "1.0.0", SENDER,
                "boundaries", List.of(), "", new DesignPermissions(true, true, Set.of())), fields, budget);
    }
    private record Case(String name, Protocol protocol, Map<String, String> values, String raw) { }
    private static final class Json {
        static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    }
}
