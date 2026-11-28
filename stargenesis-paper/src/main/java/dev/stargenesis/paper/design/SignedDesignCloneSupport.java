package dev.stargenesis.paper.design;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.api.design.DesignPermissions;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.SignedDesignCodec;

import java.util.Set;
import java.util.UUID;

/** Shared signed-source licensing and provenance for explicit private editor copies. */
final class SignedDesignCloneSupport {
    private SignedDesignCloneSupport() { }

    static DesignMetadata privateCopy(UUID owner, DesignId targetId, SignedDesignCodec.ImportedDesign verified) {
        requireCloneLicense(owner, verified);
        var original = verified.document().metadata();
        String provenance = "signed-clone:" + verified.publisherKeyId() + ":" + original.author()
                + ":" + original.id().value() + "@" + original.version() + "#" + verified.documentHash();
        return new DesignMetadata(targetId, DesignCodec.SCHEMA_VERSION, "1.0.0", owner,
                provenance, original.dependencies(), "", new DesignPermissions(false, false, Set.of()));
    }

    static void requireCloneLicense(UUID owner, SignedDesignCodec.ImportedDesign verified) {
        var original = verified.document().metadata();
        var permissions = original.permissions();
        if (!permissions.publicRead() && !permissions.mayEdit(owner, original.author()))
            throw new SecurityException("Signed design does not grant this player read access");
        if (!original.author().equals(owner) && !permissions.allowClone())
            throw new SecurityException("Signed design author has not allowed cloning");
    }
}
