package io.github.lkjsxc.sunsunlantern.core;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;

/** Packs nearby point lights into fixed-size lists for a bounded number of shader samples. */
public final class BlockLightGrid {
    public static final int CELL_SIZE = 8;
    public static final int LIGHTS_PER_CELL = 8;
    public static final int BYTES_PER_LIGHT = 8;

    private BlockLightGrid() {}

    // Encoded in the point light consumed by the shader. Keep the order in sync with the shader.
    public enum Support { NONE, DOWN, UP, NORTH, SOUTH, WEST, EAST }

    public enum Spill {
        NONE(0), POINT(4096), VERTICAL(4096 | 8192), ENCLOSED_VERTICAL(4096 | 8192 | 16384);

        private final int flags;

        Spill(int flags) {
            this.flags = flags;
        }
    }

    /** @param surface the light leaves the block's surface, not a point inside it: a full glowing
     *     block, or lava, whose cell stops every ray, so a point inside it would light nothing */
    public record Source(int x, int y, int z, int offsetX, int offsetY, int offsetZ,
                         int emission, int palette, boolean flame, Support support, boolean surface, Spill spill) {
        public double centerX() { return x + offsetX / 256.0; }
        public double centerY() { return y + offsetY / 256.0; }
        public double centerZ() { return z + offsetZ / 256.0; }
    }

    public static void pack(List<Source> sources, int originX, int originY, int originZ,
                            int cellsX, int cellsY, int cellsZ, ByteBuffer output) {
        int width = cellsX * LIGHTS_PER_CELL;
        var scores = new float[width * cellsY * cellsZ];
        Arrays.fill(scores, Float.POSITIVE_INFINITY);
        // The source radius counts down from its vanilla emission level in blocks.
        for (var source : sources) {
            float x = (source.x() - originX) + source.offsetX() / 256.0f;
            float y = (source.y() - originY) + source.offsetY() / 256.0f;
            float z = (source.z() - originZ) + source.offsetZ() / 256.0f;
            int radius = source.emission();
            int maxX = maxCell(x + radius, cellsX), maxY = maxCell(y + radius, cellsY);
            int maxZ = maxCell(z + radius, cellsZ);
            short sx = (short) Math.round(x * 256), sy = (short) Math.round(y * 256);
            short sz = (short) Math.round(z * 256);
            short attributes = (short) (radius | (source.palette() << 4) | (source.flame() ? 128 : 0)
                | (source.support().ordinal() << 8) | (source.surface() ? 2048 : 0) | source.spill().flags);
            for (int cy = minCell(y - radius); cy <= maxY; cy++) {
                for (int cz = minCell(z - radius); cz <= maxZ; cz++) {
                    for (int cx = minCell(x - radius); cx <= maxX; cx++) {
                        float dx = x - (cx + 0.5f) * CELL_SIZE;
                        float dy = y - (cy + 0.5f) * CELL_SIZE;
                        float dz = z - (cz + 0.5f) * CELL_SIZE;
                        if (square(Math.max(0, Math.abs(dx) - CELL_SIZE / 2f))
                            + square(Math.max(0, Math.abs(dy) - CELL_SIZE / 2f))
                            + square(Math.max(0, Math.abs(dz) - CELL_SIZE / 2f)) >= radius * radius) {
                            continue;
                        }
                        int base = (cy * cellsZ + cz) * width + cx * LIGHTS_PER_CELL;
                        float distance = square(dx) + square(dy) + square(dz);
                        int i = base + LIGHTS_PER_CELL - 1;
                        if (distance >= scores[i]) {
                            continue;
                        }
                        while (i > base && distance < scores[i - 1]) {
                            scores[i] = scores[i - 1];
                            output.putLong(i * BYTES_PER_LIGHT, output.getLong((i - 1) * BYTES_PER_LIGHT));
                            i--;
                        }
                        scores[i] = distance;
                        int offset = i * BYTES_PER_LIGHT;
                        output.putShort(offset, sx).putShort(offset + 2, sy)
                            .putShort(offset + 4, sz).putShort(offset + 6, attributes);
                    }
                }
            }
        }
    }

    private static int minCell(float edge) {
        return Math.max(0, (int) Math.floor(edge / CELL_SIZE));
    }

    private static int maxCell(float edge, int cells) {
        return Math.min(cells - 1, (int) Math.floor(edge / CELL_SIZE));
    }

    private static float square(float value) {
        return value * value;
    }
}
