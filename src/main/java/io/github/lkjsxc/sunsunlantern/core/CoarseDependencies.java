package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.DirtyRegions.Column;
import io.github.lkjsxc.sunsunlantern.core.DirtyRegions.Section;
import io.github.lkjsxc.sunsunlantern.core.DirtyRegions.Voxel;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.HeldLight;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Scene;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Coarse dependencies observed during the original voxel solve. Each read
 * identifies its exact voxel within a packed four-block dependency tile. */
public final class CoarseDependencies implements Scene {
    private static final int TILE_SHIFT = 2;
    private static final int PER_SECTION = 4;
    private static final int SECTION_SHIFT = 4 - TILE_SHIFT;
    private static final int TILES_PER_BYTE = 3;
    public static final int MASK_BYTES_PER_SECTION = 22;
    record Tile(int x, int y, int z) {
        static Tile at(int x, int y, int z) { return new Tile(x >> TILE_SHIFT, y >> TILE_SHIFT, z >> TILE_SHIFT); }
        Section section() { return new Section(x >> SECTION_SHIFT, y >> SECTION_SHIFT, z >> SECTION_SHIFT); }
        Column column() { return new Column(x >> SECTION_SHIFT, z >> SECTION_SHIFT); }
    }
    private static class Contacts {
        final Int2LongOpenHashMap cells = new Int2LongOpenHashMap(4);
        Int2LongOpenHashMap sky;
    }
    private static final class Reads extends Contacts {
        Set<Tile> lights;
        Set<Section> skyEdges;
        final Set<Section> emitters = new HashSet<>();
    }
    private record RayContacts(Footprint cells, Footprint sky) {
        private static final RayContacts EMPTY = new RayContacts(Footprint.EMPTY, Footprint.EMPTY);

        static RayContacts freeze(Contacts reads) {
            if (reads.cells.isEmpty() && (reads.sky == null || reads.sky.isEmpty())) return EMPTY;
            return new RayContacts(Footprint.freeze(reads.cells), Footprint.freeze(reads.sky));
        }

        boolean overlaps(long[] materials, long[] heights, BitSet broad) {
            return cells.overlaps(materials, broad) || sky.overlaps(heights, broad);
        }

        long approximateBytes() { return this == EMPTY ? 0 : 24 + cells.approximateBytes() + sky.approximateBytes(); }
    }
    private record GroupContacts(RayContacts sky, RayContacts donors) {}
    private record Footprint(int[] tiles, long[] masks) {
        private static final Footprint EMPTY = new Footprint(new int[0], new long[0]);

        static Footprint freeze(Int2LongOpenHashMap reads) {
            if (reads == null || reads.isEmpty()) return EMPTY;
            int[] tiles = new int[reads.size()];
            long[] masks = new long[reads.size()];
            int at = 0;
            var entries = reads.int2LongEntrySet().fastIterator();
            while (entries.hasNext()) {
                var entry = entries.next();
                tiles[at] = entry.getIntKey();
                masks[at++] = entry.getLongValue();
            }
            return new Footprint(tiles, masks);
        }

        boolean overlaps(long[] dirty, BitSet broad) {
            if (dirty == null && broad.isEmpty()) return false;
            for (int i = 0; i < tiles.length; i++) {
                int at = tiles[i];
                if (broad.get(at) || dirty != null && (dirty[at] & masks[i]) != 0) return true;
            }
            return false;
        }

        long approximateBytes() { return this == EMPTY ? 0 : 56L + 12L * tiles.length; }
    }
    private record Frozen(Footprint cells, Footprint sky, Set<Section> emitters,
                          Set<Section> skyEdges, Set<Tile> lights) {}

    /** Reverse edges between the actual Jacobi groups. The display tiles
     * are shared by multiple faces but never act as transport edges. */
    static final class Topology {
        static final int PROOF_FIELDS = 7;
        static final int LATER_ROUNDING = 1;
        static final int FIRST_ROUNDING = 6;
        private final Tile[] tiles;
        private final int[] offsets, receivers;
        private final short[] groupFaces, transferWeights;

        Topology(Tile[] tiles, int[][] donors, short[] groupFaces) {
            this(tiles, donors, groupFaces, null);
        }

