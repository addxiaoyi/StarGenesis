package dev.stargenesis.paper;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BlueprintViewportTest {
    @Test void everySchemaCoordinateCanBeReachedAtTheCenterWithoutChangingIt() {
        for (int x = -16; x <= 16; x++) {
            for (int y = -16; y <= 16; y++) {
                for (int z = -16; z <= 16; z++) {
                    var view = new BlueprintViewport(x, y, z);
                    assertEquals(view, view.cell(22).orElseThrow());
                }
            }
        }
        var origin = new BlueprintViewport(0, 0, 0);
        assertEquals(new BlueprintViewport(-4, -2, 0), origin.cell(0).orElseThrow());
        assertEquals(new BlueprintViewport(4, 2, 0), origin.cell(44).orElseThrow());
    }

    @Test void boardClipsInvalidCoordinatesAndRejectsNonBoardSlots() {
        for (int x : new int[]{-16, 16}) {
            for (int y : new int[]{-16, 16}) {
                var view = new BlueprintViewport(x, y, 16);
                assertEquals(15, java.util.stream.IntStream.range(0, 45).filter(i -> view.cell(i).isPresent()).count());
                assertThrows(IllegalArgumentException.class, () -> view.cell(-1));
                assertThrows(IllegalArgumentException.class, () -> view.cell(45));
            }
        }
        assertThrows(IllegalArgumentException.class, () -> new BlueprintViewport(17, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new BlueprintViewport(0, -17, 0));
        assertThrows(IllegalArgumentException.class, () -> new BlueprintViewport(0, 0, 17));
    }

    @Test void navigationClampsAllAxesWithoutOverflowOrMutatingTheOriginalView() {
        var view = new BlueprintViewport(1, -2, 3);
        assertEquals(new BlueprintViewport(5, -4, 4), view.pan(4, -2, 1));
        assertEquals(new BlueprintViewport(16, 16, 16), view.pan(Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE));
        assertEquals(new BlueprintViewport(-16, -16, -16), view.pan(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE));
        assertEquals(new BlueprintViewport(1, -2, 3), view);
    }
}
