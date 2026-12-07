package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.DirtyRegions.Column;
import io.github.lkjsxc.sunsunlantern.core.DirtyRegions.Section;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.HeldLight;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Scene;
import java.nio.ByteBuffer;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Coarse dependencies observed during the original voxel solve. Group reads
 * and receiver validity in four-block tiles to limit unrelated invalidation. */
public final class CoarseDependencies implements Scene {
    private static final int TILE_SHIFT = 2;
    private static final int PER_SECTION = 4;
    private static final int SECTION_SHIFT = 4 - TILE_SHIFT;
    private static final int TILES_PER_BYTE = 3;
    public static final int MASK_BYTES_PER_SECTION = 22;
    record Tile(int x, int y, int z) {
        static Tile at(int x, int y, int z) { return new Tile(x >> TILE_SHIFT, y >> TILE_SHIFT, z >> TILE_SHIFT); }
        Section section() { return new Section(x >> SECTION_SHIFT, y >> SECTION_SHIFT, z >> SECTION_SHIFT); }
    }
    private static final class Reads {
        final Set<Tile> tiles = new HashSet<>();
        Set<Tile> lights;
        final Set<Section> emitters = new HashSet<>();
    }
    private record Frozen(Set<Tile> tiles, Set<Section> emitters, Set<Tile> lights) {}

    /** Reverse edges between the actual Jacobi groups. The display tiles
     * are shared by multiple faces but never act as transport edges. */
    static final class Topology {
        private final Tile[] tiles;
        private final int[] offsets, receivers;

        Topology(Tile[] tiles, int[][] donors) {
            this.tiles = tiles;
            offsets = new int[tiles.length + 1];
            for (var edges : donors) for (int donor : edges) offsets[donor + 1]++;
            for (int i = 1; i < offsets.length; i++) offsets[i] += offsets[i - 1];
            receivers = new int[offsets[tiles.length]];
            int[] next = offsets.clone();
            for (int group = 0; group < donors.length; group++) for (int donor : donors[group])
                receivers[next[donor]++] = group;
        }

        void expand(Set<Tile> affected, int sweeps) {
            if (affected.isEmpty()) return;
            var frontier = new BitSet(tiles.length);
            for (int group = 0; group < tiles.length; group++)
                if (affected.contains(tiles[group])) frontier.set(group);
            var visited = (BitSet) frontier.clone();
            for (int sweep = 0; sweep < sweeps && !frontier.isEmpty(); sweep++) {
                var next = new BitSet(tiles.length);
                for (int group = frontier.nextSetBit(0); group >= 0; group = frontier.nextSetBit(group + 1)) {
                    for (int edge = offsets[group]; edge < offsets[group + 1]; edge++) {
                        int receiver = receivers[edge];
                        if (visited.get(receiver)) continue;
                        next.set(receiver);
                        affected.add(tiles[receiver]);
                    }
                }
                visited.or(next);
                frontier = next;
            }
        }

        long approximateBytes() {
            return 72L + 32L * tiles.length + 4L * receivers.length;
        }
    }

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
    @Override public boolean openSkyEdge(int x, int y, int z, int nextX, int nextZ) {
        track(x, y, z);
        return source.openSkyEdge(x, y, z, nextX, nextZ);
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
        return source.emitters(x, y, z);
    }

    @Override public void receivedLight(double x, double y, double z, boolean held) {
        if (active == null) return;
        if (active.lights == null) active.lights = new HashSet<>();
        int lx = (int) Math.floor(x), ly = (int) Math.floor(y), lz = (int) Math.floor(z);
        // A solid source's expanded emission position can straddle its block.
        int offset = held ? 0 : 1;
        for (int ty = (ly - offset) >> TILE_SHIFT; ty <= (ly + offset) >> TILE_SHIFT; ty++)
            for (int tz = (lz - offset) >> TILE_SHIFT; tz <= (lz + offset) >> TILE_SHIFT; tz++)
                for (int tx = (lx - offset) >> TILE_SHIFT; tx <= (lx + offset) >> TILE_SHIFT; tx++)
                    active.lights.add(new Tile(tx, ty, tz));
    }

    @Override public int emission(int x, int y, int z) {
        track(x, y, z);
        int emission = source.emission(x, y, z);
        if (emission != 0) receivedLight(x + .5, y + .5, z + .5, true);
        return emission;
    }
    @Override public List<HeldLight> heldLights() { return source.heldLights(); }

    Snapshot snapshot(int sweeps) {
        return snapshot(sweeps, null);
    }

    Snapshot snapshot(int sweeps, Topology topology) {
        var frozen = new HashMap<Tile, Frozen>();
        receivers.forEach((tile, reads) -> {
            var sourceReads = primary.get(tile);
            var cells = new HashSet<>(reads.tiles); var emitters = new HashSet<>(reads.emitters);
            if (sourceReads != null) { cells.addAll(sourceReads.tiles); emitters.addAll(sourceReads.emitters); }
            var lights = sourceReads == null || sourceReads.lights == null ? Set.<Tile>of() : Set.copyOf(sourceReads.lights);
            frozen.put(tile, new Frozen(Set.copyOf(cells), Set.copyOf(emitters), lights));
        });
        return new Snapshot(Map.copyOf(frozen), sweeps, topology);
    }