        Topology(Tile[] tiles, int[][] donors, short[] groupFaces, short[][] weights) {
            this.tiles = tiles;
            this.groupFaces = groupFaces;
            offsets = new int[tiles.length + 1];
            for (var edges : donors) for (int donor : edges) offsets[donor + 1]++;
            for (int i = 1; i < offsets.length; i++) offsets[i] += offsets[i - 1];
            receivers = new int[offsets[tiles.length]];
            transferWeights = weights == null ? null : new short[receivers.length];
            int[] next = offsets.clone();
            for (int group = 0; group < donors.length; group++) {
                for (int edge = 0; edge < donors[group].length; edge++) {
                    int at = next[donors[group][edge]]++;
                    receivers[at] = group;
                    if (weights != null) transferWeights[at] = weights[group][edge];
                }
            }
        }

        static short groupFaces(CoarseField.Key key, int members) {
            int local = (key.x() & 3) | (key.y() & 3) << 2 | (key.z() & 3) << 4;
            return (short) (local | key.normal() << 6 | members << 9);
        }

        void markFaces(int group, CoarseAtlas atlas, BitSet slots) {
            Tile tile = tiles[group];
            int code = groupFaces[group];
            int x = (tile.x << TILE_SHIFT) + (code & 3);
            int y = (tile.y << TILE_SHIFT) + ((code >>> 2) & 3);
            int z = (tile.z << TILE_SHIFT) + ((code >>> 4) & 3);
            int normal = (code >>> 6) & 7;
            for (int members = code >>> 9; members != 0; members &= members - 1) {
                int lane = Integer.numberOfTrailingZeros(members);
                int u = lane & 1, v = lane >>> 1;
                int slot = switch (normal / 2) {
                    case 0 -> atlas.slot(x + u, y, z + v, normal);
                    case 1 -> atlas.slot(x + u, y + v, z, normal);
                    default -> atlas.slot(x, y + u, z + v, normal);
                };
                if (slot >= 0) slots.set(slot);
            }
        }

        BitSet expand(BitSet frontier, int sweeps) {
            var visited = (BitSet) frontier.clone();
            for (int sweep = 0; sweep < sweeps && !frontier.isEmpty(); sweep++) {
                var next = new BitSet(tiles.length);
                for (int group = frontier.nextSetBit(0); group >= 0; group = frontier.nextSetBit(group + 1)) {
                    for (int edge = offsets[group]; edge < offsets[group + 1]; edge++) {
                        int receiver = receivers[edge];
                        if (visited.get(receiver)) continue;
                        next.set(receiver);
                    }
                }
                visited.or(next);
                frontier = next;
            }
            return visited;
        }

        BitSet expand(BitSet seeds, BitSet primarySeeds, BitSet skySeeds, BitSet donorSeeds,
                      int sweeps, float[] proof) {
            if (proof == null || transferWeights == null || seeds.isEmpty()) return expand(seeds, sweeps);
            var first = new double[tiles.length];
            var incoming = new double[tiles.length];
            var next = new double[tiles.length];
            var frontier = (BitSet) seeds.clone();
            for (int order = 1; order <= sweeps; order++) {
                var reached = new BitSet(tiles.length);
                for (int group = frontier.nextSetBit(0); group >= 0; group = frontier.nextSetBit(group + 1)) {
                    int base = group * PROOF_FIELDS;
                    double loss = incoming[group];
                    if (primarySeeds.get(group)) loss = proof[base];
                    else {
                        // Sky rays leave the beam intact. Donor rays can only
                        // remove indirect light, which feeds the following sweep.
                        if (order > 1 && donorSeeds.get(group)) loss = proof[base + 4];
                        if (skySeeds.get(group) && proof[base + 5] > 0) loss = Math.nextUp(loss + proof[base + 5]);
                    }
                    if (loss == 0) continue;
                    for (int edge = offsets[group]; edge < offsets[group + 1]; edge++) {
                        int receiver = receivers[edge];
                        if (primarySeeds.get(receiver) || donorSeeds.get(receiver) || transferWeights[edge] == 0) continue;
                        double weight = Short.toUnsignedInt(transferWeights[edge]) / 65535.0;
                        next[receiver] = Math.nextUp(next[receiver] + loss * weight);
                        reached.set(receiver);
                    }
                }
                int roundingField = order == 1 ? FIRST_ROUNDING : LATER_ROUNDING;
                for (int group = reached.nextSetBit(0); group >= 0; group = reached.nextSetBit(group + 1))
                    next[group] = Math.nextUp(next[group] + proof[group * PROOF_FIELDS + roundingField]);
                if (order == 1) System.arraycopy(next, 0, first, 0, next.length);
                double[] scratch = incoming;
                incoming = next;
                next = scratch;
                java.util.Arrays.fill(next, 0);
                reached.or(seeds);
                frontier = reached;
            }
            var affected = (BitSet) seeds.clone();
            for (int group = frontier.nextSetBit(0); group >= 0; group = frontier.nextSetBit(group + 1)) {
                int base = group * PROOF_FIELDS;
                // Removing old light only decreases each cumulative sum. The
                // higher-order layer subtracts the first sum, so losing both
                // sums cannot change that layer by more than the larger loss.
                double later = Math.max(incoming[group], first[group]);
                if (first[group] > 0 && first[group] >= proof[base + 2]
                    || later > 0 && later >= proof[base + 3])
                    affected.set(group);
            }
            return affected;
        }

