package dev.stargenesis.api.sim;

import java.util.regex.Pattern;

/** world:tick:sequence is the stable simulation evidence key, separate from real transactions. */
public record EvidenceId(String world, long tick, int sequence) {
    private static final Pattern WORLD_ID = Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");

    public EvidenceId {
        if (world == null || !WORLD_ID.matcher(world).matches() || tick < 0 || sequence < 0)
            throw new IllegalArgumentException("Invalid evidence ID");
    }
    @Override public String toString() { return "sg:v1:" + world + ":" + tick + ":" + sequence; }
}
