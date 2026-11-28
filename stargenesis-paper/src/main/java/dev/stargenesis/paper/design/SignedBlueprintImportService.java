package dev.stargenesis.paper.design;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.api.design.DesignPermissions;
import dev.stargenesis.design.Blueprint;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.SignedDesignCodec;
import dev.stargenesis.paper.blueprint.BlueprintStore;

import java.io.IOException;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Explicitly copies a licensed signed blueprint into the player's ordinary private editor store. */
final class SignedBlueprintImportService {
    private final Source imports;
    private final Destination blueprints;

    SignedBlueprintImportService(SignedDesignPackageStore imports, BlueprintStore blueprints) {
        this(imports::loadVerified, copy -> blueprints.save(copy.metadata().author(), copy, ""));
    }

    SignedBlueprintImportService(Source imports, Destination blueprints) {
        this.imports = Objects.requireNonNull(imports);
        this.blueprints = Objects.requireNonNull(blueprints);
    }

    Blueprint cloneBlueprint(UUID owner, DesignId sourceId, DesignId targetId) throws IOException {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(sourceId, "sourceId");
        Objects.requireNonNull(targetId, "targetId");
        if (sourceId.equals(targetId)) throw new IllegalArgumentException("Clone must use a new design ID");
        // Release the import directory lock before entering the blueprint store. Trust and license
        // are snapshots: this operation does not hold an atomic publisher revocation lease.
        var verified = imports.load(owner, sourceId);
        if (!(verified.document() instanceof Blueprint source))
            throw new IOException("Only signed blueprints can enter the blueprint editor");
        var original = source.metadata();
        var permissions = original.permissions();
        if (!permissions.publicRead() && !permissions.mayEdit(owner, original.author()))
            throw new SecurityException("Signed blueprint does not grant this player read access");
        if (!original.author().equals(owner) && !permissions.allowClone())
            throw new SecurityException("Signed blueprint author has not allowed cloning");
        String provenance = "signed-clone:" + verified.publisherKeyId() + ":" + original.author()
                + ":" + original.id().value() + "@" + original.version() + "#" + verified.documentHash();
        var metadata = new DesignMetadata(targetId, DesignCodec.SCHEMA_VERSION, "1.0.0", owner,
                provenance, original.dependencies(), "", new DesignPermissions(false, false, Set.of()));
        // The destination performs its usual create-only CAS, quota, validation and atomic write.
        // Dependency pins are preserved as declarations; no dependency is fetched or activated.
        return blueprints.create(new Blueprint(metadata, source.components(), source.connections()));
    }

    @FunctionalInterface interface Source {
        SignedDesignCodec.ImportedDesign load(UUID owner, DesignId id) throws IOException;
    }
    @FunctionalInterface interface Destination { Blueprint create(Blueprint copy) throws IOException; }
}