        long approximateBytes() {
            return 72L + 34L * tiles.length + (transferWeights == null ? 4L : 6L) * receivers.length;
        }
    }

    private Scene source;
    private final Map<Tile, Reads> receivers = new HashMap<>(), primary = new HashMap<>();
    private final Map<Tile, Integer> tileIds = new HashMap<>();
    private final List<Tile> tiles = new ArrayList<>();
    private final Contacts skyLinkReads = new Contacts();
    private final Contacts donorLinkReads = new Contacts();
    private final Contacts linkRayReads = new Contacts();
    private GroupContacts[] groupContacts;
    private int link = -1;
    private Map<Tile, Frozen> frozenTopology;
    private int topologyTileCount;
    private boolean primaryMode;
    private Reads active;
    private Tile target, lastTile;
    private long cellReads, skyReads;
    private Section lastEmitterBin;

    // Without evidence this only forwards reads and collects placed light.
    private final boolean recording;

    CoarseDependencies(Scene source) { this(source, true); }
    CoarseDependencies(Scene source, boolean recording) { this.source = source; this.recording = recording; }

    void source(Scene next) {
        flush();
        source = next;
        // Topology is reusable, but a new Sun/held source has new primary rays.
        // Old endpoints retain their frozen copies; history does not grow here.
        if (frozenTopology != null) while (tiles.size() > topologyTileCount) tileIds.remove(tiles.removeLast());
        primary.clear(); primaryMode = false;
        active = null; target = lastTile = null; lastEmitterBin = null;
    }

    void primary() {
        if (primaryMode) return;
        flush();
        if (frozenTopology == null) topologyTileCount = tiles.size();
        primaryMode = true; active = null; target = lastTile = null; lastEmitterBin = null;
    }

    void linkGroups(int count) {
        if (recording) groupContacts = new GroupContacts[count];
    }

    void link(int group) {
        if (!recording || link == group) return;
        finishLink();
        link = group;
    }

    void finishLink() {
        if (link < 0) return;
        groupContacts[link] = new GroupContacts(RayContacts.freeze(skyLinkReads), RayContacts.freeze(donorLinkReads));
        clear(skyLinkReads);
        clear(donorLinkReads);
        link = -1;
    }

    void finishLinkRay(boolean sky, boolean donor) {
        flush();
        // A blocked or unsampled ray supplies no retained light to revoke.
        if (sky || donor) {
            Contacts reads = sky ? skyLinkReads : donorLinkReads;
            merge(reads.cells, linkRayReads.cells);
            if (linkRayReads.sky != null && !linkRayReads.sky.isEmpty()) {
                if (reads.sky == null) reads.sky = new Int2LongOpenHashMap(4);
                merge(reads.sky, linkRayReads.sky);
            }
        }
        clear(linkRayReads);
    }

    private static void clear(Contacts reads) {
        reads.cells.clear();
        if (reads.sky != null) reads.sky.clear();
    }

    private static void merge(Int2LongOpenHashMap into, Int2LongOpenHashMap from) {
        var entries = from.int2LongEntrySet().fastIterator();
        while (entries.hasNext()) {
            var entry = entries.next();
            int tile = entry.getIntKey();
            into.put(tile, into.get(tile) | entry.getLongValue());
        }
    }

