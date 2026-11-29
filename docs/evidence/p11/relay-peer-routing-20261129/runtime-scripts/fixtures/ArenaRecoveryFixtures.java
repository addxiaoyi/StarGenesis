package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignDependency;
import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.api.design.DesignPermissions;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.DesignExchange;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Offline test inputs only. Decisions are produced by the running server's approve/reject commands. */
public final class ArenaRecoveryFixtures {
    public static void main(String[] args) throws Exception {
        Path data = Path.of(args[0]);
        Path fixtures = Path.of(args[1]);
        UUID author = UUID.fromString(args[2]);
        UUID editor = UUID.fromString(args[3]);
        Files.createDirectories(fixtures);
        DesignCodec codec = new DesignCodec();
        ArenaRuleset starter;
        try (var input = ArenaRecoveryFixtures.class.getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            starter = (ArenaRuleset) codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
        var releases = new PublishedDesignStore(data.resolve("published-designs"), codec);
        var queue = new ArenaReviewQueue(data, codec, releases);
        var publicUse = new DesignPermissions(true, true, Set.of());
        var sharedUse = new DesignPermissions(true, true, Set.of(editor));
        ArenaRuleset dependency = arena(codec, starter, author, "dependency", "1.0.0", publicUse, List.of());
        ArenaRuleset shared = arena(codec, starter, author, "acl", "1.0.0", sharedUse, List.of());
        // Known published prerequisites, not claims about the review path of these baseline releases.
        releases.publish(dependency, author);
        releases.publish(shared, author);
        ArenaRuleset success = arena(codec, starter, author, "success", "1.0.0", publicUse, List.of());
        ArenaRuleset dependent = arena(codec, starter, author, "dependent", "1.0.0", publicUse,
                List.of(new DesignDependency(dependency.metadata().id(), dependency.metadata().version(),
                        dependency.metadata().hash())));
        ArenaRuleset pendingEditor = arena(codec, starter, author, "acl", "1.0.2", sharedUse, List.of());
        ArenaRuleset revoked = arena(codec, starter, author, "acl", "1.0.1", publicUse, List.of());
        // The editor UI cannot open another author's saved draft. Seed this submission through the
        // production queue API, with the real editor actor and current ACL, before starting Java.
        queue.submit(pendingEditor, editor);
        var authorKey = DesignExchange.newSigningKey();
        var exchange = new DesignExchange(codec);
        Files.writeString(fixtures.resolve("author-public-key.txt"),
                Base64.getEncoder().encodeToString(authorKey.getPublic().getEncoded()));
        ArenaRuleset[] documents = {success, dependent, pendingEditor, revoked, dependency, shared};
        String[] names = {"success", "dependent", "acl", "revoked", "dependency", "shared"};
        for (int i = 0; i < documents.length; i++) {
            String json = codec.write(documents[i]);
            Files.writeString(fixtures.resolve(names[i] + ".json"), json);
            if (i == 0 || i == 1 || i == 3)
                Files.write(fixtures.resolve(names[i] + ".sgdesign"), exchange.sign(json, authorKey).encode());
        }
        if (args.length > 4 && args[4].equals("review-paths")) {
            for (String name : List.of("paths-published", "paths-rejected", "paths-fresh", "paths-new")) {
                String json = codec.write(arena(codec, starter, author, name, "1.0.0", publicUse, List.of()));
                Files.writeString(fixtures.resolve(name + ".json"), json);
                Files.write(fixtures.resolve(name + ".sgdesign"), exchange.sign(json, authorKey).encode());
            }
        }
    }

    private static ArenaRuleset arena(DesignCodec codec, ArenaRuleset starter, UUID author, String name,
                                      String version, DesignPermissions permissions,
                                      List<DesignDependency> dependencies) {
        var metadata = new DesignMetadata(new DesignId("recovery:" + name), 2, version, author,
                "genesis:recovery-runtime-fixture", dependencies, "", permissions);
        var candidate = new ArenaRuleset(metadata, starter.width(), starter.height(), starter.durationSteps(),
                starter.unitBudget(), starter.layout(), starter.victory());
        return (ArenaRuleset) codec.load(codec.writeEdited(candidate, author));
    }
}
