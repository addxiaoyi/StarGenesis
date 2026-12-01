package dev.stargenesis.paper;

import java.util.Objects;
import java.util.UUID;

/** Carries the originating session's authorization into the arena storage worker. */
record ArenaCommandActor(UUID id, Runnable authorization) {
    ArenaCommandActor {
        Objects.requireNonNull(id, "actor");
        Objects.requireNonNull(authorization, "authorization");
    }

    /** Authenticated peers and internal callers supply their own admission authorization. */
    static ArenaCommandActor trusted(UUID id) { return new ArenaCommandActor(id, () -> { }); }

    void authorize() { authorization.run(); }
}