    void receiver(int x, int y, int z) {
        if (!recording) return;
        int tx = x >> TILE_SHIFT, ty = y >> TILE_SHIFT, tz = z >> TILE_SHIFT;
        if (target != null && target.x == tx && target.y == ty && target.z == tz) return;
        flush();
        target = new Tile(tx, ty, tz);
        active = (primaryMode ? primary : receivers).computeIfAbsent(target, ignored -> new Reads());
        lastTile = null; lastEmitterBin = null;
    }

    private static long voxelBit(int x, int y, int z) {
        return 1L << ((x & 3) + PER_SECTION * ((z & 3) + PER_SECTION * (y & 3)));
    }

    private void track(int x, int y, int z, boolean sky) {
        if (active == null) return;
        int tx = x >> TILE_SHIFT, ty = y >> TILE_SHIFT, tz = z >> TILE_SHIFT;
        if (lastTile == null || lastTile.x != tx || lastTile.y != ty || lastTile.z != tz) {
            flush();
            lastTile = new Tile(tx, ty, tz);
        }
        if (sky) skyReads |= voxelBit(x, y, z);
        else cellReads |= voxelBit(x, y, z);
    }

    private void flush() {
        if (cellReads == 0 && skyReads == 0) return;
        Integer id = tileIds.get(lastTile);
        if (id == null) {
            id = tiles.size();
            tileIds.put(lastTile, id);
            tiles.add(lastTile);
        }
        int index = id;
        Contacts contacts = link >= 0 ? linkRayReads : active;
        if (cellReads != 0) contacts.cells.put(index, contacts.cells.get(index) | cellReads);
        if (skyReads != 0) {
            if (contacts.sky == null) contacts.sky = new Int2LongOpenHashMap(4);
            contacts.sky.put(index, contacts.sky.get(index) | skyReads);
        }
        cellReads = skyReads = 0;
    }

    void receiverMaterial(int x, int y, int z) { track(x, y, z, false); }

