package dev.stargenesis.sim;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

public record FactorySnapshot(String worldId, long tick, List<FactoryWorld.Order> orders,
                              Map<String, Map<String, Long>> balances, String stateHash) {
    private static final Pattern WORLD_ID = Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");

    public FactorySnapshot {
        if (worldId == null || !WORLD_ID.matcher(worldId).matches() || tick < 0
                || stateHash == null || !stateHash.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid factory snapshot metadata");
        }
        orders = List.copyOf(Objects.requireNonNull(orders, "orders"));
        balances = Objects.requireNonNull(balances, "balances").entrySet().stream()
                .collect(java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getKey,
                        entry -> Map.copyOf(entry.getValue())));
    }
}
