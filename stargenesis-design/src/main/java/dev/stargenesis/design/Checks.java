package dev.stargenesis.design;

import java.util.Collection;
import java.util.Objects;
import java.util.function.Function;

final class Checks {
    private Checks() { }
    static String token(String value) {
        if (value == null || value.isEmpty() || value.length() > 64
                || value.charAt(0) < 'a' || value.charAt(0) > 'z') fail("Invalid bounded token");
        for (int index = 1; index < value.length(); index++) {
            char current = value.charAt(index);
            if (!(current >= 'a' && current <= 'z') && !(current >= '0' && current <= '9')
                    && current != '_' && current != ':' && current != '-') fail("Invalid bounded token");
        }
        return value;
    }
    static void range(long value, long min, long max, String label) {
        if (value < min || value > max) fail(label + " outside " + min + ".." + max);
    }
    static <T> void unique(Collection<T> values, Function<T, ?> key, String label) {
        if (values.stream().map(key).distinct().count() != values.size()) fail("Duplicate " + label);
    }
    static void metadata(dev.stargenesis.api.design.DesignMetadata metadata) {
        Objects.requireNonNull(metadata, "metadata");
        if (metadata.schemaVersion() != DesignCodec.SCHEMA_VERSION) fail("Unsupported schemaVersion");
    }
    static void fail(String message) { throw new IllegalArgumentException(message); }
}