    @Override public int cell(int x, int y, int z) {
        track(x, y, z, false);
        return source.cell(x, y, z);
    }
    @Override public boolean openSky(int x, int y, int z) {
        track(x, y, z, true);
        return source.openSky(x, y, z);
    }
    @Override public boolean openSkyEdge(int x, int y, int z, int nextX, int nextZ) {
        boolean open = source.openSkyEdge(x, y, z, nextX, nextZ);
        if (open && active != null) {
            if (active.skyEdges == null) active.skyEdges = new HashSet<>();
            active.skyEdges.add(new Section(x >> 4, y >> 4, z >> 4));
        }
        return open;
    }
    @Override public List<Emitter> emitters(int x, int y, int z) {
        int sx = x >> 4, sy = y >> 4, sz = z >> 4;
        if (active != null && (lastEmitterBin == null || lastEmitterBin.x() != sx
            || lastEmitterBin.y() != sy || lastEmitterBin.z() != sz)) {
            lastEmitterBin = new Section(sx, sy, sz);
            active.emitters.add(lastEmitterBin);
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

    private Map<Voxel, VoxelTransport.Spectrum> placedLight;

    @Override public void receivedPlacedLight(Emitter emitter, float strength) {
        Scene.super.receivedPlacedLight(emitter, strength);
        if (placedLight == null) placedLight = new HashMap<>();
        var position = new Voxel(emitter.blockX(), emitter.blockY(), emitter.blockZ());
        var rgb = new VoxelTransport.Spectrum(emitter.red() * strength, emitter.green() * strength, emitter.blue() * strength);
        placedLight.merge(position, rgb, CoarseSourceEdits::add);
    }

    Map<Voxel, VoxelTransport.Spectrum> takePlacedLight() {
        var light = placedLight;
        placedLight = null;
        return light == null ? Map.of() : light;
    }

    @Override public int emission(int x, int y, int z) {
        track(x, y, z, false);
        int emission = source.emission(x, y, z);
        if (emission != 0) receivedLight(x + .5, y + .5, z + .5, true);
        return emission;
    }
    @Override public List<HeldLight> heldLights() { return source.heldLights(); }

    Snapshot snapshot(int sweeps) {
        return snapshot(sweeps, null, null);
    }

    Snapshot snapshot(int sweeps, Topology topology) {
        return snapshot(sweeps, topology, null);
    }

    Snapshot snapshot(int sweeps, Topology topology, float[] proof) {
        flush();
        if (frozenTopology == null) {
            if (!primaryMode) topologyTileCount = tiles.size();
            frozenTopology = freeze(receivers);
            receivers.clear();
        }
        var frozenPrimary = freeze(primary);
        primary.clear();
        active = null; target = lastTile = null;
        return new Snapshot(tiles.toArray(Tile[]::new), frozenTopology, frozenPrimary,
            groupContacts, sweeps, topology, proof);
    }

    private static Map<Tile, Frozen> freeze(Map<Tile, Reads> all) {
        var frozen = new HashMap<Tile, Frozen>();
        all.forEach((tile, reads) -> frozen.put(tile, new Frozen(
            Footprint.freeze(reads.cells), Footprint.freeze(reads.sky), Set.copyOf(reads.emitters),
            reads.skyEdges == null ? Set.of() : Set.copyOf(reads.skyEdges),
            reads.lights == null ? Set.of() : Set.copyOf(reads.lights))));
        return Map.copyOf(frozen);
    }

    long approximateBytes() {
        long bytes = 128L + 80L * tiles.size();
        for (var phase : List.of(receivers, primary)) for (var reads : phase.values()) {
            bytes += 192L + 24L * reads.cells.size() + 48L * reads.emitters.size();
            if (reads.sky != null) bytes += 80L + 24L * reads.sky.size();
            if (reads.skyEdges != null) bytes += 48L * reads.skyEdges.size();
            if (reads.lights != null) bytes += 48L * reads.lights.size();
        }
        return bytes;
    }

    /** Immutable evidence for one completed endpoint. */
    public static final class Snapshot {
        private final Tile[] tiles;
        private final Map<Tile, Frozen> geometry, primary;
        private final GroupContacts[] groupContacts;
        private final int sweeps;
        private final Topology topology;
        private final float[] proof;
        private final long ownBytes, sharedBytes;

        private Snapshot(Tile[] tiles, Map<Tile, Frozen> geometry, Map<Tile, Frozen> primary,
                         GroupContacts[] groupContacts, int sweeps, Topology topology, float[] proof) {
            this.tiles = tiles; this.geometry = geometry; this.primary = primary;
            this.groupContacts = groupContacts;
            this.sweeps = sweeps; this.topology = topology; this.proof = proof;
            ownBytes = 64L + 4L * tiles.length + footprintBytes(primary) + (proof == null ? 0 : 16L + 4L * proof.length);
            long size = footprintBytes(geometry) + (topology == null ? 0 : topology.approximateBytes());
            if (groupContacts != null) for (var contacts : groupContacts)
                size += 28L + contacts.sky.approximateBytes() + contacts.donors.approximateBytes();
            sharedBytes = size;
        }

        private static long footprintBytes(Map<Tile, Frozen> readsByTile) {
            long size = 0;
            for (var reads : readsByTile.values())
                size += 88L + reads.cells.approximateBytes() + reads.sky.approximateBytes()
                    + 40L * (reads.emitters.size() + reads.skyEdges.size() + reads.lights.size());
            return size;
        }

        private long[] dirtyMasks(Set<Voxel> changed) {
            if (changed.isEmpty()) return null;
            var masks = new HashMap<Tile, Long>();
            for (var voxel : changed) masks.merge(Tile.at(voxel.x(), voxel.y(), voxel.z()),
                voxelBit(voxel.x(), voxel.y(), voxel.z()), (a, b) -> a | b);
            var result = new long[tiles.length];
            for (int i = 0; i < tiles.length; i++) result[i] = masks.getOrDefault(tiles[i], 0L);
            return result;
        }

        private BitSet affected(DirtyRegions dirty, Set<Tile> affected, boolean boundLoss) {
            if (dirty.isEmpty()) return new BitSet();
            if (dirty.everything()) { affected.addAll(geometry.keySet()); return new BitSet(); }
            long[] cells = dirtyMasks(dirty.voxels()), sky = dirtyMasks(dirty.sky());
            var lights = new HashSet<Tile>();
            for (var source : dirty.sources()) lights.add(Tile.at(source.x(), source.y(), source.z()));
            var sections = dirty.sections();
            var columns = dirty.columns();
            var broad = new BitSet(tiles.length);
            if (!sections.isEmpty() || !columns.isEmpty()) for (int i = 0; i < tiles.length; i++)
                if (sections.contains(tiles[i].section()) || columns.contains(tiles[i].column())) broad.set(i);

            // A queried emitter bin receives lights from its 26 neighbors too.
            var emitterSections = new HashSet<Section>();
            var emitterColumns = new HashSet<Column>();
            for (var section : sections) for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++)
                for (int dy = -1; dy <= 1; dy++)
                    emitterSections.add(new Section(section.x() + dx, section.y() + dy, section.z() + dz));
            for (var column : columns) for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++)
                emitterColumns.add(new Column(column.x() + dx, column.z() + dz));
            // The horizontal sky exit certifies a full section, so a precise
            // material or height edit anywhere in it can invalidate the proof.
            var editedEdges = new HashSet<>(sections);
            for (var set : List.of(dirty.voxels(), dirty.sky())) for (var voxel : set)
                editedEdges.add(new Section(voxel.x() >> 4, voxel.y() >> 4, voxel.z() >> 4));

            for (var phase : List.of(geometry, primary)) phase.forEach((receiver, reads) -> {
                if (affected.contains(receiver)) return;
                if (reads.cells.overlaps(cells, broad) || reads.sky.overlaps(sky, broad)
                    || !lights.isEmpty() && reads.lights.stream().anyMatch(lights::contains)) {
                    affected.add(receiver); return;
                }
                if (!editedEdges.isEmpty() || !columns.isEmpty()) for (var edge : reads.skyEdges) {
                    if (editedEdges.contains(edge) || columns.contains(new Column(edge.x(), edge.z()))) {
                        affected.add(receiver); return;
                    }
                }
                if (!emitterSections.isEmpty() || !emitterColumns.isEmpty()) for (var emitter : reads.emitters) {
                    if (emitterSections.contains(emitter) || emitterColumns.contains(new Column(emitter.x(), emitter.z()))) {
                        affected.add(receiver); return;
                    }
                }
            });
            if (topology != null) {
                var seeds = new BitSet(topology.tiles.length);
                var primarySeeds = new BitSet(topology.tiles.length);
                var skySeeds = new BitSet(topology.tiles.length);
                var donorSeeds = new BitSet(topology.tiles.length);
                for (int group = 0; group < topology.tiles.length; group++) {
                    GroupContacts contacts = groupContacts == null ? null : groupContacts[group];
                    if (affected.contains(topology.tiles[group])) primarySeeds.set(group);
                    else if (contacts != null) {
                        if (contacts.sky.overlaps(cells, sky, broad)) skySeeds.set(group);
                        if (contacts.donors.overlaps(cells, sky, broad)) donorSeeds.set(group);
                    }
                }
                seeds.or(primarySeeds);
                seeds.or(skySeeds);
                seeds.or(donorSeeds);
                return topology.expand(seeds, primarySeeds, skySeeds, donorSeeds, sweeps, boundLoss ? proof : null);
            }
            return new BitSet();
        }
        public Coverage coverage() { return new Coverage(this, null); }
        public Coverage coverage(CoarseAtlas atlas) { return new Coverage(this, atlas); }
        public long approximateBytes() { return ownBytes + sharedBytes; }
        public long referencedBytes(IdentityHashMap<Object, Boolean> seen) {
            if (seen.put(this, Boolean.TRUE) != null) return 0;
            Object shared = topology == null ? geometry : topology;
            return ownBytes + (seen.put(shared, Boolean.TRUE) == null ? sharedBytes : 0);
        }
    }

