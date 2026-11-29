package dev.stargenesis.design;

import dev.stargenesis.api.design.*;
import java.util.*;

/** P0 structural interchange contract; component physics are introduced in P2. */
public record Blueprint(DesignMetadata metadata, List<Component> components,
                        List<Connection> connections) implements DesignDocument {
    public Blueprint {
        Checks.metadata(metadata);
        components = List.copyOf(components); connections = List.copyOf(connections);
        Checks.range(components.size(), 1, 128, "components");
        Checks.range(connections.size(), 0, 256, "connections");
        Checks.unique(components, Component::id, "component ID");
        Map<String, Integer> ids = HashMap.newHashMap(components.size());
        Set<String> positions = new HashSet<>();
        int[] groups = new int[components.size()];
        Arrays.fill(groups, -1); // Roots hold negative group sizes; other entries hold parent indexes.
        int groupCount = components.size();
        for (int index = 0; index < components.size(); index++) {
            Component c = components.get(index);
            ids.put(c.id(), index);
            if (!positions.add(c.x() + ":" + c.y() + ":" + c.z())) Checks.fail("Overlapping components");
        }
        Set<String> pairs = new HashSet<>();
        for (Connection c : connections) {
            Integer from = ids.get(c.from()), to = ids.get(c.to());
            if (from == null || to == null) Checks.fail("Unknown connection endpoint");
            String pair = c.from().compareTo(c.to()) < 0 ? c.from()+"/"+c.to() : c.to()+"/"+c.from();
            if (!pairs.add(pair)) Checks.fail("Duplicate connection");
            int fromRoot = root(groups, from), toRoot = root(groups, to);
            if (fromRoot != toRoot) {
                if (groups[fromRoot] > groups[toRoot]) {
                    int swap = fromRoot; fromRoot = toRoot; toRoot = swap;
                }
                groups[fromRoot] += groups[toRoot];
                groups[toRoot] = fromRoot;
                groupCount--;
            }
        }
        if (groupCount != 1) Checks.fail("Disconnected components");
    }
    private static int root(int[] groups, int index) {
        int root = index;
        while (groups[root] >= 0) root = groups[root];
        while (index != root) {
            int parent = groups[index];
            groups[index] = root;
            index = parent;
        }
        return root;
    }
    @Override public DesignKind kind() { return DesignKind.BLUEPRINT; }
    public record Component(String id, String type, int x, int y, int z, int rotation) {
        public Component {
            Checks.token(id); Checks.token(type);
            Checks.range(x, -16, 16, "x"); Checks.range(y, -16, 16, "y"); Checks.range(z, -16, 16, "z");
            Checks.range(rotation, 0, 3, "rotation");
        }
    }
    public record Connection(String from, String to) {
        public Connection {
            Checks.token(from); Checks.token(to);
            if (from.equals(to)) Checks.fail("Self connection");
        }
    }
}
