package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignDependency;
import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.sim.ArenaMatchWorld.Action;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Real production store through the exact shaded plugin, controlled by the owned local fault harness. */
public final class ArenaClusterProbe {
    public static void main(String[] args) throws Exception {
        var settings = new ArenaClusterSettings(args[0], args[1], args[2],
                List.of(URI.create(args.length > 5 ? "http://127.0.0.1:1" : args[3])), Set.of("hub_a", "hub_b"), null);
        if (args.length > 5) {
            var config = new org.bukkit.configuration.file.YamlConfiguration();
            config.set("arena-cluster.enabled", true);
            config.set("arena-cluster.network-id", args[1]);
            config.set("arena-cluster.etcd-cluster-id", args[2]);
            config.set("arena-cluster.endpoints", List.of(args[3]));
            config.set("arena-cluster.members", List.of("hub_a", "hub_b"));
            config.set("arena-cluster.tls.key-store", args[0] + ".p12");
            config.set("arena-cluster.tls.trust-store", "trust.p12");
            config.set("arena-cluster.tls.password-env", "SG_ARENA_TEST_TLS_PASSWORD");
            settings = ArenaClusterSettings.from(config, new ProtocolRelaySettings(true, args[0],
                    Map.of(args[0].equals("hub_a") ? "hub_b" : "hub_a", new byte[32])), true, Path.of(args[5]));
        }
        var codec = new DesignCodec();
        var published = new PublishedDesignStore(Path.of(args[4]), codec);
        Map<UUID, ArenaRoom> rooms = new HashMap<>();
        ArenaRuleset ruleset;
        try (var input = ArenaClusterProbe.class.getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            ruleset = (ArenaRuleset) codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
        try (var store = new ArenaClusterStore(settings); var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            System.out.println("READY");
            String line;
            while ((line = input.readLine()) != null) {
                String[] command = line.split(" ");
                try {
                    String output = "";
                    switch (command[0]) {
                        case "POLL" -> {
                            var snapshot = store.poll();
                            if (snapshot != null) { rooms.clear(); rooms.putAll(ArenaMatchService.restoreRooms(snapshot, System.nanoTime())); }
                            output = store.owner() + "|" + store.ownsRooms() + "|" + rooms.size();
                        }
                        case "SEED" -> {
                            var leaf = design(codec, ruleset, "leaf", List.of());
                            var middle = design(codec, ruleset, "middle", List.of(ArenaRoom.reference(leaf)));
                            ruleset = design(codec, ruleset, "root", List.of(ArenaRoom.reference(middle)));
                            for (var document : List.of(leaf, middle, ruleset)) published.publish(document, document.metadata().author());
                        }
                        case "CREATE" -> {
                            var room = new ArenaRoom(UUID.fromString(command[1]), UUID.fromString(command[2]), ruleset);
                            store.save(room.checkpoint(), published); rooms.put(room.id(), room);
                        }
                        case "JOIN", "START", "ACT" -> {
                            var room = rooms.get(UUID.fromString(command[1])).copy();
                            UUID actor = UUID.fromString(command[2]);
                            switch (command[0]) {
                                case "JOIN" -> room.join(actor, command[3]);
                                case "START" -> room.start(actor, System.nanoTime());
                                case "ACT" -> room.submit(actor, Long.parseLong(command[3]), Action.valueOf(command[4]), System.nanoTime());
                                default -> throw new IllegalStateException();
                            }
                            store.save(room.checkpoint(), published); rooms.put(room.id(), room);
                        }
                        case "SNAPSHOT" -> output = Base64.getEncoder().encodeToString(
                                ArenaRoomCheckpointCodec.encode(rooms.get(UUID.fromString(command[1])).checkpoint()));
                        case "DELETE" -> { UUID id = UUID.fromString(command[1]); store.delete(id); rooms.remove(id); }
                        case "GUARD" -> store.guard();
                        case "CLOSE" -> { System.out.println("OK"); return; }
                        default -> throw new IllegalArgumentException("Unknown probe command");
                    }
                    System.out.println("OK " + output);
                } catch (Exception failure) {
                    System.out.println("ERROR " + failure.getClass().getSimpleName() + " " + failure.getMessage());
                }
            }
        }
    }

    private static ArenaRuleset design(DesignCodec codec, ArenaRuleset original, String name, List<DesignDependency> dependencies) {
        var metadata = original.metadata();
        return (ArenaRuleset) codec.load(codec.writeEdited(new ArenaRuleset(new DesignMetadata(new DesignId("cluster:" + name),
                2, "1.0.0", metadata.author(), "cluster:fixture", dependencies, "", metadata.permissions()),
                original.width(), original.height(), original.durationSteps(), original.unitBudget(), original.layout(), original.victory()), metadata.author()));
    }
}
