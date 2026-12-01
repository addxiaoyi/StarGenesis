package dev.stargenesis.design;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

public record BlueprintShapeDifference(String beforeShapeHash, String afterShapeHash, List<String> addedComponents,
        List<String> removedComponents, List<ComponentChange> changedComponents, List<String> addedConnections,
        List<String> removedConnections) {
    public BlueprintShapeDifference {
        addedComponents = List.copyOf(addedComponents); removedComponents = List.copyOf(removedComponents);
        changedComponents = List.copyOf(changedComponents); addedConnections = List.copyOf(addedConnections);
        removedConnections = List.copyOf(removedConnections);
    }
    public static BlueprintShapeDifference between(Blueprint before, Blueprint after, String beforeHash, String afterHash) {
        Map<String, Blueprint.Component> oldComponents = index(before);
        Map<String, Blueprint.Component> newComponents = index(after);
        List<String> added = new ArrayList<>(), removed = new ArrayList<>();
        List<ComponentChange> changed = new ArrayList<>();
        for (Map.Entry<String, Blueprint.Component> entry : newComponents.entrySet()) {
            String id = entry.getKey();
            Blueprint.Component previous = oldComponents.get(id);
            if (previous == null) added.add(id);
            else if (!previous.equals(entry.getValue())) changed.add(new ComponentChange(id, previous, entry.getValue()));
        }
        for (String id : oldComponents.keySet()) if (!newComponents.containsKey(id)) removed.add(id);
        TreeSet<String> oldConnections = connectionKeys(before), newConnections = connectionKeys(after);
        List<String> addedConnections = new ArrayList<>(), removedConnections = new ArrayList<>();
        for (String connection : newConnections) if (!oldConnections.contains(connection)) addedConnections.add(connection);
        for (String connection : oldConnections) if (!newConnections.contains(connection)) removedConnections.add(connection);
        return new BlueprintShapeDifference(beforeHash, afterHash, added, removed, changed,
                addedConnections, removedConnections);
    }
    private static Map<String, Blueprint.Component> index(Blueprint blueprint) {
        Map<String, Blueprint.Component> result = new TreeMap<>();
        blueprint.components().forEach(component -> result.put(component.id(), component));
        return result;
    }
    private static TreeSet<String> connectionKeys(Blueprint blueprint) {
        TreeSet<String> result = new TreeSet<>();
        blueprint.connections().forEach(connection -> result.add(connectionKey(connection)));
        return result;
    }
    static String connectionKey(Blueprint.Connection connection) {
        return connection.from().compareTo(connection.to()) < 0 ? connection.from() + "->" + connection.to()
                : connection.to() + "->" + connection.from();
    }
    public record ComponentChange(String id, Blueprint.Component before, Blueprint.Component after) { }
}
