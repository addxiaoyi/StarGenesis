package dev.stargenesis.integrations;

import java.util.Objects;

/** Explicit migration under the saga lock. It has no provider and cannot query or move assets. */
public final class SettlementBindingMigrationCoordinator {
    private final SettlementBindingMigrationAuthorizer authorizer;
    private final SettlementSagaRepository repository;

    public SettlementBindingMigrationCoordinator(SettlementBindingMigrationAuthorizer authorizer,
                                                  SettlementSagaRepository repository) {
        this.authorizer = Objects.requireNonNull(authorizer, "authorizer");
        this.repository = Objects.requireNonNull(repository, "repository");
    }

    public SettlementBindingMigration migrate(SettlementBindingMigrationRequest request, long logicalTick) {
        Objects.requireNonNull(request, "request");
        if (logicalTick < 0) throw new IllegalArgumentException("Negative settlement migration tick");
        return repository.withExclusiveSaga(request.sagaId(), () -> {
            var existing = repository.bindingMigration(request.sagaId());
            if (existing.isPresent()) {
                var saved = existing.orElseThrow();
                if (!saved.request().equals(request)) throw new IllegalStateException("Settlement binding migration already committed");
                authorize(saved.source(), request, logicalTick);
                return saved;
            }
            var source = repository.bindingMigrationSource(request.sagaId())
                    .orElseThrow(() -> new IllegalArgumentException("Settlement saga does not exist"));
            request.requireMatches(source);
            if (!source.reviews().isEmpty() && logicalTick < source.reviews().getLast().logicalTick())
                throw new IllegalArgumentException("Settlement migration clock moved backwards");
            var grant = authorize(source, request, logicalTick);
            return repository.commitBindingMigration(new SettlementBindingMigration(1, request, source, grant, logicalTick));
        });
    }

    private SettlementBindingMigrationAuthorizer.Authorization authorize(SettlementBindingMigrationSource source,
                                                                           SettlementBindingMigrationRequest request, long tick) {
        try {
            var grant = Objects.requireNonNull(authorizer.authorize(source, request, tick), "migration authorization");
            if (!authorizer.verify(source, request, grant, tick))
                throw new SecurityException("Settlement migration authorization withdrawn or replaced");
            return grant;
        } catch (RuntimeException | LinkageError unavailable) {
            throw new SecurityException("Settlement migration authorization unavailable", unavailable);
        }
    }
}
