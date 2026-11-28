package dev.stargenesis.paper;

import dev.stargenesis.api.design.*;
import dev.stargenesis.design.*;
import dev.stargenesis.internal.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Offline bounded-editor fixtures and packaged compatibility checks; no publication or signatures. */
public final class EditorCheckpointProbe {
    private final UUID owner;
    private final DesignCodec codec = new DesignCodec();
    private final ModuleCatalog catalog = ModuleCatalog.standard();
    private final BlueprintBudget budget = BlueprintBudget.standard();
    private EditorCheckpointProbe(UUID owner) { this.owner = owner; }
    public static void main(String[] args) throws Exception {
        var probe = new EditorCheckpointProbe(UUID.fromString(args[2]));
        Path input = Path.of(args[1]);
        switch (args[0]) {
            case "prepare" -> probe.prepare(input);
            case "verify" -> probe.verify(input, Path.of(args[3]));
            case "seed" -> probe.seed(input, Path.of(args[3]));
            default -> throw new IllegalArgumentException("prepare DIR OWNER | verify INPUT OWNER OUTPUT | seed INPUT OWNER DATA");
        }
    }
    private void prepare(Path output) throws Exception {
        Files.createDirectories(output);
        for (String size : List.of("large", "small")) {
            Blueprint blueprint = largeBlueprint();
            ArenaRuleset arena = largeArena();
            if (size.equals("small")) {
                var m = new DesignMetadata(new DesignId("test:small"), 1, "1.0.0", owner, "fixture", List.of(), "", new DesignPermissions(false, false, Set.of()));
                blueprint = new Blueprint(m, blueprint.components(), blueprint.connections());
                var am = new DesignMetadata(m.id(), 2, m.version(), owner, m.source(), m.dependencies(), "", m.permissions());
                arena = new ArenaRuleset(am, arena.width(), arena.height(), arena.durationSteps(), arena.unitBudget(), arena.layout(), arena.victory());
            }
            blueprint = (Blueprint) codec.load(codec.writeEdited(blueprint, owner));
            arena = (ArenaRuleset) codec.load(codec.writeEdited(arena, owner));
            Files.writeString(output.resolve(size + "-blueprint.json"), codec.write(blueprint));
            Files.writeString(output.resolve(size + "-arena.json"), codec.write(arena));
            var be = BlueprintEditorSession.edit(owner, blueprint, catalog, budget);
            var ae = ArenaRulesetEditorSession.edit(owner, arena);
            byte[] bp = be.encodeCheckpoint(codec), ap = ae.encodeCheckpoint(codec);
            // With the baseline JAR this preserves the last writable legacy checkpoint before overflow.
            for (int i = 0; i < 40; i++) {
                be.rotate(blueprint.components().getFirst().id());
                try { bp = be.encodeCheckpoint(codec); } catch (IllegalStateException overflow) { break; }
            }
            for (int i = 0; i < 40; i++) {
                ae.bumpPatchVersion();
                try { ap = ae.encodeCheckpoint(codec); } catch (IllegalStateException overflow) { break; }
            }
            Files.write(output.resolve(size + "-blueprint.editor"), bp);
            Files.write(output.resolve(size + "-arena.editor"), ap);
        }
    }
    private void verify(Path input, Path output) throws Exception {
        Files.createDirectories(output);
        Map<String, Object> findings = new TreeMap<>();
        for (String size : List.of("large", "small")) {
            var be = BlueprintEditorSession.restoreCheckpoint(owner, Files.readAllBytes(input.resolve(size + "-blueprint.editor")), codec, catalog, budget);
            String stage = "edit";
            try {
                for (int i = 0; i < 40; i++) {
                    be.rotate(be.draft().components().getFirst().id());
                    byte[] encoded = be.encodeCheckpoint(codec);
                    be = BlueprintEditorSession.restoreCheckpoint(owner, encoded, codec, catalog, budget);
                    if (!Arrays.equals(encoded, be.encodeCheckpoint(codec))) throw new AssertionError("Blueprint recovery changed bytes");
                }
                record(output, size + "-blueprint-edited", be.encodeCheckpoint(codec));
                stage = "preview"; if (!be.preview().canSave()) throw new AssertionError("Invalid blueprint fixture");
                byte[] preview = be.encodeCheckpoint(codec); record(output, size + "-blueprint-preview", preview);
                var savedCopy = BlueprintEditorSession.restoreCheckpoint(owner, preview, codec, catalog, budget);
                Files.writeString(output.resolve(size + "-blueprint-saved.json"), savedCopy.save(codec));
                record(output, size + "-blueprint-saved", savedCopy.encodeCheckpoint(codec));
                be.undo(); record(output, size + "-blueprint-undone", be.encodeCheckpoint(codec));
                findings.put(size + "-blueprint", "passed");
            } catch (IllegalStateException expected) { findings.put(size + "-blueprint", stage + ": " + expected.getMessage()); }
            var ae = ArenaRulesetEditorSession.resume(owner, Files.readAllBytes(input.resolve(size + "-arena.editor")), codec);
            stage = "edit";
            try {
                for (int i = 0; i < 40; i++) {
                    ae.bumpPatchVersion();
                    byte[] encoded = ae.encodeCheckpoint(codec);
                    ae = ArenaRulesetEditorSession.resume(owner, encoded, codec);
                    if (!Arrays.equals(encoded, ae.encodeCheckpoint(codec))) throw new AssertionError("Arena recovery changed bytes");
                }
                record(output, size + "-arena-edited", ae.encodeCheckpoint(codec));
                stage = "preview"; if (!ae.preview().valid()) throw new AssertionError("Invalid arena fixture");
                byte[] preview = ae.encodeCheckpoint(codec); record(output, size + "-arena-preview", preview);
                var savedCopy = ArenaRulesetEditorSession.resume(owner, preview, codec);
                Files.writeString(output.resolve(size + "-arena-saved.json"), savedCopy.save(codec));
                record(output, size + "-arena-saved", savedCopy.encodeCheckpoint(codec));
                ae.undo(); record(output, size + "-arena-undone", ae.encodeCheckpoint(codec));
                findings.put(size + "-arena", "passed");
            } catch (IllegalStateException expected) { findings.put(size + "-arena", stage + ": " + expected.getMessage()); }
        }
        var noOp = ArenaRulesetEditorSession.edit(owner, (ArenaRuleset) codec.load(Files.readString(input.resolve("small-arena.json"))));
        noOp.setVictoryThreshold(ArenaRuleset.Metric.OBJECTIVE_POINTS, 1); noOp.preview();
        byte[] before = noOp.encodeCheckpoint(codec);
        noOp.putSpawn("team0", 1, new ArenaRuleset.Cell(0, 0));
        noOp.setVictoryThreshold(ArenaRuleset.Metric.CONTROLLED_OBJECTIVES, 1);
        record(output, "arena-noop-before", before); record(output, "arena-noop-after", noOp.encodeCheckpoint(codec));
        findings.put("arena-noop-preserved", Arrays.equals(before, noOp.encodeCheckpoint(codec)));
        Files.writeString(output.resolve("findings.json"), new ObjectMapper().writeValueAsString(findings));
    }
    private void seed(Path input, Path data) throws Exception {
        Files.createDirectories(data);
        var store = new PlayerStateFileStore(data);
        for (String kind : List.of("blueprint", "arena")) {
            byte[] checkpoint = Files.readAllBytes(input.resolve("large-" + kind + ".editor"));
            if (kind.equals("blueprint")) BlueprintEditorSession.restoreCheckpoint(owner, checkpoint, codec, catalog, budget);
            else ArenaRulesetEditorSession.resume(owner, checkpoint, codec);
            store.save(owner, kind, Map.of(kind + "-editor-checkpoint-v1", checkpoint,
                    kind.equals("arena") ? "arena-ruleset-saved-v1" : "blueprint-saved-v1",
                    Files.readAllBytes(input.resolve("large-" + kind + ".json"))));
        }
    }
    private static void record(Path output, String name, byte[] encoded) throws Exception {
        if (encoded.length > 1_048_576) throw new AssertionError("Checkpoint budget exceeded");
        Files.write(output.resolve(name + ".editor"), encoded);
    }
    private Blueprint largeBlueprint() {
        List<Blueprint.Component> components = new ArrayList<>();
        List<Blueprint.Connection> connections = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            String id = "module_" + "x".repeat(55) + String.format(Locale.ROOT, "%02d", i);
            components.add(new Blueprint.Component(id, i == 0 ? ModuleCatalog.CORE_TYPE : "genesis:frame", i % 4, i / 4, 0, 0));
            if (i > 0) connections.add(new Blueprint.Connection(components.get(i - 1).id(), id));
        }
        for (int gap = 2; connections.size() < 64; gap++) {
            for (int i = 0; i + gap < components.size() && connections.size() < 64; i++) {
                connections.add(new Blueprint.Connection(components.get(i).id(), components.get(i + gap).id()));
            }
        }
        Blueprint result = new Blueprint(metadata(1), components, connections);
        new BlueprintAnalyzer(catalog, budget).requireValid(result);
        return (Blueprint) codec.load(codec.writeEdited(result, owner));
    }

    private ArenaRuleset largeArena() {
        List<ArenaRuleset.Cell> obstacles = new ArrayList<>();
        for (int y = 100; y < 116; y++) for (int x = 96; x < 128; x++) obstacles.add(new ArenaRuleset.Cell(x, y));
        List<ArenaRuleset.Team> teams = new ArrayList<>();
        List<ArenaRuleset.Cell> objectives = new ArrayList<>();
        for (int y = 0; y < 8; y++) {
            List<ArenaRuleset.Cell> spawns = new ArrayList<>();
            for (int x = 0; x < 8; x++) spawns.add(new ArenaRuleset.Cell(x, y));
            teams.add(new ArenaRuleset.Team("team" + y, spawns));
            objectives.add(new ArenaRuleset.Cell(8, y));
            objectives.add(new ArenaRuleset.Cell(9, y));
        }
        ArenaRuleset result = new ArenaRuleset(metadata(2), 128, 128, 12, 64,
                new ArenaRuleset.Layout(obstacles, teams, objectives), new ArenaRuleset.Victory(ArenaRuleset.Combination.ANY,
                List.of(new ArenaRuleset.Condition(ArenaRuleset.Metric.CONTROLLED_OBJECTIVES, 1))));
        new ArenaRulesetValidator().requireValid(result);
        return (ArenaRuleset) codec.load(codec.writeEdited(result, owner));
    }

    private DesignMetadata metadata(int schema) {
        List<DesignDependency> dependencies = new ArrayList<>();
        Set<UUID> editors = new HashSet<>();
        for (int i = 0; i < 64; i++) {
            dependencies.add(new DesignDependency(new DesignId("n".repeat(32) + ":" + "d".repeat(93)
                    + String.format(Locale.ROOT, "%02d", i)), "999999.999999.999999", "0".repeat(64)));
            editors.add(new UUID(0, i + 2));
        }
        return new DesignMetadata(new DesignId("test:large"), schema, "1.0.0", owner, "\u0001".repeat(512),
                dependencies, "", new DesignPermissions(true, true, editors));
    }

}
