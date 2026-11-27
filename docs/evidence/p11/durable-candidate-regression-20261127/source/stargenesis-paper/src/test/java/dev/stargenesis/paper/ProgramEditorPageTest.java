package dev.stargenesis.paper;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.stream.IntStream;
import static org.junit.jupiter.api.Assertions.*;

class ProgramEditorPageTest {
    @Test void everySupportedGraphShowsEachNodeExactlyOnceAndControlsNeverSelectNodes() {
        for (int count = 1; count <= 256; count++) {
            var visible = new ArrayList<Integer>();
            for (int page = 0; page < ProgramEditorPage.pages(count); page++) {
                for (int slot = 0; slot < 42; slot++) {
                    int node = ProgramEditorPage.index(page, slot, count);
                    if (node >= 0) visible.add(node);
                }
                assertEquals(-1, ProgramEditorPage.index(page, -1, count));
                for (int control = 42; control < 54; control++) assertEquals(-1, ProgramEditorPage.index(page, control, count));
            }
            assertEquals(IntStream.range(0, count).boxed().toList(), visible);
        }
        assertEquals(7, ProgramEditorPage.pages(256));
        assertEquals(255, ProgramEditorPage.index(6, 3, 256));
        assertEquals(-1, ProgramEditorPage.index(6, 4, 256));
    }

    @Test void pagingClampsAfterRemovingNodesAndRejectsUnsupportedCounts() {
        assertEquals(0, ProgramEditorPage.clamp(Integer.MIN_VALUE, 256));
        assertEquals(6, ProgramEditorPage.clamp(Integer.MAX_VALUE, 256));
        assertEquals(0, ProgramEditorPage.clamp(6, 42));
        assertEquals(1, ProgramEditorPage.clamp(6, 43));
        assertEquals(42, ProgramEditorPage.index(6, 0, 43));
        assertThrows(IllegalArgumentException.class, () -> ProgramEditorPage.pages(0));
        assertThrows(IllegalArgumentException.class, () -> ProgramEditorPage.pages(257));
    }
}
