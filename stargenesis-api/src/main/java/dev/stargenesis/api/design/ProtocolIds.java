package dev.stargenesis.api.design;

/** Shared protocol envelope identifier contract, including the persisted and wire byte limit. */
public final class ProtocolIds {
    public static final int MAX_BYTES = 127;

    private ProtocolIds() { }

    /** ASCII namespace:path; preserves the envelope syntax, which is less strict than DesignId. */
    public static boolean isValid(String value) {
        if (value == null || value.length() < 3 || value.length() > MAX_BYTES) return false;
        int separator = value.indexOf(':');
        int pathLength = value.length() - separator - 1;
        if (separator < 1 || separator > 32 || pathLength < 1 || pathLength > 95
                || !lowercase(value.charAt(0)) || !alphanumeric(value.charAt(separator + 1))) return false;
        for (int index = 1; index < separator; index++) {
            char current = value.charAt(index);
            if (!alphanumeric(current) && current != '_' && current != '-') return false;
        }
        for (int index = separator + 2; index < value.length(); index++) {
            char current = value.charAt(index);
            if (!alphanumeric(current) && current != '_' && current != '-' && current != '.' && current != '/')
                return false;
        }
        return true;
    }

    private static boolean lowercase(char value) { return value >= 'a' && value <= 'z'; }
    private static boolean alphanumeric(char value) { return lowercase(value) || value >= '0' && value <= '9'; }
}
