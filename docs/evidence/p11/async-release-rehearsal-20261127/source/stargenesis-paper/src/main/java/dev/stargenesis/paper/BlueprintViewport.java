package dev.stargenesis.paper;

import java.util.Optional;

/** Transient editor navigation; coordinates use the blueprint schema's existing bounds. */
record BlueprintViewport(int x, int y, int z) {
    static final int WIDTH = 9, HEIGHT = 5, CELLS = WIDTH * HEIGHT;
    private static final int MIN = -16, MAX = 16;

    BlueprintViewport {
        if (!inside(x) || !inside(y) || !inside(z))
            throw new IllegalArgumentException("蓝图视图坐标须在 -16..16 之间。");
    }

    BlueprintViewport pan(int dx, int dy, int dz) {
        return new BlueprintViewport(clamp((long) x + dx), clamp((long) y + dy), clamp((long) z + dz));
    }

    Optional<BlueprintViewport> cell(int slot) {
        if (slot < 0 || slot >= CELLS) throw new IllegalArgumentException("Not a blueprint board slot");
        int cx = x + slot % WIDTH - WIDTH / 2, cy = y + slot / WIDTH - HEIGHT / 2;
        return inside(cx) && inside(cy) ? Optional.of(new BlueprintViewport(cx, cy, z)) : Optional.empty();
    }

    private static boolean inside(int value) { return value >= MIN && value <= MAX; }
    private static int clamp(long value) { return (int) Math.max(MIN, Math.min(MAX, value)); }
}
