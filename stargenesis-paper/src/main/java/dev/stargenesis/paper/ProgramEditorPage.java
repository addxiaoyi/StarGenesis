package dev.stargenesis.paper;

import dev.stargenesis.design.ProgramEditorSession;

/** Stable node-list indexes for the editor's 42 visible slots; paging never changes graph order. */
final class ProgramEditorPage {
    static final int SIZE = 42;
    private ProgramEditorPage() { }
    static int pages(int nodeCount) {
        if (nodeCount < 1 || nodeCount > ProgramEditorSession.MAX_EDITOR_NODES)
            throw new IllegalArgumentException("Invalid program editor node count");
        return Math.ceilDiv(nodeCount, SIZE);
    }
    static int clamp(int page, int nodeCount) { return Math.clamp(page, 0, pages(nodeCount) - 1); }
    static int index(int page, int slot, int nodeCount) {
        if (slot < 0 || slot >= SIZE) return -1;
        int index = clamp(page, nodeCount) * SIZE + slot;
        return index < nodeCount ? index : -1;
    }
}
