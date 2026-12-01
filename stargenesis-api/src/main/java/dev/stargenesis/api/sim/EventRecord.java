package dev.stargenesis.api.sim;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
public record EventRecord(EvidenceId evidenceId, String type, Map<String, String> data) {
    private static final Pattern EVENT_TYPE = Pattern.compile("[a-z][a-z0-9_.-]{0,63}");

    public EventRecord {
        Objects.requireNonNull(evidenceId);
        if (type == null || !EVENT_TYPE.matcher(type).matches()) throw new IllegalArgumentException("Invalid event type");
        data = Map.copyOf(data);
        if (data.size() > 32) throw new IllegalArgumentException("Unbounded event payload");
        for (Map.Entry<String, String> entry : data.entrySet()) {
            if (entry.getKey().length() > 64 || entry.getValue().length() > 512)
                throw new IllegalArgumentException("Unbounded event payload");
        }
    }
}
