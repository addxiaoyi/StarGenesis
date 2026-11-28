package dev.stargenesis.integrations;

import java.util.Objects;

/** Immutable audit of a one-time legacy binding. It does not advance the saga or authorize assets. */
public record SettlementBindingMigration(int schemaVersion, SettlementBindingMigrationRequest request,
                                         SettlementBindingMigrationSource source,
                                         SettlementBindingMigrationAuthorizer.Authorization authorization, long logicalTick) {
    public SettlementBindingMigration {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(authorization, "authorization");
        request.requireMatches(source);
        if (schemaVersion != 1 || logicalTick < 0
                || !source.reviews().isEmpty() && logicalTick < source.reviews().getLast().logicalTick())
            throw new IllegalArgumentException("Invalid settlement migration schema or clock");
    }
}
