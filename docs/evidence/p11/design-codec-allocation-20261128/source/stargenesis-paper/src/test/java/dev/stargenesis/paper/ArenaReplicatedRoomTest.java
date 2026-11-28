package dev.stargenesis.paper;

import dev.stargenesis.api.design.*;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.sim.ArenaMatchWorld.Action;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ArenaReplicatedRoomTest {
    @Test
    void exactTransitiveRulesAndPendingActionsRestoreWithoutTheOriginalPublicationStore(@TempDir Path directory) throws Exception {
        var codec = new DesignCodec();
        var published = new PublishedDesignStore(directory, codec);
        var leaf = arena("leaf", List.of(), true);
        var middle = arena("middle", List.of(ArenaRoom.reference(leaf)), true);
        var root = arena("root", List.of(ArenaRoom.reference(middle)), false);
        for (var design : List.of(leaf, middle, root)) published.publish(design, design.metadata().author());
        var host = new UUID(0, 1);
        var room = new ArenaRoom(UUID.randomUUID(), host, root);
        int index = 0;
        for (String slot : List.of("red:1", "red:2", "blue:1", "blue:2")) room.join(new UUID(0, ++index), slot);
        room.start(host, 0);
        room.submit(host, 0, Action.EAST, 1);
        ArenaReplicatedRoom captured = ArenaReplicatedRoom.capture(room.checkpoint(), published);
        ArenaReplicatedRoom recovered = ArenaReplicatedRoom.decode(captured.encode());
        assertEquals(3, recovered.designs().size());
        assertEquals(root, recovered.ruleset());
        ArenaRoom restored = ArenaRoom.restore(recovered.data(), recovered.ruleset(), 100);
        assertEquals(room.snapshot(), restored.snapshot());
        assertEquals(Action.EAST, restored.pendingFor(host));
        assertEquals(room.revision(), restored.revision());
    }

    @Test
    void missingWrongDuplicateUnreferencedOrPrivateDependenciesAreRejected() throws Exception {
        var leaf = arena("leaf", List.of(), true);
        var other = arena("other", List.of(), true);
        var root = arena("root", List.of(ArenaRoom.reference(leaf)), true);
        var data = new ArenaRoom(UUID.randomUUID(), UUID.randomUUID(), root).checkpoint();
        for (List<DesignDocument> designs : List.<List<DesignDocument>>of(List.of(root), List.of(root, other),
                List.of(root, leaf, leaf), List.of(root, leaf, other)))
            assertThrows(IllegalArgumentException.class, () -> new ArenaReplicatedRoom(data, designs));
        var privateLeaf = arena("private", List.of(), false);
        var dependent = arena("dependent", List.of(ArenaRoom.reference(privateLeaf)), true);
        var privateData = new ArenaRoom(UUID.randomUUID(), UUID.randomUUID(), dependent).checkpoint();
        assertThrows(IllegalArgumentException.class, () -> new ArenaReplicatedRoom(privateData, List.of(dependent, privateLeaf)));
    }

    @Test
    void checksumTrailingBytesSizeAndImmutableRoomIdentityFailClosed() throws Exception {
        var root = arena("root", List.of(), true);
        var data = new ArenaRoom(UUID.randomUUID(), UUID.randomUUID(), root).checkpoint();
        var saved = new ArenaReplicatedRoom(data, List.of(root));
        byte[] bytes = saved.encode();
        bytes[40] ^= 1;
        assertThrows(java.io.IOException.class, () -> ArenaReplicatedRoom.decode(bytes));
        assertThrows(java.io.IOException.class, () -> ArenaReplicatedRoom.decode(java.util.Arrays.copyOf(saved.encode(), bytes.length + 1)));
        assertThrows(java.io.IOException.class, () -> ArenaReplicatedRoom.decode(new byte[ArenaReplicatedRoom.MAX_BYTES + 1]));
        var other = new ArenaRoom(UUID.randomUUID(), data.host(), root).checkpoint();
        assertThrows(IllegalArgumentException.class, () -> saved.withData(other));
    }

    private static ArenaRuleset arena(String name, List<DesignDependency> dependencies, boolean clone) throws Exception {
        var codec = new DesignCodec();
        ArenaRuleset starter;
        try (var input = ArenaReplicatedRoomTest.class.getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            starter = (ArenaRuleset) codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
        var old = starter.metadata();
        var meta = new DesignMetadata(new DesignId("cluster:" + name), 2, "1.0.0", old.author(), old.source(),
                dependencies, "", new DesignPermissions(true, clone, Set.of()));
        return (ArenaRuleset) codec.load(codec.writeEdited(new ArenaRuleset(meta, starter.width(), starter.height(), starter.durationSteps(), starter.unitBudget(), starter.layout(), starter.victory()), old.author()));
    }
}