    /** Render-thread validity belongs to one endpoint across its display roles. */
    public static final class Coverage {
        private final Snapshot dependencies;
        private final CoarseAtlas atlas;
        private final Set<Tile> revoked = new HashSet<>();
        private final Set<Tile> precise = new HashSet<>();
        private final Set<Tile> sourceTiles = new HashSet<>();
        private final BitSet sourceFaces = new BitSet();
        private final BitSet revokedFaces = new BitSet();
        private CoarseSourceEdits.Publication sourceEdits;
        private DirtyRegions preciseEdits = DirtyRegions.empty();

        private Coverage(Snapshot dependencies, CoarseAtlas atlas) {
            this.dependencies = dependencies;
            this.atlas = atlas;
        }

        public boolean revoke(DirtyRegions dirty) {
            boolean geometry = revokeGeometry(dirty.withoutSources());
            boolean attributed = atlas != null && atlas.hasPlacedLightEvidence();
            if (attributed && !dirty.sources().isEmpty()) {
                if (sourceEdits == null) sourceEdits = new CoarseSourceEdits.Publication();
                geometry |= atlas.removePlacedLight(sourceEdits, dirty.sources(),
                    face -> precise.add(Tile.at(face.x(), face.y(), face.z())));
            }
            var unresolved = dirty.unresolvedSources(attributed);
            if (unresolved.isEmpty()) return geometry;
            var affected = new HashSet<Tile>();
            var groups = dependencies.affected(unresolved, affected, false);
            var topology = dependencies.topology;
            var faces = new BitSet();
            for (int group = groups.nextSetBit(0); group >= 0; group = groups.nextSetBit(group + 1)) {
                Tile tile = topology.tiles[group];
                if (atlas == null) affected.add(tile);
                else if (!revoked.contains(tile)) {
                    topology.markFaces(group, atlas, faces);
                    precise.add(tile);
                }
            }
            if (atlas == null) return sourceTiles.addAll(affected) || geometry;
            faces.andNot(sourceFaces);
            if (faces.isEmpty()) return geometry;
            sourceFaces.or(faces);
            return true;
        }

