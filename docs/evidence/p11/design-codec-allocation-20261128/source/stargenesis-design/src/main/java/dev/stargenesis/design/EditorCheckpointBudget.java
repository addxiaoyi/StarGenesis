package dev.stargenesis.design;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** Byte accounting for immutable editor documents; checkpoint encoding still validates every document. */
final class EditorCheckpointBudget<T> {
    private final int maximumBytes;
    private final int fixedBytes;
    private final int maximumUndoSteps;
    private final Map<T, Integer> documentBytes = new IdentityHashMap<>();

    EditorCheckpointBudget(int maximumBytes, int fixedBytes, int maximumUndoSteps) {
        this.maximumBytes = maximumBytes;
        this.fixedBytes = fixedBytes;
        this.maximumUndoSteps = maximumUndoSteps;
    }

    /** Compute the newest contiguous history before the caller commits any state change. */
    List<T> retainedUndo(T saved, T draft, String preview, Iterable<T> history, Function<T, String> encoder) {
        int remaining = maximumBytes - fixedBytes - documentSize(saved, encoder) - documentSize(draft, encoder);
        if (preview != null) remaining -= Integer.BYTES + preview.getBytes(StandardCharsets.UTF_8).length;
        if (remaining < 0) throw new IllegalStateException("Editor checkpoint exceeds its byte budget");
        List<T> retained = new ArrayList<>();
        for (T previous : history) {
            if (retained.size() == maximumUndoSteps) break;
            int cost = Integer.BYTES + documentSize(previous, encoder);
            if (cost > remaining) break;
            retained.add(previous);
            remaining -= cost;
        }
        return retained;
    }

    void recordSize(T document, int encodedBytes) { documentBytes.put(document, encodedBytes); }

    /** Keep only integer sizes for objects already retained by the session, including after failed edits. */
    void discardUnused(T saved, T draft, Collection<T> history) {
        Set<T> retained = Collections.newSetFromMap(new IdentityHashMap<>());
        retained.add(saved);
        retained.add(draft);
        retained.addAll(history);
        documentBytes.keySet().retainAll(retained);
    }

    private int documentSize(T document, Function<T, String> encoder) {
        return documentBytes.computeIfAbsent(document, value -> encoder.apply(value).getBytes(StandardCharsets.UTF_8).length);
    }
}
