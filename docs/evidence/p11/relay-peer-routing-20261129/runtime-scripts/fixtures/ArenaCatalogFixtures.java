package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.api.design.DesignPermissions;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.DesignCodec;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Baseline catalog inputs only; the runtime separately exercises signed publication and live ACL changes. */
public final class ArenaCatalogFixtures {
    public static void main(String[] args) throws Exception {
        DesignCodec codec = new DesignCodec();
        var releases = new PublishedDesignStore(Path.of(args[0]).resolve("published-designs"), codec);
        UUID author = UUID.fromString(args[1]), editor = UUID.fromString(args[2]);
        ArenaRuleset starter;
        try (var input = ArenaCatalogFixtures.class.getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            starter = (ArenaRuleset) codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
        var permissions = new DesignPermissions(true, true, Set.of(editor));
        for (int index = 0; index < 41; index++)
            releases.publish(rules(starter, author, "catalog:arena/" + String.format("%03d", index), "1.0.0", permissions), author);
        for (int patch = 0; patch < 13; patch++)
            releases.publish(rules(starter, author, "catalog:versioned", "1.0." + patch, permissions), author);
        var legacy = rules(starter, author, "catalog:legacy", "1.0.0", permissions).metadata();
        releases.publish(new ArenaRuleset(new DesignMetadata(legacy.id(), 1, legacy.version(), author, legacy.source(),
                List.of(), "", permissions), 16, 16, 1200, 4), author);
        System.out.println("Baseline catalog fixture: 55 releases; no review-path claim for these inputs.");
    }

    private static ArenaRuleset rules(ArenaRuleset starter, UUID author, String id, String version, DesignPermissions permissions) {
        var metadata = new DesignMetadata(new DesignId(id), 2, version, author, "genesis:catalog-runtime-fixture",
                List.of(), "", permissions);
        return new ArenaRuleset(metadata, starter.width(), starter.height(), starter.durationSteps(), starter.unitBudget(),
                starter.layout(), starter.victory());
    }
}
