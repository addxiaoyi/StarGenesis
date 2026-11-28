package dev.stargenesis.paper.design;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.SignedDesignCodec;
import dev.stargenesis.paper.arena.ArenaRulesetStore;

import java.io.IOException;
import java.util.Objects;
import java.util.UUID;

/** Copies a licensed signed ruleset into a private draft, retaining ordinary publication review. */
final class SignedArenaImportService {
    private final Source imports;
    private final Destination arenas;

    SignedArenaImportService(SignedDesignPackageStore imports, ArenaRulesetStore arenas) {
        this(imports::loadVerified, copy -> arenas.saveDraft(copy.metadata().author(), copy, ""));
    }
    SignedArenaImportService(Source imports, Destination arenas) {
        this.imports = Objects.requireNonNull(imports); this.arenas = Objects.requireNonNull(arenas);
    }

    ArenaRuleset cloneArena(UUID owner, DesignId sourceId, DesignId targetId) throws IOException {
        Objects.requireNonNull(owner, "owner"); Objects.requireNonNull(sourceId, "sourceId"); Objects.requireNonNull(targetId, "targetId");
        if (sourceId.equals(targetId)) throw new IllegalArgumentException("Clone must use a new design ID");
        // Only the immutable source snapshot crosses stores; never nest their directory locks.
        var verified = imports.load(owner, sourceId);
        if (!(verified.document() instanceof ArenaRuleset source))
            throw new IOException("Only signed Arena rulesets can enter the Arena draft editor");
        var metadata = SignedDesignCloneSupport.privateCopy(owner, targetId, verified);
        // Dependencies remain declarations in an editable draft. The existing publication path
        // resolves exact pins and licenses at submission and again at independent approval.
        return arenas.create(new ArenaRuleset(metadata, source.width(), source.height(), source.durationSteps(), source.unitBudget()));
    }

    @FunctionalInterface interface Source { SignedDesignCodec.ImportedDesign load(UUID owner, DesignId id) throws IOException; }
    @FunctionalInterface interface Destination { ArenaRuleset create(ArenaRuleset copy) throws IOException; }
}
