package dev.stargenesis.paper;

import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.sim.*;
import dev.stargenesis.internal.jackson.databind.ObjectMapper;
import java.nio.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

public final class ProtocolPayloadCorpusProbe {
    private static final UUID A = new UUID(0, 1), B = new UUID(0, 2), ID = new UUID(0, 3);
    private static final String PROTOCOL = "genesis:protocol";
    public static void main(String[] args) throws Exception {
        var cases = new LinkedHashMap<String, String>();
        cases.put("null", null);
        String[] simple = {"", " ", "\n\t\u2003", "a\u0000b", "a\rb", "a\u001fb", "\u007f", "\u0085", "?", "\ufffd",
                "a\ud800b", "a\udc00b", "\udc00\ud800", "\ud800\ud800\udc00", "\ud800\udc00\udc00", "🚀界é\n\t"};
        for (int i = 0; i < simple.length; i++) cases.put("simple-" + i, simple[i]);
        String[] symbols = {"a", "é", "界", "🚀", "\ud800\udc00", "\udbff\udfff", "aé界🚀"};
        for (int i = 0; i < symbols.length; i++) for (int bytes : new int[]{4095, 4096, 4097}) {
            String value = symbols[i].repeat(bytes / symbols[i].getBytes(StandardCharsets.UTF_8).length);
            cases.put("boundary-" + i + "-" + bytes, value + "x".repeat(bytes - value.getBytes(StandardCharsets.UTF_8).length));
        }
        for (String bad : List.of("\ud800", "\udc00", "\udc00\ud800")) for (int position : new int[]{0, 2048, 4095})
            cases.put("malformed-" + (int) bad.charAt(0) + "-" + bad.length() + "-" + position,
                    "x".repeat(position) + bad + "x".repeat(4096 - position - bad.length() > 0 ? 4096 - position - bad.length() : 0));
        Random random = new Random(0x51a7c0deL);
        for (int i = 0; i < 48; i++) {
            var value = new StringBuilder();
            for (int j = 0; j < 32; j++) {
                int point;
                do { point = random.nextInt(0x110000); } while (point < 32 || point >= 0xd800 && point <= 0xdfff);
                value.appendCodePoint(point);
            }
            int bytes = value.toString().getBytes(StandardCharsets.UTF_8).length;
            cases.put("scalars-" + i, value + "x".repeat(4095 + i % 3 - bytes));
        }
        var json = new ObjectMapper();
        var encoder = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try (var out = Files.newBufferedWriter(Path.of(args[0]), StandardOpenOption.CREATE_NEW)) {
            for (var entry : cases.entrySet()) {
                String payload = entry.getValue();
                var row = new LinkedHashMap<String, Object>();
                row.put("case", entry.getKey());
                boolean expected = false;
                try {
                    expected = payload != null && !payload.isBlank() && encoder.encode(CharBuffer.wrap(payload)).remaining() <= 4096
                            && payload.chars().noneMatch(c -> c < 32 && c != '\n' && c != '\t');
                } catch (CharacterCodingException malformed) { }
                row.put("expected", expected);
                if (payload != null) {
                    var units = ByteBuffer.allocate(payload.length() * 2);
                    for (char c : payload.toCharArray()) units.putChar(c);
                    row.put("utf16_sha256", sha(units.array()));
                }
                try {
                    var hub = new ProtocolMailboxHub(Set.of(new AgentId(A), new AgentId(B)),
                            Map.of(new AgentId(A), Set.of(PROTOCOL), new AgentId(B), Set.of(PROTOCOL)));
                    var message = hub.send(new AgentId(A), new AgentId(B), PROTOCOL, payload, 10).message();
                    var mailbox = ProtocolMailboxCheckpointCodec.encode(hub.checkpoint());
                    var inbox = new ProtocolInboxCheckpoint(B, List.of(new ProtocolInboxEntry(message, "sender", ID)), Map.of(ID, 11_000L));
                    var inboxBytes = ProtocolInboxCheckpointCodec.encode(inbox);
                    row.put("message_accepted", true); row.put("mailbox_sha256", sha(mailbox)); row.put("inbox_sha256", sha(inboxBytes));
                    row.put("mailbox_lossless", hub.checkpoint().equals(ProtocolMailboxCheckpointCodec.decode(mailbox)));
                    row.put("inbox_lossless", inbox.equals(ProtocolInboxCheckpointCodec.decode(inboxBytes, B)));
                } catch (IllegalArgumentException rejected) { row.put("message_accepted", false); row.put("message_error", rejected.getMessage()); }
                try {
                    var packet = new ProtocolRelayPacket("a", "b", ID, A, "sender", B, PROTOCOL, payload, 1_000, 11_000);
                    byte[] wire = ProtocolRelayPacketCodec.encode(packet, new byte[32]);
                    row.put("relay_accepted", true); row.put("relay_sha256", sha(wire));
                    row.put("relay_lossless", packet.equals(ProtocolRelayPacketCodec.decode(wire, new byte[32], "b", Set.of("a"), 1_000)));
                } catch (IllegalArgumentException rejected) { row.put("relay_accepted", false); row.put("relay_error", rejected.getMessage()); }
                out.write(json.writeValueAsString(row)); out.newLine();
            }
        }
        System.out.println("cases=" + cases.size());
    }
    private static String sha(byte[] value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
    }
}
