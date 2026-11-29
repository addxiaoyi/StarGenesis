package dev.stargenesis.api.design;

import java.util.Objects;

/** Stable namespace:path identifier; never a filesystem path. */
public record DesignId(String value) implements Comparable<DesignId> {
    public DesignId {
        Objects.requireNonNull(value, "value");
        if (!valid(value)) throw new IllegalArgumentException("Invalid design ID");
    }

    private static boolean valid(String value) {
        int length = value.length();
        if (length < 3 || length > 128) return false;
        int separator = value.indexOf(':');
        int pathLength = length - separator - 1;
        if (separator < 1 || separator > 32 || pathLength < 1 || pathLength > 95
                || !lowercase(value.charAt(0)) || !alphanumeric(value.charAt(separator + 1))
                || value.charAt(length - 1) == '/') return false;
        for (int index = 1; index < separator; index++) {
            char current = value.charAt(index);
            if (!alphanumeric(current) && current != '_' && current != '-') return false;
        }
        for (int index = separator + 2; index < length; index++) {
            char current = value.charAt(index);
            if (!alphanumeric(current) && current != '_' && current != '-' && current != '/' && current != '.')
                return false;
            if (current == '.' && value.charAt(index - 1) == '.') return false;
        }
        return true;
    }

    private static boolean lowercase(char value) { return value >= 'a' && value <= 'z'; }
    private static boolean alphanumeric(char value) { return lowercase(value) || value >= '0' && value <= '9'; }
    @Override public int compareTo(DesignId other) { return value.compareTo(other.value); }
}
