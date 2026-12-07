package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.DirtyRegions.Column;
import io.github.lkjsxc.sunsunlantern.core.DirtyRegions.Section;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.HeldLight;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Scene;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Coarse dependencies observed during the original voxel solve. Group reads
 * and receiver validity in half-sections to limit unrelated invalidation. */
public final class CoarseDependencies implements Scene {
    public static final int TILES_PER_SECTION = 2;
    private static final int TILE_SHIFT = 3;
    private record Tile(int x, int y, int z) {
        static Tile at(int x, int y, int z) { return new Tile(x >> TILE_SHIFT, y >> TILE_SHIFT, z >> TILE_SHIFT); }
        Section section() { return new Section(x >> 1, y >> 1, z >> 1); }
    }
    private static final class Reads {
        final Set<Tile> tiles = new HashSet<>(), donors = new HashSet<>();
        final Set<Section> emitters = new HashSet<>();
    }
    private record Frozen(Set<Tile> tiles, Set<Section> emitters, Set<Tile> donors) {}

    private Scene source;
    private final Map<Tile, Reads> receivers = new HashMap<>(), primary = new HashMap<>();
    private boolean primaryMode;
    private Reads active;
    private Tile target, lastTile;
    private Section lastEmitterBin;

    CoarseDependencies(Scene source) { this.source = source; }

    void source(Scene next) {
        source = next;
        // Topology is reusable, but a new Sun/held source has new primary rays.
        // Old endpoints retain their frozen copies; history does not grow here.
        primary.clear(); primaryMode = false;
        active = null; target = lastTile = null; lastEmitterBin = null;
    }

    void primary() {
        if (primaryMode) return;
        primaryMode = true; active = null; target = lastTile = null; lastEmitterBin = null;
    }

    void receiver(int x, int y, int z) {
        int tx = x >> TILE_SHIFT, ty = y >> TILE_SHIFT, tz = z >> TILE_SHIFT;
        if (target != null && target.x == tx && target.y == ty && target.z == tz) return;
        target = new Tile(tx, ty, tz);
        active = (primaryMode ? primary : receivers).computeIfAbsent(target, ignored -> new Reads());
        active.tiles.add(target);
        lastTile = null; lastEmitterBin = null;
    }

    private void track(int x, int y, int z) {
        if (active == null) return;
        int tx = x >> TILE_SHIFT, ty = y >> TILE_SHIFT, tz = z >> TILE_SHIFT;
        if (lastTile != null && lastTile.x == tx && lastTile.y == ty && lastTile.z == tz) return;
        lastTile = new Tile(tx, ty, tz);
        active.tiles.add(lastTile);
    }

