package io.github.lkjsxc.sunsunlantern.core;

import java.util.BitSet;

/** A conservative connectivity check for a source's skylit receivers. */
public final class LightEnclosure {
    // Vanilla sources reach at most 15 blocks. Include a cell for the grazing rays.
    private static final int RADIUS = 16;
    private static final int WIDTH = RADIUS * 2 + 1;
    private static final int PLANE = WIDTH * WIDTH;
    private static final int CENTER = RADIUS * (1 + WIDTH + PLANE);
    private final BitSet visited = new BitSet(WIDTH * PLANE);
    private final int[] pending = new int[4096];

    public enum Cell { OPAQUE, OPEN, SKYLIT_OR_UNKNOWN }

    @FunctionalInterface
    public interface Volume {
        Cell cell(int x, int y, int z);
    }

    public boolean enclosed(int sourceX, int sourceY, int sourceZ, Volume volume) {
        if (volume.cell(sourceX, sourceY, sourceZ) != Cell.OPEN) {
            return false;
        }
        visited.clear();
        visited.set(CENTER);
        pending[0] = CENTER;
        int tail = 1;
        for (int head = 0; head < tail; head++) {
            int index = pending[head];
            int x = index % WIDTH;
            int y = index / WIDTH % WIDTH;
            int z = index / PLANE;
            // Include edge and corner neighbors, since a traced ray can cross
            // several voxel planes at the same point.
            for (int nz = Math.max(0, z - 1); nz <= Math.min(WIDTH - 1, z + 1); nz++) {
                for (int ny = Math.max(0, y - 1); ny <= Math.min(WIDTH - 1, y + 1); ny++) {
                    for (int nx = Math.max(0, x - 1); nx <= Math.min(WIDTH - 1, x + 1); nx++) {
                        int neighbor = nx + ny * WIDTH + nz * PLANE;
                        if (visited.get(neighbor)) {
                            continue;
                        }
                        visited.set(neighbor);
                        Cell cell = volume.cell(sourceX + nx - RADIUS, sourceY + ny - RADIUS, sourceZ + nz - RADIUS);
                        if (cell == Cell.OPAQUE) {
                            continue;
                        }
                        // A larger room or incomplete snapshot uses ordinary ray tracing.
                        if (cell == Cell.SKYLIT_OR_UNKNOWN || tail == pending.length) {
                            return false;
                        }
                        pending[tail++] = neighbor;
                    }
                }
            }
        }
        return true;
    }
}