        private boolean revokeGeometry(DirtyRegions dirty) {
            if (dirty.isEmpty()) return false;
            // Several edit notifications may affect the same retained endpoint.
            // Recheck their union before certifying the old half-float values.
            boolean boundLoss = atlas != null && preciseEdits != null && dirty.sections().isEmpty()
                && dirty.columns().isEmpty() && !dirty.everything();
            if (boundLoss) {
                preciseEdits.addAll(dirty);
                dirty = preciseEdits;
                if (dirty.voxels().size() + dirty.sky().size() > 512) {
                    preciseEdits = null;
                    boundLoss = false;
                }
            }
            var affected = new HashSet<Tile>();
            var groups = dependencies.affected(dirty, affected, boundLoss);
            var topology = dependencies.topology;
            var faces = new BitSet();
            for (int group = groups.nextSetBit(0); group >= 0; group = groups.nextSetBit(group + 1)) {
                var tile = topology.tiles[group];
                if (atlas == null) affected.add(tile);
                else if (!revoked.contains(tile) && !affected.contains(tile)) {
                    topology.markFaces(group, atlas, faces);
                    precise.add(tile);
                }
            }
            boolean changed = revoked.addAll(affected);
            faces.andNot(revokedFaces);
            if (faces.isEmpty()) return changed;
            revokedFaces.or(faces);
            return true;
        }
        public boolean hasRevocations() {
            return !revoked.isEmpty() || !revokedFaces.isEmpty() || !sourceFaces.isEmpty() || !sourceTiles.isEmpty()
                || sourceEditMask() >= 0;
        }
        public boolean validAt(int x, int y, int z) {
            var tile = Tile.at(x, y, z);
            return !revoked.contains(tile) && !sourceTiles.contains(tile);
        }
        public boolean validAt(int x, int y, int z, int normal) {
            return state(x, y, z, normal) == State.FULL;
        }
        public enum State { MISSING, CELESTIAL, FULL }
        public State state(int x, int y, int z, int normal) {
            var tile = Tile.at(x, y, z);
            if (revoked.contains(tile)) return State.MISSING;
            if (sourceTiles.contains(tile)) return State.CELESTIAL;
            if (!precise.contains(tile)) return State.FULL;
            int slot = atlas.slot(x, y, z, normal);
            if (slot < 0) return State.FULL;
            if (revokedFaces.get(slot)) return State.MISSING;
            return sourceFaces.get(slot) ? State.CELESTIAL : State.FULL;
        }
        public int faceMaskBytes() { return planeBytes(revokedFaces); }
        public int sourceMaskBytes() { return planeBytes(sourceFaces); }
        public int sourceEditMask() { return sourceEdits == null ? -1 : sourceEdits.mask(); }
        public int sourceEditBytes() { return sourceEdits == null ? 0 : sourceEdits.bytes(); }
        public CoarseWitness.Light sourceEditedLight(CoarseWitness.Light base, CoarseWitness.Point point) {
            if (base == null || sourceEdits == null) return base;
            var light = sourceEdits.light(atlas.slot(point.x(), point.y(), point.z(), point.normal()));
            return light == null ? base : base.sourceEdited(light);
        }
        private int planeBytes(BitSet faces) { return faces.isEmpty() ? 0 : (atlas.mask() + 1) / 8; }
        public long referencedBytes(IdentityHashMap<Object, Boolean> seen) {
            return dependencies.referencedBytes(seen) + 48L * (revoked.size() + precise.size() + sourceTiles.size())
                + (revokedFaces.size() + sourceFaces.size()) / 8L;
        }
    }

