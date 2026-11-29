import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.DesignValidationException;
import dev.stargenesis.internal.jackson.databind.ObjectMapper;
import java.io.BufferedWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** Differential budget oracle: the JDK encoder decides size; UTF-16 bytes identify malformed input exactly. */
public final class Utf8BudgetProbe {
    private final Method budget;
    private final ObjectMapper json = new ObjectMapper();
    private final BufferedWriter output;
    private int cases, accepted, rejected;

    private Utf8BudgetProbe(Path destination) throws Exception {
        budget = DesignCodec.class.getDeclaredMethod("requireDocumentBudget", String.class);
        budget.setAccessible(true);
        output = Files.newBufferedWriter(destination, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
    }

    public static void main(String[] args) throws Exception {
        var probe = new Utf8BudgetProbe(Path.of(args[0]));
        try { probe.verify(); } finally { probe.output.close(); }
        System.out.println(probe.json.writeValueAsString(Map.of("cases", probe.cases,
                "accepted", probe.accepted, "rejected", probe.rejected,
                "oracle", "String.getBytes(StandardCharsets.UTF_8).length; null rejected",
                "java", System.getProperty("java.version"))));
    }

    private void verify() throws Exception {
        check("null", null); check("empty", "");
        int limit = DesignCodec.MAX_DOCUMENT_BYTES;
        for (int size : new int[]{limit / 3 - 1, limit / 3, limit / 3 + 1, limit - 1, limit, limit + 1})
            check("ascii-" + size, "a".repeat(size));
        String[] symbols = {"\u0000", "\u007f", "\u0080", "\u07ff", "\u0800", "\ud7ff", "\ue000", "\uffff",
                "\ud800\udc00", "\udbff\udfff", "\ud800", "\udbff", "\udc00", "\udfff",
                "é\ud800界", "\ud800\ud800\udc00", "\udc00\ud800", "\ud800a\udc00", "🚀界éa"};
        for (int index = 0; index < symbols.length; index++) {
            String symbol = symbols[index];
            boundary("symbol-" + index, symbol.repeat(300), index % 3);
            for (int size : new int[]{limit / 3 - 1, limit / 3, limit / 3 + 1}) {
                String dense = symbol.repeat((size + symbol.length() - 1) / symbol.length()).substring(0, size);
                check("cutoff-" + index + "-" + size, dense);
            }
            int count = (limit - 4) / symbol.getBytes(StandardCharsets.UTF_8).length;
            String dense = symbol.repeat(count);
            // Malformed endpoints can form valid pairs between repetitions.
            while (dense.getBytes(StandardCharsets.UTF_8).length >= limit)
                dense = dense.substring(0, dense.length() / 2);
            boundary("dense-" + index, dense, (index + 1) % 3);
        }
        // Every UTF-16 code unit appears, including all unpaired surrogate values.
        for (int first = 0; first < 65536; first += 1024) {
            var text = new StringBuilder();
            for (int unit = first; unit < first + 1024; unit++) text.append((char) unit).append('x');
            boundary("all-units-" + first, text.toString(), first / 1024 % 3);
        }
        var random = new Random(0x5a17c0deL);
        for (int example = 0; example < 48; example++) {
            var text = new StringBuilder();
            for (int unit = 0; unit < 16384; unit++) text.append((char) random.nextInt(65536));
            boundary("random-" + example, text.toString(), example % 3);
        }
    }

    private void boundary(String name, String payload, int position) throws Exception {
        int bytes = payload.getBytes(StandardCharsets.UTF_8).length;
        for (int delta : new int[]{-1, 0, 1}) {
            int padding = DesignCodec.MAX_DOCUMENT_BYTES + delta - bytes;
            if (padding < 0) throw new AssertionError("Payload is too large: " + name);
            int prefix = position == 0 ? 0 : position == 1 ? padding : padding / 2;
            check(name + "/" + delta, " ".repeat(prefix) + payload + " ".repeat(padding - prefix));
        }
    }

    private void check(String name, String input) throws Exception {
        Integer bytes = input == null ? null : input.getBytes(StandardCharsets.UTF_8).length;
        boolean expected = bytes != null && bytes <= DesignCodec.MAX_DOCUMENT_BYTES;
        boolean actual = true;
        String error = null;
        try { budget.invoke(null, input); }
        catch (InvocationTargetException failure) {
            if (!(failure.getCause() instanceof DesignValidationException invalid)) throw failure;
            actual = false; error = invalid.getMessage();
            if (!"Document exceeds UTF-8 byte budget".equals(error)) throw new AssertionError(error);
        }
        if (actual != expected) throw new AssertionError(name + ": expected " + expected + ", got " + actual);
        var row = new LinkedHashMap<String, Object>();
        row.put("name", name); row.put("utf16_units", input == null ? null : input.length());
        row.put("utf8_bytes", bytes); row.put("expected", expected); row.put("accepted", actual); row.put("error", error);
        if (input != null) {
            byte[] units = new byte[input.length() * 2];
            for (int index = 0; index < input.length(); index++) {
                units[2 * index] = (byte) (input.charAt(index) >>> 8);
                units[2 * index + 1] = (byte) input.charAt(index);
            }
            row.put("utf16be_sha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(units)));
        }
        output.write(json.writeValueAsString(row)); output.newLine();
        cases++; if (actual) accepted++; else rejected++;
    }
}
