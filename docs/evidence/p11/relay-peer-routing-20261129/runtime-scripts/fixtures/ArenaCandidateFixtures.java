package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignDependency;
import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.api.design.DesignPermissions;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.ArenaRulesetValidator;
import dev.stargenesis.design.DesignCodec;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** Finite queue/dependency inputs; runtime separately submits and signs actual player/import candidates. */
public final class ArenaCandidateFixtures {
    public static void main(String[] args) throws Exception {
        Path data = Path.of(args[0]), output = Path.of(args[3]);
        UUID author = UUID.fromString(args[1]), editor = UUID.fromString(args[2]);
        DesignCodec codec = new DesignCodec();
        var releases = new PublishedDesignStore(data.resolve("published-designs"), codec);
        var queue = new ArenaReviewQueue(data, codec, releases, new ArenaReviewTrustFileStore(data));
        ArenaRuleset starter;
        try (var input = ArenaCandidateFixtures.class.getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            starter = (ArenaRuleset) codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
        var permissions = new DesignPermissions(true, true, Set.of(editor));
        var dependencies = new ArrayList<DesignDependency>();
        for (int index = 0; index < 64; index++) {
            var meta = metadata(author, "candidate:source/" + index, 2, permissions, List.of());
            var published = releases.publish(withMetadata(starter, meta), author);
            var m = published.metadata();
            dependencies.add(new DesignDependency(m.id(), m.version(), m.hash()));
        }
        for (int index = 0; index < 42; index++) {
            var rules = withMetadata(starter, metadata(author, "candidate:baseline/" + index, 2, permissions, List.of()));
            queue.submit(seal(codec, rules), author);
        }
        var legacy = new ArenaRuleset(metadata(author, "candidate:legacy", 1, permissions, List.of()), 16, 16, 1200, 4);
        legacy = queue.submit(seal(codec, legacy), author);
        Files.writeString(output.resolve("legacy.json"), codec.write(legacy));

        var editors = IntStream.range(0, 64).mapToObj(i -> new UUID(0, i + 100)).collect(Collectors.toSet());
        var meta = new DesignMetadata(new DesignId("candidate:large"), 2, "1.0.0", author,
                "<click:run_command:'/op nobody'>来源🌍</click>\n尾页\u202e",
                dependencies, "", new DesignPermissions(false, false, editors));
        var teams = new ArrayList<ArenaRuleset.Team>();
        int at = 0;
        for (int team = 0; team < 8; team++) {
            int count = team == 0 ? 16 : team == 1 ? 12 : 6;
            var cells = new ArrayList<ArenaRuleset.Cell>();
            for (int slot = 0; slot < count; slot++, at++) cells.add(new ArenaRuleset.Cell(at % 32, at / 32));
            teams.add(new ArenaRuleset.Team("team" + team, cells));
        }
        var obstacles = IntStream.range(0, 512).mapToObj(i -> new ArenaRuleset.Cell(i % 32, 16 + i / 32)).toList();
        var objectives = IntStream.range(0, 16).mapToObj(i -> new ArenaRuleset.Cell(8 + i, 8)).toList();
        var victory = new ArenaRuleset.Victory(ArenaRuleset.Combination.ALL, List.of(
                new ArenaRuleset.Condition(ArenaRuleset.Metric.CONTROLLED_OBJECTIVES, 1),
                new ArenaRuleset.Condition(ArenaRuleset.Metric.OBJECTIVE_POINTS, 3)));
        var large = seal(codec, new ArenaRuleset(meta, 32, 32, 240, 64,
                new ArenaRuleset.Layout(obstacles, teams, objectives), victory));
        new ArenaRulesetValidator().requireValid(large);
        Files.writeString(output.resolve("large.json"), codec.write(large));
        System.out.println("43 pending fixtures and 64 dependency releases; large JSON awaits real offline author signature/import.");
    }

    private static DesignMetadata metadata(UUID author, String id, int schema, DesignPermissions acl, List<DesignDependency> dependencies) {
        return new DesignMetadata(new DesignId(id), schema, "1.0.0", author, "candidate:runtime-fixture", dependencies, "", acl);
    }

    private static ArenaRuleset seal(DesignCodec codec, ArenaRuleset rules) {
        return (ArenaRuleset) codec.load(codec.writeEdited(rules, rules.metadata().author()));
    }

    private static ArenaRuleset withMetadata(ArenaRuleset rules, DesignMetadata metadata) {
        return new ArenaRuleset(metadata, rules.width(), rules.height(), rules.durationSteps(), rules.unitBudget(), rules.layout(), rules.victory());
    }
}
