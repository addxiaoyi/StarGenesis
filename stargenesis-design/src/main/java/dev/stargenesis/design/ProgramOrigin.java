package dev.stargenesis.design;

import dev.stargenesis.api.design.DesignDependency;
import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.design.DesignMetadata;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Historical source declaration for an editable compiled copy, not a signature on that copy. */
public record ProgramOrigin(String publisherKeyId, UUID author, DesignId id, String version,
                            String hash, String compiler, List<DesignDependency> dependencies) {
    public ProgramOrigin {
        if (publisherKeyId == null || !publisherKeyId.matches("[a-z0-9][a-z0-9_.:-]{0,63}"))
            throw new IllegalArgumentException("Invalid source publisher key ID");
        Objects.requireNonNull(author, "author");
        Objects.requireNonNull(id, "id");
        DesignMetadata.requireVersion(version);
        if (hash == null || !hash.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("Invalid source program SHA-256");
        if (!ProgramCompiler.IDENTITY.equals(compiler))
            throw new IllegalArgumentException("Unsupported program compiler identity");
        dependencies = List.copyOf(dependencies);
        if (dependencies.size() > 64 || dependencies.stream().map(DesignDependency::id).distinct().count() != dependencies.size())
            throw new IllegalArgumentException("Duplicate or excessive source dependencies");
    }
}
