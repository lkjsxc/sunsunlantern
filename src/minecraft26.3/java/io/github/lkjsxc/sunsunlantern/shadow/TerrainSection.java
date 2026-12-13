package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import java.util.List;

/**
 * Read-only view of one published image. Identity includes sources and provenance. Coordinates and
 * detail come from the owning snapshot. Cells use x + 16*z + 256*y, tops use x + 16*z. Receiver
 * candidates describe geometry only. Availability of a solved face belongs to its receiver table.
 */
interface TerrainSection {
    int cell(int index);
    /** Highest motion blocker in cell units. MIN_VALUE is open, MAX_VALUE is unknown. */
    int top(int column);
    boolean archived();
    boolean receivers();
    /** Physical emitters in cell coordinates, including minority sources absent from merged material. */
    List<Source> sources();

    /** Preserve the position within a merged cell, including on the negative side of the origin. */
    static Source atLevel(Source block, int level) {
        int mask = (1 << level) - 1;
        return new Source(block.x() >> level, block.y() >> level, block.z() >> level,
            (((block.x() & mask) << 8) + block.offsetX()) >> level,
            (((block.y() & mask) << 8) + block.offsetY()) >> level,
            (((block.z() & mask) << 8) + block.offsetZ()) >> level,
            block.emission(), block.palette(), block.flame(), block.support(), block.surface(), block.spill());
    }
}
