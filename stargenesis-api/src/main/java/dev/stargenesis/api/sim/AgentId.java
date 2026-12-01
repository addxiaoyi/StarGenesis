package dev.stargenesis.api.sim;
import java.util.Objects;
import java.util.UUID;
public record AgentId(UUID value) implements Comparable<AgentId> {
    public AgentId { Objects.requireNonNull(value); }
    /** Canonical UUID text order, compared directly through its unsigned bit fields. */
    @Override public int compareTo(AgentId other) {
        int most = Long.compareUnsigned(value.getMostSignificantBits(), other.value.getMostSignificantBits());
        return most != 0 ? most
                : Long.compareUnsigned(value.getLeastSignificantBits(), other.value.getLeastSignificantBits());
    }
}
