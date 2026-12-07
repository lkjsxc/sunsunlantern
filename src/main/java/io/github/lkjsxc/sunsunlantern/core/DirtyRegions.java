package io.github.lkjsxc.sunsunlantern.core;

import java.util.HashSet;
import java.util.Set;

/** Coalesced geometry changes between two snapshots. Coordinates are world section
 * coordinates (16 cubed). A column includes every section height, for a changed
 * sky-height column or a chunk arrival/unload. Emitter-only changes need no regions.
 * A caller must include every changed cell/material and every changed openSky result;
 * use all() when the capture cannot establish a complete delta. */
public final class DirtyRegions {
    record Voxel(int x, int y, int z) {}
    record Section(int x, int y, int z) {}
    record Column(int x, int z) {}

    private final Set<Voxel> voxels = new HashSet<>(), sky = new HashSet<>(), sources = new HashSet<>(), held = new HashSet<>();
    private final Set<Section> sections = new HashSet<>();
    private final Set<Column> columns = new HashSet<>();
    private boolean all;

    /** A complete delta containing no geometry changes (emitter-only update). */
    public static DirtyRegions empty() { return new DirtyRegions(); }

    public static DirtyRegions all() {
        var dirty = new DirtyRegions();
        dirty.all = true;
        return dirty;
    }

    public DirtyRegions section(int x, int y, int z) {
        if (!all && !columns.contains(new Column(x, z))) sections.add(new Section(x, y, z));
        return this;
    }

    public DirtyRegions block(int x, int y, int z) {
        return section(x >> 4, y >> 4, z >> 4);
    }

    /** Preserve the tighter footprint of a client coarse block edit. */
    public DirtyRegions voxel(int x, int y, int z) {
        if (!all) voxels.add(new Voxel(x, y, z));
        return this;
    }

    /** A heightmap change altered sky visibility at this coordinate. */
    public DirtyRegions skyVoxel(int x, int y, int z) {
        if (!all) sky.add(new Voxel(x, y, z));
        return this;
    }

    /** A removed light whose voxel material may be unchanged. */
    public DirtyRegions sourceVoxel(int x, int y, int z) {
        if (!all) sources.add(new Voxel(x, y, z));
        return this;
    }

    DirtyRegions heldVoxel(int x, int y, int z) {
        if (!all) held.add(new Voxel(x, y, z));
        return this;
    }

    public DirtyRegions column(int x, int z) {
        if (!all && columns.add(new Column(x, z))) sections.removeIf(s -> s.x == x && s.z == z);
        return this;
    }

    public DirtyRegions blockColumn(int x, int z) {
        return column(x >> 4, z >> 4);
    }

    public DirtyRegions addAll(DirtyRegions other) {
        if (other == this || all) return this;
        if (other.all) {
            all = true;
            voxels.clear();
            sky.clear();
            sources.clear();
            held.clear();
            sections.clear();
            columns.clear();
        } else {
            for (var column : other.columns) column(column.x, column.z);
            for (var section : other.sections) section(section.x, section.y, section.z);
            voxels.addAll(other.voxels);
            sky.addAll(other.sky);
            sources.addAll(other.sources);
            held.addAll(other.held);
        }
        return this;
    }

    DirtyRegions withoutSources() {
        var result = empty().addAll(this);
        result.sources.clear();
        result.held.clear();
        return result;
    }

    DirtyRegions unresolvedSources(boolean placedAttributed) {
        var result = empty();
        if (!placedAttributed) result.sources.addAll(sources);
        result.sources.addAll(held);
        return result;
    }

    /** Whether a change to terrain, sky height or a placed light lies in the inclusive
     * range of sections. A column has every height. Held lights are not terrain. */
    public boolean touches(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        if (all) return true;
        for (var set : java.util.List.of(voxels, sky, sources)) for (var voxel : set) {
            int x = voxel.x >> 4, y = voxel.y >> 4, z = voxel.z >> 4;
            if (x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ) return true;
        }
        for (var section : sections)
            if (section.x >= minX && section.x <= maxX && section.y >= minY && section.y <= maxY
                && section.z >= minZ && section.z <= maxZ) return true;
        for (var column : columns)
            if (column.x >= minX && column.x <= maxX && column.z >= minZ && column.z <= maxZ) return true;
        return false;
    }

    /** Counts and one example of each kind, for timing logs. */
    @Override public String toString() {
        if (all) return "all";
        return "voxels=" + voxels.size() + first(voxels) + " sky=" + sky.size() + first(sky)
            + " sources=" + sources.size() + first(sources) + " held=" + held.size() + first(held)
            + " sections=" + sections.size() + first(sections) + " columns=" + columns.size() + first(columns);
    }

    private static String first(Set<?> set) { return set.isEmpty() ? "" : set.iterator().next().toString(); }

    public boolean isEmpty() {
        return !all && voxels.isEmpty() && sky.isEmpty() && sources.isEmpty() && held.isEmpty() && sections.isEmpty() && columns.isEmpty();
    }
    boolean everything() { return all; }
    Set<Voxel> voxels() { return voxels; }
    Set<Voxel> sky() { return sky; }
    Set<Voxel> sources() { return sources; }
    Set<Section> sections() { return sections; }
    Set<Column> columns() { return columns; }
}