    /** Removing a held source must also revoke its older displayed positions.
     * Without hand identity either retained source may be the removed item. */
    public static DirtyRegions heldRemoval(List<HeldLight> before, List<HeldLight> after,
                                           List<HeldLight> current, List<HeldLight> previous) {
        var dirty = DirtyRegions.empty();
        if (before.size() <= after.size()) return dirty;
        for (var lights : List.of(before, current, previous)) for (var light : lights)
            dirty.heldVoxel((int) Math.floor(light.x()), (int) Math.floor(light.y()), (int) Math.floor(light.z()));
        return dirty;
    }

    /** The R8 grid stores residency, three pairs of tile bits and a face mask flag.
     * Optional geometry and source masks follow the grid in endpoint order. */
    public static void mask(byte[] known, int x, int y, int z, int width, int height, int depth,
                            ByteBuffer target, Coverage current, Coverage previous) {
        if (known.length != width * height * depth || target.remaining() < known.length * MASK_BYTES_PER_SECTION + maskBytes(current) + maskBytes(previous))
            throw new IllegalArgumentException("wrong coarse mask size");
        int start = target.position();
        for (byte present : known) for (int at = 0; at < MASK_BYTES_PER_SECTION; at++) target.put(present);
        mark(target, start, x, y, z, width, height, depth, current, 1);
        mark(target, start, x, y, z, width, height, depth, previous, 2);
        putFaces(target, current);
        putFaces(target, previous);
        if (current != null && current.sourceEdits != null) current.sourceEdits.write(target);
        if (previous != null && previous.sourceEdits != null) previous.sourceEdits.write(target);
    }

    public static int maskBytes(Coverage coverage) {
        return coverage == null ? 0 : coverage.faceMaskBytes() + coverage.sourceMaskBytes() + coverage.sourceEditBytes();
    }

    private static void putFaces(ByteBuffer target, Coverage coverage) {
        if (coverage == null) return;
        putPlane(target, coverage.revokedFaces, coverage.faceMaskBytes());
        putPlane(target, coverage.sourceFaces, coverage.sourceMaskBytes());
    }

    private static void putPlane(ByteBuffer target, BitSet faces, int bytes) {
        if (bytes == 0) return;
        byte[] bits = faces.toByteArray();
        target.put(bits);
        for (int padded = bits.length; padded < bytes; padded++) target.put((byte) 0);
    }

    private static void mark(ByteBuffer mask, int start, int x, int y, int z, int width, int height,
                             int depth, Coverage coverage, int bit) {
        if (coverage == null) return;
        markTiles(mask, start, x, y, z, width, height, depth, coverage.revoked, bit);
        markTiles(mask, start, x, y, z, width, height, depth, coverage.precise, 128);
    }

    private static void markTiles(ByteBuffer mask, int start, int x, int y, int z, int width, int height,
                                  int depth, Set<Tile> tiles, int bit) {
        for (var tile : tiles) {
            int sx = (tile.x >> SECTION_SHIFT) - x, sy = (tile.y >> SECTION_SHIFT) - y;
            int sz = (tile.z >> SECTION_SHIFT) - z;
            if (sx < 0 || sy < 0 || sz < 0 || sx >= width || sy >= height || sz >= depth) continue;
            int local = (tile.x & 3) + PER_SECTION * ((tile.z & 3) + PER_SECTION * (tile.y & 3));
            int at = start + MASK_BYTES_PER_SECTION * (sx + width * (sz + depth * sy)) + local / TILES_PER_BYTE;
            byte state = mask.get(at);
            if (state != 0) mask.put(at, (byte) (state | (bit == 128 ? bit : bit << (1 + 2 * (local % TILES_PER_BYTE)))));
        }
    }
}