    long approximateBytes() {
        long bytes = 128;
        for (var reads : receivers.values())
            bytes += 192L + 48L * (reads.tiles.size() + reads.emitters.size());
        for (var reads : primary.values())
            bytes += 192L + 48L * (reads.tiles.size() + reads.emitters.size() + (reads.lights == null ? 0 : reads.lights.size()));
        return bytes;
    }

    /** Immutable evidence for one completed endpoint. */
    public static final class Snapshot {
        private final Map<Tile, Frozen> receivers;
        private final int sweeps;
        private final Topology topology;
        private Snapshot(Map<Tile, Frozen> receivers, int sweeps, Topology topology) {
            this.receivers = receivers; this.sweeps = sweeps; this.topology = topology;
        }
        private Set<Tile> affected(DirtyRegions dirty) {
            var affected = new HashSet<Tile>();
            if (dirty.isEmpty()) return affected;
            if (dirty.everything()) { affected.addAll(receivers.keySet()); return affected; }
            var tiles = new HashSet<Tile>();
            for (var voxel : dirty.voxels()) tiles.add(Tile.at(voxel.x(), voxel.y(), voxel.z()));
            var lights = new HashSet<Tile>();
            for (var source : dirty.sources()) lights.add(Tile.at(source.x(), source.y(), source.z()));
            var sections = dirty.sections();
            var columns = dirty.columns();
            receivers.forEach((receiver, reads) -> {
                if (!lights.isEmpty() && reads.lights.stream().anyMatch(lights::contains)) {
                    affected.add(receiver);
                    return;
                }
                for (var tile : reads.tiles) {
                    if (tiles.contains(tile) || !sections.isEmpty() && sections.contains(tile.section())
                        || !columns.isEmpty() && columns.contains(new Column(tile.x >> SECTION_SHIFT, tile.z >> SECTION_SHIFT))) {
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
            if (topology != null) topology.expand(affected, sweeps);
            return affected;
        }
        public Coverage coverage() { return new Coverage(this); }
        public long approximateBytes() {
            long bytes = 64 + (topology == null ? 0 : topology.approximateBytes());
            for (var reads : receivers.values())
                bytes += 128L + 40L * (reads.tiles.size() + reads.emitters.size() + reads.lights.size());
            return bytes;
        }
    }

    /** Render-thread validity belongs to one endpoint across its display roles. */
    public static final class Coverage {
        private final Snapshot dependencies;
        private final Set<Tile> revoked = new HashSet<>();
        private Coverage(Snapshot dependencies) { this.dependencies = dependencies; }
        public boolean revoke(DirtyRegions dirty) { return revoked.addAll(dependencies.affected(dirty)); }
        public boolean hasRevocations() { return !revoked.isEmpty(); }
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
            dirty.sourceVoxel((int) Math.floor(light.x()), (int) Math.floor(light.y()), (int) Math.floor(light.z()));
        return dirty;
    }

    /** The R8 grid stores a residency bit and three pairs of endpoint bits per byte. */
    public static void mask(byte[] known, int x, int y, int z, int width, int height, int depth,
                            ByteBuffer target, Coverage current, Coverage previous) {
        if (known.length != width * height * depth || target.remaining() < known.length * MASK_BYTES_PER_SECTION)
            throw new IllegalArgumentException("wrong coarse mask size");
        int start = target.position();
        for (byte present : known) for (int at = 0; at < MASK_BYTES_PER_SECTION; at++) target.put(present);
        mark(target, start, x, y, z, width, height, depth, current, 1);
        mark(target, start, x, y, z, width, height, depth, previous, 2);
    }

    private static void mark(ByteBuffer mask, int start, int x, int y, int z, int width, int height,
                             int depth, Coverage coverage, int bit) {
        if (coverage == null) return;
        for (var tile : coverage.revoked) {
            int sx = (tile.x >> SECTION_SHIFT) - x, sy = (tile.y >> SECTION_SHIFT) - y;
            int sz = (tile.z >> SECTION_SHIFT) - z;
            if (sx < 0 || sy < 0 || sz < 0 || sx >= width || sy >= height || sz >= depth) continue;
            int local = (tile.x & 3) + PER_SECTION * ((tile.z & 3) + PER_SECTION * (tile.y & 3));
            int at = start + MASK_BYTES_PER_SECTION * (sx + width * (sz + depth * sy)) + local / TILES_PER_BYTE;
            byte state = mask.get(at);
            if (state != 0) mask.put(at, (byte) (state | bit << (1 + 2 * (local % TILES_PER_BYTE))));
        }
    }
}