    @Override public int cell(int x, int y, int z) {
        track(x, y, z);
        return source.cell(x, y, z);
    }
    @Override public boolean openSky(int x, int y, int z) {
        track(x, y, z);
        return source.openSky(x, y, z);
    }
    @Override public List<Emitter> emitters(int x, int y, int z) {
        int sx = x >> 4, sy = y >> 4, sz = z >> 4;
        if (active != null && (lastEmitterBin == null || lastEmitterBin.x() != sx
            || lastEmitterBin.y() != sy || lastEmitterBin.z() != sz)) {
            lastEmitterBin = new Section(sx, sy, sz);
            // Bulk recapture must still compare all source bins. For a precise
            // edit the actual emitter positions below provide a smaller bound.
            for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++)
                active.emitters.add(new Section(sx + dx, sy + dy, sz + dz));
        }
        var lights = source.emitters(x, y, z);
        for (var light : lights) {
            if (Math.abs(light.x() - x - .5) > 13 || Math.abs(light.y() - y - .5) > 13
                || Math.abs(light.z() - z - .5) > 13) continue;
            // A solid source's expanded position may straddle its block or
            // the neighboring voxel whose opening made it visible.
            int lx = (int) Math.floor(light.x()), ly = (int) Math.floor(light.y()), lz = (int) Math.floor(light.z());
            for (int ty = (ly - 1) >> TILE_SHIFT; ty <= (ly + 1) >> TILE_SHIFT; ty++)
                for (int tz = (lz - 1) >> TILE_SHIFT; tz <= (lz + 1) >> TILE_SHIFT; tz++)
                    for (int tx = (lx - 1) >> TILE_SHIFT; tx <= (lx + 1) >> TILE_SHIFT; tx++)
                        track(tx << TILE_SHIFT, ty << TILE_SHIFT, tz << TILE_SHIFT);
        }
        return lights;
    }
    @Override public int emission(int x, int y, int z) {
        track(x, y, z);
        return source.emission(x, y, z);
    }
    @Override public List<HeldLight> heldLights() { return source.heldLights(); }

    void held(List<HeldLight> lights, double x, double y, double z) {
        for (var light : lights) {
            double dx = light.x() - x, dy = light.y() - y, dz = light.z() - z;
            if (dx * dx + dy * dy + dz * dz < light.reach() * light.reach())
                track((int) Math.floor(light.x()), (int) Math.floor(light.y()), (int) Math.floor(light.z()));
        }
    }

    void donor(int x, int y, int z) {
        if (active != null) active.donors.add(Tile.at(x, y, z));
    }

    Snapshot snapshot(int sweeps) {
        var frozen = new HashMap<Tile, Frozen>();
        receivers.forEach((tile, reads) -> {
            var sourceReads = primary.get(tile);
            var cells = new HashSet<>(reads.tiles); var emitters = new HashSet<>(reads.emitters);
            if (sourceReads != null) { cells.addAll(sourceReads.tiles); emitters.addAll(sourceReads.emitters); }
            frozen.put(tile, new Frozen(Set.copyOf(cells), Set.copyOf(emitters), Set.copyOf(reads.donors)));
        });
        return new Snapshot(Map.copyOf(frozen), sweeps);
    }

    long approximateBytes() {
        long bytes = 128;
        for (var reads : receivers.values())
            bytes += 192L + 48L * (reads.tiles.size() + reads.emitters.size() + reads.donors.size());
        for (var reads : primary.values())
            bytes += 192L + 48L * (reads.tiles.size() + reads.emitters.size());
        return bytes;
    }

    /** Immutable evidence for one completed endpoint. */
    public static final class Snapshot {
        private final Map<Tile, Frozen> receivers;
        private final int sweeps;
        private Snapshot(Map<Tile, Frozen> receivers, int sweeps) {
            this.receivers = receivers; this.sweeps = sweeps;
        }
        private Set<Tile> affected(DirtyRegions dirty) {
            var affected = new HashSet<Tile>();
            if (dirty.isEmpty()) return affected;
            if (dirty.everything()) { affected.addAll(receivers.keySet()); return affected; }
            var tiles = new HashSet<Tile>();
            for (var voxel : dirty.voxels()) tiles.add(Tile.at(voxel.x(), voxel.y(), voxel.z()));
            var sections = dirty.sections();
            var columns = dirty.columns();
            receivers.forEach((receiver, reads) -> {
                for (var tile : reads.tiles) {
                    if (tiles.contains(tile) || !sections.isEmpty() && sections.contains(tile.section())
                        || !columns.isEmpty() && columns.contains(new Column(tile.x >> 1, tile.z >> 1))) {
                        affected.add(receiver);
                        return;
                    }
                }
                if (!sections.isEmpty() || !columns.isEmpty()) for (var emitter : reads.emitters) {
                    if (sections.contains(emitter) || columns.contains(new Column(emitter.x(), emitter.z()))) {
                        affected.add(receiver);
                        return;
                    }
                }
            });
            // One synchronous expansion per Jacobi order; the tiles themselves
            // already conservatively combine multiple receiver faces.
            for (int order = 0; order < sweeps && !affected.isEmpty(); order++) {
                var prior = Set.copyOf(affected);
                receivers.forEach((receiver, reads) -> {
                    if (!prior.contains(receiver) && reads.donors.stream().anyMatch(prior::contains))
                        affected.add(receiver);
                });
                if (affected.size() == prior.size()) break;
            }
            return affected;
        }
        public Coverage coverage() { return new Coverage(this); }
        public long approximateBytes() {
            long bytes = 64;
            for (var reads : receivers.values())
                bytes += 128L + 40L * (reads.tiles.size() + reads.emitters.size() + reads.donors.size());
            return bytes;
        }
    }

    /** Render-thread validity belongs to one endpoint across its display roles. */
    public static final class Coverage {
        private final Snapshot dependencies;
        private final Set<Tile> revoked = new HashSet<>();
        private Coverage(Snapshot dependencies) { this.dependencies = dependencies; }
        public boolean revoke(DirtyRegions dirty) { return revoked.addAll(dependencies.affected(dirty)); }
        public boolean validAt(int x, int y, int z) { return !revoked.contains(Tile.at(x, y, z)); }
        public long approximateBytes() { return dependencies.approximateBytes() + 48L * revoked.size(); }
    }

    /** Removing a held source must also revoke its older displayed positions.
     * Without hand identity either retained source may be the removed item. */
    public static DirtyRegions heldRemoval(List<HeldLight> before, List<HeldLight> after,
                                           List<HeldLight> current, List<HeldLight> previous) {
        var dirty = DirtyRegions.empty();
        if (before.size() <= after.size()) return dirty;
        for (var lights : List.of(before, current, previous)) for (var light : lights)
            dirty.voxel((int) Math.floor(light.x()), (int) Math.floor(light.y()), (int) Math.floor(light.z()));
        return dirty;
    }

    /** Expand section residency into the R8 tile grid and apply endpoint validity. */
    public static void mask(byte[] known, int x, int y, int z, int width, int height, int depth,
                            ByteBuffer target, Coverage current, Coverage previous) {
        if (known.length != width * height * depth || target.remaining() < known.length * 8)
            throw new IllegalArgumentException("wrong coarse mask size");
        for (int ty = 0; ty < height * 2; ty++) for (int tz = 0; tz < depth * 2; tz++)
            for (int tx = 0; tx < width; tx++) {
                byte present = known[tx + width * ((tz >> 1) + depth * (ty >> 1))];
                target.put(present).put(present);
            }
        mark(target, x * 2, y * 2, z * 2, width * 2, height * 2, depth * 2, current, 2);
        mark(target, x * 2, y * 2, z * 2, width * 2, height * 2, depth * 2, previous, 4);
    }

    private static void mark(ByteBuffer mask, int x, int y, int z, int width, int height, int depth,
                             Coverage coverage, int bit) {
        if (coverage == null) return;
        int start = mask.position() - width * height * depth;
        for (var tile : coverage.revoked) {
            int lx = tile.x - x, ly = tile.y - y, lz = tile.z - z;
            if (lx < 0 || ly < 0 || lz < 0 || lx >= width || ly >= height || lz >= depth) continue;
            int at = start + lx + width * (lz + depth * ly);
            byte state = mask.get(at);
            if (state != 0) mask.put(at, (byte) (state | bit));
        }
    }
}
