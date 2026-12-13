package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.HeldLight;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Ray;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Scene;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Spectrum;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Sparse, world-anchored diffuse radiance patches over the original voxel scene.
 * Geometry is never downsampled: sky/donor rays use one real face in each connected
 * 2x2 tangent patch; directional and point-source primary are evaluated at every
 * member face. Only sky and indirect radiance are shared within a patch.
 * A snapshot shows each patch's indirect radiance averaged with the patches it touches
 * on its own plane: see {@link #prepareSnapshot(long)}.
 *
 * <p>Faces, groups and ray links are kept in primitive arrays, about a fifth of the storage that an
 * object for each took: a tile keeps its links to follow the Sun without tracing its bounce rays
 * again, and the links of every tile in view have to fit in memory for that.
 */
public final class CoarseField {
    public record Bounds(int x, int y, int z, int width, int height, int depth) {
        public Bounds {
            if (width <= 0 || height <= 0 || depth <= 0
                || (long) width * height > Integer.MAX_VALUE
                || (long) width * height * depth > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("invalid coarse bounds");
            }
            Math.addExact(x, width);
            Math.addExact(y, height);
            Math.addExact(z, depth);
        }

        public boolean contains(int px, int py, int pz) {
            return px >= x && py >= y && pz >= z
                && px < x + width && py < y + height && pz < z + depth;
        }

        int cells() { return width * height * depth; }
    }

    /**
     * Immutable, disjoint regions that can contain receiver faces. Cells outside
     * these regions remain available to rays; all-air sections need no face scan.
     */
    public interface RegionalScene extends Scene {
        List<Bounds> receiverRegions();
    }

    /** Exact normal-axis plane, even world anchors on both tangent axes. */
    public record Key(int x, int y, int z, int normal) {}

    public static Key key(int x, int y, int z, int normal) {
        checkNormal(normal);
        return switch (normal / 2) {
            case 0 -> new Key(x & ~1, y, z & ~1, normal);
            case 1 -> new Key(x & ~1, y & ~1, z, normal);
            default -> new Key(x, y & ~1, z & ~1, normal);
        };
    }

    /** The even anchors of {@link #key} one by one: the solver asks for them for every face, and a record
     * for each was tens of megabytes a second for the collector. */
    private static int anchorX(int x, int normal) { return normal / 2 == 2 ? x : x & ~1; }
    private static int anchorY(int y, int normal) { return normal / 2 == 0 ? y : y & ~1; }
    private static int anchorZ(int z, int normal) { return normal / 2 == 1 ? z : z & ~1; }

    /** U is X on Y/Z faces and Y on X faces; V is Z except on Z faces. */
    public static int lane(int x, int y, int z, int normal) {
        checkNormal(normal);
        return switch (normal / 2) {
            case 0 -> (x & 1) | ((z & 1) << 1);
            case 1 -> (x & 1) | ((y & 1) << 1);
            default -> (y & 1) | ((z & 1) << 1);
        };
    }

    private static void checkNormal(int normal) {
        if (normal < 0 || normal >= 6) throw new IllegalArgumentException("invalid face normal");
    }

    /** Primary combines the member's sky sample with exact sun and emitter visibility. */
    public record Member(int x, int y, int z, int normal, int lane, Spectrum primary, Spectrum celestialPrimary,
                         Spectrum solarPrimary, float skyVisibility, float skyClass, boolean sunlit, int emission,
                         int sunDetail, int shadowReach) {
        public Spectrum emitted() { return CoarseField.emitted(emission); }
    }

    public record Sample(int anchorX, int anchorY, int anchorZ, int normal, int mask,
                         int representativeX, int representativeY, int representativeZ,
                         Spectrum primary, float skyVisibility, float skyClass, boolean sunlit,
                         Spectrum firstBounce, Spectrum higherBounce, Spectrum celestialFirst, Spectrum celestialHigher,
                         Spectrum solarFirst, Spectrum solarHigher, int emission,
                         List<Member> members) {
        public Sample { members = List.copyOf(members); }
        public Spectrum emitted() { return CoarseField.emitted(emission); }
    }

    /** All elements are immutable. A pending solve never exposes a partial snapshot. */
    public record Snapshot(Bounds bounds, Sun sun, Quality quality, List<Sample> samples,
                           long knownCells, long unknownCells) {
        public Snapshot { samples = List.copyOf(samples); }
        public int groupCount() { return samples.size(); }
        public int faceCount() {
            int count = 0;
            for (var sample : samples) count += sample.members().size();
            return count;
        }
    }

    private static Spectrum emitted(int emission) {
        float power = (emission & 15) / 15.0f;
        int palette = emission >>> 4;
        return new Spectrum(power * VoxelTransport.emitterTint(palette, 0),
            power * VoxelTransport.emitterTint(palette, 1),
            power * VoxelTransport.emitterTint(palette, 2));
    }

    // Member flags.
    private static final int NORMAL = 7, OPEN_SKY = 8, SUNLIT = 16, COLOURED_SUN = 32, THROUGH_LEAVES = 64;
    private static final int UNTOUCHED = -2;

    private enum Phase { SCAN, GROUPS, LINKS, PRIMARY, DETAIL, BOUNCE, COMPLETE }

    private final Bounds bounds;
    private final Quality quality;
    // In cells.
    private final double gatherReach, sunReach;
    private final int cellBlocks;
    private final List<Bounds> regions;
    private Scene scene;
    private CoarseFieldBuffers buffers;
    private Sun sun;
    private List<HeldLight> held;

    // Faces, in the order the scan met them. A face's cell is its index in the bounds, X then Z then Y.
    private int memberCount;
    private int[] memberCell = new int[256];
    // The normal and the flags above. The beam reached the centre through coloured glass (see
    // VoxelTransport.laneLit); the Sun's ray from the centre met leaves or another partial block,
    // so its lanes may each find their own gap.
    private byte[] memberFlags = new byte[256];
    private int[] memberGroup, memberEmission;
    // Nine values a face: all light, then the Sun's and the sky's without lamps, then the Sun's beam alone.
    private float[] primary;
    private float[] skyVisibility, skyClass;
    // Low nine bits hold the original thirds mask. Bits 9..13 bound the reach of its shaded samples.
    private short[] sunDetail;
    // Open addressing from a face's cell and normal to its index plus one.
    private int[] table;
    private int tableMask;

    // Groups: the connected faces of one 2x2 patch that share sky and bounced light.
    private int groupCount;
    private int[] groupRepresentative = new int[64];
    private byte[] groupMask = new byte[64], groupDirections = new byte[64];
    private final List<double[][]> directionSets = new ArrayList<>();
    // The rays of a group that met a face, in the order they were cast: the face. Its voxel's material, which
    // every ray that meets the face finds the same, is kept once with the face.
    // A group's rays end at groupHitEnd; the mean is over all its directions, those that met nothing too.
    private int[] groupHitEnd, memberMaterial;
    private HitLinks hitMember = new HitLinks(0);
    // Bounced light a group: all of it, the Sun's and the sky's without lamps when lamps make that
    // another number, the Sun's alone. First order, the final order, and the order before while sweeping.
    private int stride;
    private float[] firstOrder, finalOrder, spareOrder;
    // The groups each one touches along -U, +U, -V and +V on its own plane, or -1.
    private int[] beside;

    private final Ray ray = new Ray();
    private Phase phase = Phase.SCAN;
    private int regionCursor, scan, groupCursor, linkGroup, linkSample, skyHits;
    private int remainingSkyLanes;
    private double[][] linkDirections;
    private CoarseGather gather;
    private CoarseLinkCache.Cursor links;
    private int primaryCursor, detailCursor, bounceCursor, sweep = 1;
    // As in the near solver, the last order goes round again in place until a pass moves no group by a
    // step a screen can show. The last sweep itself says which groups it moved: dark stone, none. A pass
    // gathers only the groups that see a group moved in the pass before or earlier in its own, so a pale
    // house does not send the hills around it round again.
    private boolean settles = !Boolean.getBoolean("sunsunlantern.fixedBounces");
    private int[] movedAt;
    private boolean movedNow;
    private long settlePasses;
    private boolean refiningSky, skyBlockedByGeometry, primaryStarted, topologyComplete, hasEmitterLight;
    private boolean edgeDetail = true, parked;
    private long visibilityRays, knownCells, unknownCells;
    private Snapshot snapshot;
    // The averaged orders are whole: the faces can be read until the snapshot is released.
    private boolean frozen;
    private int smoothCursor;
    // Each group's first and final indirect order, twice when emitters add a second copy, while there is a snapshot.
    private float[] smooth, smoothNext;
    private final float[] sources = new float[6], value = new float[3];
    private final int[] lanes = new int[4];
    // Time spent in each phase since the field was made or restarted.
    private final long[] phaseNs = new long[Phase.values().length];

    /** Append-only ray links. Pages avoid repeatedly copying a multi-MiB array
     * when a tile grows, then copying it again to trim it before the solve.
     * The final partially used page costs less than 16 KiB of slack.
     * A parked field is mostly its links, so a field of no more than 65536 faces,
     * which a tile always is, keeps each in two bytes. */
    static final class HitLinks {
        static final int PAGE_SHIFT = 12, PAGE_SIZE = 1 << PAGE_SHIFT, PAGE_MASK = PAGE_SIZE - 1;
        static final int NARROW_MEMBERS = 1 << 16;
        private int[][] pages;
        private char[][] narrow;
        private int size, pageCount;

        HitLinks() { this(Integer.MAX_VALUE); }

        /** @param members every link is below this. */
        HitLinks(int members) {
            if (members <= NARROW_MEMBERS) narrow = new char[4][];
            else pages = new int[4][];
        }

        int size() { return size; }

        void add(int member) {
            int offset = size & PAGE_MASK;
            if (narrow != null) {
                if (offset == 0) {
                    if (pageCount == narrow.length) narrow = Arrays.copyOf(narrow, 2 * pageCount);
                    narrow[pageCount++] = new char[PAGE_SIZE];
                }
                narrow[size >>> PAGE_SHIFT][offset] = (char) member;
            } else {
                if (offset == 0) {
                    if (pageCount == pages.length) pages = Arrays.copyOf(pages, 2 * pageCount);
                    pages[pageCount++] = new int[PAGE_SIZE];
                }
                pages[size >>> PAGE_SHIFT][offset] = member;
            }
            size++;
        }

        int get(int index) {
            return narrow != null ? narrow[index >>> PAGE_SHIFT][index & PAGE_MASK]
                : pages[index >>> PAGE_SHIFT][index & PAGE_MASK];
        }

        long bytes() {
            return narrow != null ? 64L + 8L * narrow.length + (2L * PAGE_SIZE + 32) * pageCount
                : 64L + 8L * pages.length + (4L * PAGE_SIZE + 32) * pageCount;
        }
    }

    /** The field records no dependencies: its owner revalidates whole regions itself. */
    public CoarseField(Scene scene, Bounds bounds, Sun sun, Quality quality) {
        this(scene, bounds, sun, quality, 0);
    }

    /**
     * @param level the scene's cells are 2^level blocks on a side. Rays end after the same blocks at
     *     every level: a ray that ends in the air is lit by the sky above its end, so one twice as
     *     long would find sky from deep inside a roofed room that the block-detail solve keeps dark.
     *     Point lights, whose positions the scene gives in cells, fall off and end by blocks too.
     */
    public CoarseField(Scene scene, Bounds bounds, Sun sun, Quality quality, int level) {
        this(scene, bounds, sun, quality, level, new CoarseFieldBuffers());
    }

    /** The supplied buffers belong exclusively to this solve until it parks. */
    public CoarseField(Scene scene, Bounds bounds, Sun sun, Quality quality, int level, CoarseFieldBuffers buffers) {
        this.buffers = Objects.requireNonNull(buffers);
        if (level < 0 || level > 4) throw new IllegalArgumentException("detail level " + level);
        cellBlocks = 1 << level;
        ray.cellBlocks = cellBlocks;
        gatherReach = (double) quality.transportReach() / (1 << level);
        sunReach = (double) VoxelTransport.SUN_REACH / (1 << level);
        this.scene = Objects.requireNonNull(scene);
        this.bounds = Objects.requireNonNull(bounds);
        this.sun = Objects.requireNonNull(sun);
        this.quality = Objects.requireNonNull(quality);
        held = VoxelTransport.snapshotHeldLights(scene);
        if (scene instanceof RegionalScene regional) {
            var selected = new ArrayList<Bounds>();
            for (var region : regional.receiverRegions()) {
                int x = Math.max(bounds.x, region.x), y = Math.max(bounds.y, region.y);
                int z = Math.max(bounds.z, region.z);
                int width = Math.min(bounds.x + bounds.width, region.x + region.width) - x;
                int height = Math.min(bounds.y + bounds.height, region.y + region.height) - y;
                int depth = Math.min(bounds.z + bounds.depth, region.z + region.depth) - z;
                if (width > 0 && height > 0 && depth > 0)
                    selected.add(new Bounds(x, y, z, width, height, depth));
            }
            regions = List.copyOf(selected);
        } else regions = List.of(bounds);
        if (regions.isEmpty()) scanned();
    }

    /**
     * Caller certifies identical voxel materials, sky-height evidence and exposure.
     * Source positions, emission and Sun may change. Geometry changes require a new
     * field. Complete donor/sky topology is retained; partial topology safely resumes.
     */
    public void restart(Scene scene, Sun sun) {
        restart(scene, sun, parked ? new CoarseFieldBuffers() : buffers);
    }

    /** A parked field can use another worker's transient buffers on relight. */
    public void restart(Scene scene, Sun sun, CoarseFieldBuffers buffers) {
        if (!parked && this.buffers != buffers) throw new IllegalStateException("field still owns its buffers");
        this.buffers = Objects.requireNonNull(buffers);
        this.scene = Objects.requireNonNull(scene);
        this.sun = Objects.requireNonNull(sun);
        held = VoxelTransport.snapshotHeldLights(scene);
        releaseSnapshot();
        primaryCursor = detailCursor = bounceCursor = 0;
        hasEmitterLight = false;
        primaryStarted = false;
        Arrays.fill(phaseNs, 0);
        sweep = 1;
        movedNow = false;
        if (topologyComplete) phase = memberCount == 0 ? Phase.COMPLETE : Phase.PRIMARY;
        if (parked) {
            parked = false;
            // Parked: what the last Sun wrote was given up, and every value of it is written again.
            int count = memberCount;
            memberEmission = buffers.emission(count);
            primary = buffers.primary(9 * count);
            sunDetail = buffers.detail(count);
            index();
        }
    }

    /**
     * Keeps a complete solve for the next Sun and nothing else: the faces, their groups and sky, and the rays'
     * links. The light on each face, the bounced orders and the index from a place to its face are all made
     * again by {@link #restart}, and were more than half of what a kept field held. The scene is let go too.
     */
    public void park() {
        if (!complete()) throw new IllegalStateException("coarse solve is not complete");
        releaseSnapshot();
        primary = null; sunDetail = null; memberEmission = null; table = null;
        firstOrder = finalOrder = spareOrder = null;
        buffers = null;
        scene = null; held = null;
        parked = true;
    }

    /**
     * Whether the faces a shadow's edge crosses get eight more Sun rays each, so the edge is drawn in
     * thirds of a face. Without them the edge is a step one face wide, which is under a pixel far away.
     * Takes effect at the next solve or restart.
     */
    public void edgeDetail(boolean wanted) { edgeDetail = wanted; }
    public boolean edgeDetail() { return edgeDetail; }

    public void advance(long budgetNs) { advance(budgetNs, System::nanoTime); }

    /** A clock boundary follows every ray; geometry scans and gathers are bounded too. */
    void advance(long budgetNs, LongSupplier clock) {
        if (budgetNs < 0) throw new IllegalArgumentException("negative coarse budget");
        long start = clock.getAsLong(), mark = start;
        while (!complete()) {
            Phase before = phase;
            switch (phase) {
                case SCAN -> scanStep();
                case GROUPS -> groupStep();
                case LINKS -> linkStep();
                case PRIMARY -> primaryStep();
                case DETAIL -> detailStep();
                case BOUNCE -> bounceStep();
                case COMPLETE -> { }
            }
            long now = clock.getAsLong();
            phaseNs[before.ordinal()] += now - mark;
            mark = now;
            if (now - start >= budgetNs) return;
        }
    }

    private int memberX(int member) { return bounds.x + memberCell[member] % bounds.width; }
    private int memberZ(int member) { return bounds.z + memberCell[member] / bounds.width % bounds.depth; }
    private int memberY(int member) { return bounds.y + memberCell[member] / (bounds.width * bounds.depth); }
    private int memberNormal(int member) { return memberFlags[member] & NORMAL; }
    private boolean flag(int member, int flag) { return (memberFlags[member] & flag) != 0; }
    private void flag(int member, int flag, boolean set) {
        memberFlags[member] = (byte) (set ? memberFlags[member] | flag : memberFlags[member] & ~flag);
    }

    private int cellIndex(int x, int y, int z) {
        return x - bounds.x + bounds.width * (z - bounds.z + bounds.depth * (y - bounds.y));
    }

    private static int slot(int cell, int normal) {
        int h = cell * 0x9E3779B1 + normal * 0x85EBCA6B;
        return h ^ h >>> 15;
    }

    private void scanStep() {
        Bounds region = regions.get(regionCursor);
        int x = region.x + scan % region.width;
        int z = region.z + scan / region.width % region.depth;
        int y = region.y + scan / (region.width * region.depth);
        int material = scene.cell(x, y, z);
        if (material == VoxelTransport.UNKNOWN) unknownCells++;
        else knownCells++;
        if (VoxelTransport.receives(material)) {
            for (int normal = 0; normal < 6; normal++) {
                if (!VoxelTransport.exposed(scene, x, y, z, normal)) continue;
                boolean open = scene.openSky(x + VoxelTransport.DX[normal],
                    y + VoxelTransport.DY[normal], z + VoxelTransport.DZ[normal]);
                if (memberCount == memberCell.length) {
                    memberCell = Arrays.copyOf(memberCell, 2 * memberCount);
                    memberFlags = Arrays.copyOf(memberFlags, 2 * memberCount);
                }
                memberCell[memberCount] = cellIndex(x, y, z);
                memberFlags[memberCount++] = (byte) (normal | (open ? OPEN_SKY : 0));
            }
        }
        if (++scan == region.cells()) {
            scan = 0;
            if (++regionCursor == regions.size()) scanned();
        }
    }

    /** Every face is known: size what is kept for each and index them by place. */
    private void scanned() {
        int count = memberCount;
        memberCell = Arrays.copyOf(memberCell, count);
        memberFlags = Arrays.copyOf(memberFlags, count);
        memberGroup = new int[count];
        Arrays.fill(memberGroup, -1);
        memberEmission = buffers.emission(count);
        memberMaterial = new int[count];
        primary = buffers.primary(9 * count);
        skyVisibility = new float[count];
        skyClass = new float[count];
        sunDetail = buffers.detail(count);
        index();
        phase = Phase.GROUPS;
    }

    private void index() {
        int count = memberCount, size = 16;
        while (size < 2L * count) size <<= 1;
        table = buffers.table(size);
        tableMask = size - 1;
        for (int member = 0; member < count; member++) {
            int at = slot(memberCell[member], memberNormal(member)) & (size - 1);
            while (table[at] != 0) at = (at + 1) & (size - 1);
            table[at] = member + 1;
        }
    }

    /** The lane's face of the patch at this key, or -1. */
    private int patchMember(int keyX, int keyY, int keyZ, int normal, int lane) {
        int a = lane & 1, b = lane >> 1;
        return switch (normal / 2) {
            case 0 -> find(keyX | a, keyY, keyZ | b, normal);
            case 1 -> find(keyX | a, keyY | b, keyZ, normal);
            default -> find(keyX, keyY | a, keyZ | b, normal);
        };
    }

    private void groupStep() {
        if (groupCursor == memberCount) {
            groupRepresentative = Arrays.copyOf(groupRepresentative, groupCount);
            groupMask = Arrays.copyOf(groupMask, groupCount);
            groupDirections = Arrays.copyOf(groupDirections, groupCount);
            groupHitEnd = new int[groupCount];
            hitMember = new HitLinks(memberCount);
            links = CoarseLinkCache.cursor(scene, regions, quality, cellBlocks, gatherReach);
            phase = Phase.LINKS;
            return;
        }
        // A patch is grouped when the scan's first face of it comes up.
        int first = groupCursor++;
        if (memberGroup[first] >= 0) return;
        int normal = memberNormal(first);
        int keyX = anchorX(memberX(first), normal), keyY = anchorY(memberY(first), normal), keyZ = anchorZ(memberZ(first), normal);
        for (int lane = 0; lane < 4; lane++) lanes[lane] = patchMember(keyX, keyY, keyZ, normal, lane);
        for (int open = 0; open <= 1; open++) {
            int remaining = 0;
            for (int lane = 0; lane < 4; lane++) {
                int member = lanes[lane];
                if (member >= 0 && flag(member, OPEN_SKY) == (open != 0)) remaining |= 1 << lane;
            }
            while (remaining != 0) {
                int component = Integer.lowestOneBit(remaining);
                int before;
                do {
                    before = component;
                    // Edge connections in the 2x2 air sheet; diagonals alone do not merge.
                    int adjacent = ((component & 5) << 1) | ((component & 10) >>> 1)
                        | ((component & 3) << 2) | ((component & 12) >>> 2);
                    component |= adjacent & remaining;
                } while (before != component);
                int representative = lanes[Integer.numberOfTrailingZeros(component)];
                if (groupCount == groupRepresentative.length) {
                    groupRepresentative = Arrays.copyOf(groupRepresentative, 2 * groupCount);
                    groupMask = Arrays.copyOf(groupMask, 2 * groupCount);
                    groupDirections = Arrays.copyOf(groupDirections, 2 * groupCount);
                }
                groupRepresentative[groupCount] = representative;
                groupMask[groupCount] = (byte) component;
                groupDirections[groupCount] = directionSet(directionsFor(representative));
                for (int lane = 0; lane < 4; lane++) {
                    if ((component & (1 << lane)) != 0) memberGroup[lanes[lane]] = groupCount;
                }
                groupCount++;
                remaining &= ~component;
            }
        }
    }

    private byte directionSet(double[][] directions) {
        for (int i = 0; i < directionSets.size(); i++) if (directionSets.get(i) == directions) return (byte) i;
        directionSets.add(directions);
        return (byte) (directionSets.size() - 1);
    }

    private double[][] directions(int group) { return directionSets.get(groupDirections[group]); }

    /** Same geometry-selected angular budgets as DiffuseField's exact receiver. */
    private double[][] directionsFor(int member) {
        int normal = memberNormal(member);
        int ax = memberX(member) + VoxelTransport.DX[normal];
        int ay = memberY(member) + VoxelTransport.DY[normal];
        int az = memberZ(member) + VoxelTransport.DZ[normal];
        if (scene.cell(ax + VoxelTransport.DX[normal], ay + VoxelTransport.DY[normal],
            az + VoxelTransport.DZ[normal]) != VoxelTransport.AIR) return quality.gapDirections();
        for (int side = 0; side < 6; side++) {
            if (side / 2 == normal / 2) continue;
            if (scene.cell(ax + VoxelTransport.DX[side], ay + VoxelTransport.DY[side],
                az + VoxelTransport.DZ[side]) != VoxelTransport.AIR) return quality.cornerDirections();
        }
        for (int side = 0; side < 6; side++) {
            if (side / 2 == normal / 2) continue;
            if (scene.cell(ax + 2 * VoxelTransport.DX[side], ay + 2 * VoxelTransport.DY[side],
                az + 2 * VoxelTransport.DZ[side]) != VoxelTransport.AIR) return quality.nearDirections();
        }
        if (quality == Quality.FAST && normal == 1 && !scene.openSky(ax, ay, az))
            return Quality.FULL.ordinaryDirections();
        return quality.ordinaryDirections();
    }

    private void linkStep() {
        if (linkGroup == groupCount) {
            if (links != null) {
                links.finish();
                links = null;
            }
            gather = null;
            topologyComplete = true;
            phase = memberCount == 0 ? Phase.COMPLETE : Phase.PRIMARY;
            return;
        }
        int group = linkGroup;
        boolean representative = remainingSkyLanes == 0;
        int member = groupRepresentative[group];
        int normal = memberNormal(member);
        if (!representative) {
            int keyX = anchorX(memberX(member), normal), keyY = anchorY(memberY(member), normal), keyZ = anchorZ(memberZ(member), normal);
            member = patchMember(keyX, keyY, keyZ, normal, Integer.numberOfTrailingZeros(remainingSkyLanes));
        }
        if (linkSample == 0 && !refiningSky) {
            if (representative && links != null && links.begin(memberX(member), memberY(member), memberZ(member))) {
                replayGroup(member, normal);
                linkGroup++;
                return;
            }
            linkDirections = representative ? directions(group) : directionsFor(member);
        }
        var directions = refiningSky ? quality.risingSkyDirections(normal) : linkDirections;
        if (gather == null) gather = new CoarseGather(bounds, buffers, gatherReach);
        if (linkSample == 0) gather.select(directions, normal);
        int result = gather.cast(scene, ray, memberX(member), memberY(member), memberZ(member), linkSample);
        visibilityRays++;
        if (result == VoxelTransport.SKY) skyHits++;
        if (representative && ray.fullCubeHit) skyBlockedByGeometry = true;
        if (representative && !refiningSky && VoxelTransport.diffuse(result)) {
            // Another window can admit donors outside this solve, or exclude donors it contains.
            if (links != null && links.recording()) links.hit(ray.x, ray.y, ray.z, ray.normal);
            int hit = find(ray.x, ray.y, ray.z, ray.normal);
            if (hit >= 0) {
                hitMember.add(hit);
                // Material is the actual hit voxel, never the patch representative.
                memberMaterial[hit] = result;
            }
        }
        if (representative && !refiningSky) groupHitEnd[group] = hitMember.size();
        if (++linkSample < directions.length) return;
        if (!refiningSky) {
            skyClass[member] = (float) skyHits / directions.length;
            if (skyHits > 0 && skyHits < directions.length) {
                refiningSky = true;
                skyHits = linkSample = 0;
                return;
            }
            skyVisibility[member] = skyClass[member];
        } else skyVisibility[member] = (float) skyHits / quality.skySampleCount();
        if (representative) {
            int mask = groupMask[group];
            int otherLanes = mask & (mask - 1);
            // A nearby solid can create a sky gradient across an upward patch.
            // Mixed rays at the capture boundary alone do not establish one.
            if (normal == 1 && refiningSky && skyBlockedByGeometry) remainingSkyLanes = otherLanes;
            else if (otherLanes != 0) {
                int keyX = anchorX(memberX(member), normal), keyY = anchorY(memberY(member), normal), keyZ = anchorZ(memberZ(member), normal);
                for (int others = otherLanes; others != 0; others &= others - 1) {
                    int neighbor = patchMember(keyX, keyY, keyZ, normal, Integer.numberOfTrailingZeros(others));
                    skyVisibility[neighbor] = skyVisibility[member];
                    skyClass[neighbor] = skyClass[member];
                }
            }
        } else remainingSkyLanes &= remainingSkyLanes - 1;
        if (remainingSkyLanes == 0) {
            if (links != null && links.recording()) {
                links.endHits();
                transferSky(groupRepresentative[group], normal, false);
            }
            linkGroup++;
        }
        skyHits = linkSample = 0;
        refiningSky = skyBlockedByGeometry = false;
    }

    private void replayGroup(int member, int normal) {
        int x = memberX(member) & ~15, y = memberY(member) & ~15, z = memberZ(member) & ~15;
        for (int left = links.next(); left > 0; left--) {
            int word = links.next();
            int hx = x + (byte) word, hy = y + (byte) (word >> 8), hz = z + (byte) (word >> 16);
            int hit = find(hx, hy, hz, word >>> 24);
            if (hit >= 0) {
                hitMember.add(hit);
                memberMaterial[hit] = scene.cell(hx, hy, hz);
            }
        }
        groupHitEnd[linkGroup] = hitMember.size();
        transferSky(member, normal, true);
    }

    private void transferSky(int member, int normal, boolean reading) {
        int x = anchorX(memberX(member), normal), y = anchorY(memberY(member), normal), z = anchorZ(memberZ(member), normal);
        for (int mask = groupMask[linkGroup]; mask != 0; mask &= mask - 1) {
            int face = patchMember(x, y, z, normal, Integer.numberOfTrailingZeros(mask));
            if (reading) {
                skyClass[face] = Float.intBitsToFloat(links.next());
                skyVisibility[face] = Float.intBitsToFloat(links.next());
            } else {
                links.append(Float.floatToRawIntBits(skyClass[face]));
                links.append(Float.floatToRawIntBits(skyVisibility[face]));
            }
        }
    }

    private void primaryStep() {
        int member = primaryCursor, normal = memberNormal(member), at = 9 * member;
        if (!primaryStarted) {
            ray.primary.begin(scene, sun, ray,
                VoxelTransport.point(memberX(member), VoxelTransport.DX[normal]),
                VoxelTransport.point(memberY(member), VoxelTransport.DY[normal]),
                VoxelTransport.point(memberZ(member), VoxelTransport.DZ[normal]),
                normal, skyVisibility[member], held, sunReach, cellBlocks);
            double cosine = VoxelTransport.DX[normal] * sun.x() + VoxelTransport.DY[normal] * sun.y()
                + VoxelTransport.DZ[normal] * sun.z();
            flag(member, THROUGH_LEAVES, sun.power() > 0 && cosine > 0 && ray.crossedPartial);
            sunDetail[member] = (short) (ray.primary.shadowReach() << 9);
            ray.primary.write(primary, at + 3);
            ray.primary.writeSources(sources, 0);
            System.arraycopy(sources, 0, primary, at + 6, 3);
            primaryStarted = true;
        } else if (!ray.primary.complete()) ray.primary.step(scene, ray);
        if (!ray.primary.complete()) return;
        ray.primary.write(primary, at);
        hasEmitterLight |= primary[at] != primary[at + 3]
            || primary[at + 1] != primary[at + 4] || primary[at + 2] != primary[at + 5];
        flag(member, SUNLIT, ray.primary.sunlit());
        flag(member, COLOURED_SUN, ray.primary.colouredSun());
        memberEmission[member] = scene.emission(memberX(member), memberY(member), memberZ(member));
        primaryStarted = false;
        if (++primaryCursor == memberCount) {
            if (edgeDetail) phase = Phase.DETAIL;
            else startBounce();
        }
    }

    /**
     * A face in the beam beside a face of its plane in shade, or the reverse, has the shadow's edge
     * across it or close by, and a face whose Sun ray met leaves may have gaps across it. Eight more Sun rays on a 3 by 3 grid find where: the edge is then drawn
     * in thirds of a face and not as a step a face wide. The face's light and what it passes on stay
     * those of its centre; the mask only moves the beam where the face is drawn.
     */
    private void detailStep() {
        int member = detailCursor, normal = memberNormal(member);
        double cosine = VoxelTransport.DX[normal] * sun.x() + VoxelTransport.DY[normal] * sun.y()
            + VoxelTransport.DZ[normal] * sun.z();
        boolean sunlit = flag(member, SUNLIT);
        // Under a canopy a face may be in shade like every face beside it and still have gaps in it.
        if (sun.power() > 0 && cosine > 0 && (flag(member, THROUGH_LEAVES) || besideShadowEdge(member))) {
            double px = VoxelTransport.point(memberX(member), VoxelTransport.DX[normal]);
            double py = VoxelTransport.point(memberY(member), VoxelTransport.DY[normal]);
            double pz = VoxelTransport.point(memberZ(member), VoxelTransport.DZ[normal]);
            int mask = sunlit ? 1 << SunDetail.CENTER : 0;
            for (int sample = 0; sample < 9; sample++) {
                if (sample == SunDetail.CENTER) continue;
                // SunDetail's tangents: XZ on a Y face, XY on a Z face, YZ on an X face.
                double u = (sample % 3 - 1) / 3.0, v = (sample / 3 - 1) / 3.0;
                double x = px + (VoxelTransport.DX[normal] == 0 ? u : 0);
                double y = py + (VoxelTransport.DY[normal] != 0 ? 0 : VoxelTransport.DX[normal] != 0 ? u : v);
                double z = pz + (VoxelTransport.DZ[normal] == 0 ? v : 0);
                int hit = ray.castSun(scene, sun, x, y, z, sunReach, cellBlocks);
                visibilityRays++;
                // As in the near field: past a blocker that is not a cube, or coloured glass, the centre's answer stands.
                if (VoxelTransport.laneLit(ray, hit, sunlit, flag(member, COLOURED_SUN))) mask |= 1 << sample;
                else {
                    int reach = cellBlocks == 1 ? ray.shadowReach() : VoxelTransport.Ray.KEEP_SHADE;
                    sunDetail[member] = (short) Math.max(sunDetail[member], reach << 9);
                }
            }
            if (mask != 0 && mask != SunDetail.MASK) sunDetail[member] |= (short) mask;
        }
        if (++detailCursor == memberCount) startBounce();
    }

    private boolean besideShadowEdge(int member) {
        int normal = memberNormal(member), axis = normal / 2;
        int mx = memberX(member), my = memberY(member), mz = memberZ(member);
        boolean sunlit = flag(member, SUNLIT);
        for (int side = 0; side < 6; side++) {
            if (side / 2 == axis) continue;
            int beside = find(mx + VoxelTransport.DX[side], my + VoxelTransport.DY[side],
                mz + VoxelTransport.DZ[side], normal);
            if (beside >= 0 && flag(beside, SUNLIT) != sunlit) return true;
        }
        return false;
    }

    private void startBounce() {
        // Lamps make the light without them another number to carry.
        stride = hasEmitterLight ? 9 : 6;
        int length = stride * groupCount;
        // Start from distinct banks each time: later sweeps swap the last two
        // references and settling aliases them. Each non-settling sweep writes
        // every group before that order is read, so no previous values survive.
        firstOrder = buffers.order(0, length);
        finalOrder = quality.finalSweep() > 1 ? buffers.order(1, length) : firstOrder;
        spareOrder = quality.finalSweep() > 2 ? buffers.order(2, length) : null;
        movedAt = settles ? buffers.movedAt(groupCount) : null;
        phase = Phase.BOUNCE;
    }

    /** A step is one group, all its kinds of light at once. Sweep one preserves the near solver's exact first bounce. */
    private void bounceStep() {
        int group = bounceCursor, from = group == 0 ? 0 : groupHitEnd[group - 1], to = groupHitEnd[group];
        int rays = directions(group).length, at = group * stride;
        if (sweep == 1) {
            int kinds = stride / 3;
            for (int kind = 0; kind < kinds; kind++) {
                // The part of a face's primary this kind continues: 0 all, 3 without lamps, 6 the beam.
                int offset = kind == kinds - 1 ? 6 : 3 * kind;
                float red = 0, green = 0, blue = 0;
                for (int i = from; i < to; i++) {
                    int hit = hitMember.get(i), donor = 9 * hit + offset, material = memberMaterial[hit];
                    red += VoxelTransport.albedo(material, 0) * primary[donor];
                    green += VoxelTransport.albedo(material, 1) * primary[donor + 1];
                    blue += VoxelTransport.albedo(material, 2) * primary[donor + 2];
                }
                firstOrder[at + 3 * kind] = red / rays;
                firstOrder[at + 3 * kind + 1] = green / rays;
                firstOrder[at + 3 * kind + 2] = blue / rays;
            }
        } else if (sweep <= quality.finalSweep() || seesMovement(from, to)) {
            higherBounce(group, from, to, rays, at);
        }
        if (++bounceCursor == groupCount) {
            bounceCursor = 0;
            if (++sweep > quality.finalSweep()) {
                if (movedNow && sweep <= quality.finalSweep() + DiffuseField.SETTLE_PASSES) {
                    // Another pass, reading the last order where it is written.
                    movedNow = false;
                    spareOrder = finalOrder;
                    settlePasses++;
                    return;
                }
                // The order before the last is of no more use until the next Sun.
                spareOrder = null;
                movedAt = null;
                phase = Phase.COMPLETE;
            } else if (sweep > 2) {
                float[] swap = spareOrder; spareOrder = finalOrder; finalOrder = swap;
            }
        }
    }

    // A single sweep number covers changes from both the previous pass and the part
    // of this in-place pass already visited. Unchanged groups keep their last number.
    private boolean seesMovement(int from, int to) {
        for (int i = from; i < to; i++) {
            int seen = memberGroup[hitMember.get(i)];
            if (movedAt[seen] >= sweep - 1) return true;
        }
        return false;
    }

    // Walk each link once for all kinds of light. Keep every sum in ray order and add
    // the previous bounce to the hit face's primary in double precision before reflecting it.
    private void higherBounce(int group, int from, int to, int rays, int at) {
        float[] before = sweep == 2 ? firstOrder : spareOrder;
        int beam = stride - 3;
        double red = 0, green = 0, blue = 0;
        double celestialRed = 0, celestialGreen = 0, celestialBlue = 0;
        double beamRed = 0, beamGreen = 0, beamBlue = 0;
        for (int i = from; i < to; i++) {
            int hit = hitMember.get(i), donor = 9 * hit, material = memberMaterial[hit];
            int indirect = memberGroup[hit] * stride;
            double r = VoxelTransport.albedo(material, 0);
            double g = VoxelTransport.albedo(material, 1);
            double b = VoxelTransport.albedo(material, 2);
            red += r * ((double) primary[donor] + before[indirect]);
            green += g * ((double) primary[donor + 1] + before[indirect + 1]);
            blue += b * ((double) primary[donor + 2] + before[indirect + 2]);
            if (hasEmitterLight) {
                celestialRed += r * ((double) primary[donor + 3] + before[indirect + 3]);
                celestialGreen += g * ((double) primary[donor + 4] + before[indirect + 4]);
                celestialBlue += b * ((double) primary[donor + 5] + before[indirect + 5]);
            }
            beamRed += r * ((double) primary[donor + 6] + before[indirect + beam]);
            beamGreen += g * ((double) primary[donor + 7] + before[indirect + beam + 1]);
            beamBlue += b * ((double) primary[donor + 8] + before[indirect + beam + 2]);
        }
        int lit = 9 * groupRepresentative[group];
        // On a settling pass the previous order is also the destination. Compare each kind
        // before overwriting it, even though earlier groups may already have moved.
        float[] was = sweep >= quality.finalSweep() && settles ? before : null;
        boolean moved = writeOrder(at, lit, was, rays, red, green, blue);
        if (hasEmitterLight) moved |= writeOrder(at + 3, lit + 3, was, rays, celestialRed, celestialGreen, celestialBlue);
        moved |= writeOrder(at + beam, lit + 6, was, rays, beamRed, beamGreen, beamBlue);
        if (moved) {
            movedNow = true;
            movedAt[group] = sweep;
        }
    }

    private boolean writeOrder(int at, int lit, float[] was, int rays, double red, double green, double blue) {
        float r = (float) (red / rays), g = (float) (green / rays), b = (float) (blue / rays);
        boolean moved = was != null && (settleStep(r, was[at], primary[lit])
            || settleStep(g, was[at + 1], primary[lit + 1]) || settleStep(b, was[at + 2], primary[lit + 2]));
        finalOrder[at] = r;
        finalOrder[at + 1] = g;
        finalOrder[at + 2] = b;
        return moved;
    }

    /** The face at this place, or -1. */
    private int find(int x, int y, int z, int normal) {
        if (!bounds.contains(x, y, z) || table == null) return -1;
        int cell = cellIndex(x, y, z), mask = tableMask;
        for (int at = slot(cell, normal) & mask; ; at = (at + 1) & mask) {
            int member = table[at] - 1;
            if (member < 0) return -1;
            if (memberCell[member] == cell && memberNormal(member) == normal) return member;
        }
    }

    /** Whether a channel moved by a step worth another pass: a 256th of the light on the face. */
    private static boolean settleStep(float now, float before, float primary) {
        return Math.abs(now - before) > (primary + now) * (1 / 256f) + 1e-7f;
    }

    /** End on the last sweep as it stands, without the passes that settle it. Before the first step. */
    void fixedBounces() { settles = false; }
    /** Passes made to settle the last order since the field was made. */
    public long settlePasses() { return settlePasses; }

    public boolean complete() { return phase == Phase.COMPLETE; }
    /** Nanoseconds in the scan, groups, links, primary, detail and bounce phases since the field was made or restarted. */
    public long[] phaseNs() { return phaseNs.clone(); }
    public int groupCount() { return groupCount; }
    public int faceCount() { return memberCount; }
    public long primaryRays() { return ray.casts - visibilityRays; }
    public long visibilityRays() { return visibilityRays; }
    /** Counts scanned receiver-region cells, not all ray-accessible scene cells. */
    public long knownCells() { return knownCells; }
    public long unknownCells() { return unknownCells; }

    /** The kind's place in a group's orders: all light, the light without lamps, the beam. */
    private int kindAt(int kind) { return kind == 2 ? stride - 3 : stride == 9 ? 3 * kind : 0; }

    public float[] incident(int x, int y, int z, int normal) {
        checkNormal(normal);
        float[] value = new float[9];
        if (parked) throw new IllegalStateException("the field is parked");
        if (!complete()) return value;
        int member = find(x, y, z, normal);
        if (member < 0) return value;
        int at = memberGroup[member] * stride;
        for (int c = 0; c < 3; c++) {
            value[c] = primary[9 * member + c];
            value[c + 3] = firstOrder[at + c];
            value[c + 6] = Math.max(0, finalOrder[at + c] - firstOrder[at + c]);
        }
        return value;
    }

    /**
     * The frozen faces as records, a patch and its faces each an object with one more for every colour. Tests
     * and tools read these; the atlas is made from {@link #faces()}, which makes none.
     */
    public Snapshot snapshot() {
        while (!prepareSnapshot(Long.MAX_VALUE)) { }
        if (snapshot == null) snapshot = records();
        return snapshot;
    }

    /** The Sun of this solve. */
    Sun sun() { return sun; }

    /**
     * The frozen faces one after another, in the snapshot's order, read where the solve keeps them. Each was
     * a record once, in a record for its patch, with a record for each of nine colours: at a long render
     * distance the atlas builder threw away tens of megabytes of them a second. Good until the snapshot is
     * released or the field is restarted or parked.
     */
    final class Faces {
        private final int beam = hasEmitterLight ? 12 : 6, width = beam + 6;
        private final float[] orders = smooth;
        private int group = -1, lane = 4, mask, member, at, keyX, keyY, keyZ, normal;

        /** Moves to the next face; false when there is none. */
        boolean next() {
            while (true) {
                while (++lane < 4) {
                    if ((mask & (1 << lane)) == 0) continue;
                    member = patchMember(keyX, keyY, keyZ, normal, lane);
                    return true;
                }
                if (group + 1 >= groupCount) { lane = 4; return false; }
                mask = groupMask[++group];
                int representative = groupRepresentative[group];
                normal = memberNormal(representative);
                keyX = anchorX(memberX(representative), normal);
                keyY = anchorY(memberY(representative), normal);
                keyZ = anchorZ(memberZ(representative), normal);
                at = group * width;
                lane = -1;
            }
        }

        int x() { return memberX(member); }
        int y() { return memberY(member); }
        int z() { return memberZ(member); }
        int normal() { return normal; }
        float skyClass() { return skyClass[member]; }
        boolean sunlit() { return flag(member, SUNLIT); }
        int emission() { return memberEmission[member]; }
        int sunDetail() { return sunDetail[member] & SunDetail.MASK; }
        int shadowReach() { return sunDetail[member] >> 9; }
        /** The Sun's beam on the face itself, one channel. */
        float beam(int channel) { return primary[9 * member + 6 + channel]; }
        /** All the light on the face itself. */
        void primary(float[] to) { System.arraycopy(primary, 9 * member, to, 0, 3); }
        /** Its patch's first bounced order, averaged with the patches beside it. */
        void first(float[] to) { System.arraycopy(orders, at, to, 0, 3); }
        /** The orders past the first. */
        void higher(float[] to) { for (int c = 0; c < 3; c++) to[c] = past(at, c); }
        /** The Sun's and the sky's light without lamps, on the face and bounced to it. */
        void celestial(float[] to) {
            int from = hasEmitterLight ? at + 6 : at;
            for (int c = 0; c < 3; c++) to[c] = primary[9 * member + 3 + c] + orders[from + c] + past(from, c);
        }
        /** The Sun's beam alone, on the face and bounced to it. */
        void solar(float[] to) {
            int from = at + beam;
            for (int c = 0; c < 3; c++) to[c] = primary[9 * member + 6 + c] + orders[from + c] + past(from, c);
        }
        private float past(int from, int c) { return Math.max(0, orders[from + 3 + c] - orders[from + c]); }
    }

    Faces faces() {
        if (!frozen) throw new IllegalStateException("no frozen snapshot");
        return new Faces();
    }

    /**
     * Freezes a bounded run of patches between clock checks, just like the solve.
     *
     * <p>A patch gathers its indirect light along 24 rays from one face, so on a wall beside sunlit
     * ground a single ray carries a fifth of it, and one fence post or bush in that ray's way darkened
     * a whole patch: shaded walls showed as blotches. The snapshot therefore shows each patch's indirect
     * light averaged with the patches it touches on its own plane, weights 1-2-1 along each tangent
     * axis. Two patches exchange light only where a face of one lies edge to edge with a face of the
     * other, so nothing crosses a wall, and in proportion to how alike their sky classes are, so a
     * roof's edge stays. Sun, sky and emitter light at each face are exact and are not averaged;
     * {@link #incident} keeps the solved values.
     */
    public boolean prepareSnapshot(long budgetNs) { return prepareSnapshot(budgetNs, System::nanoTime); }
    boolean prepareSnapshot(long budgetNs, LongSupplier clock) {
        if (!complete()) throw new IllegalStateException("coarse solve is not complete");
        if (budgetNs < 0) throw new IllegalArgumentException("negative snapshot budget");
        if (frozen) return true;
        long start = clock.getAsLong();
        // The beam's orders come last, after the copy emitters add.
        int beam = hasEmitterLight ? 12 : 6, width = beam + 6, count = groupCount;
        if (smooth == null) {
            // Pass zero and each of the following two passes overwrite the entire logical range.
            smooth = buffers.smoothing(0, width * count);
            smoothNext = buffers.smoothing(1, width * count);
        }
        if (beside == null && count > 0) {
            beside = new int[4 * count];
            Arrays.fill(beside, UNTOUCHED);
        }
        // Three passes over the groups: copy the solved orders, average along U, average along V.
        while (smoothCursor < 3 * count) {
            int pass = smoothCursor / count, index = smoothCursor % count, at = index * width;
            if (pass == 0) {
                if (beside[4 * index] == UNTOUCHED) touch(index);
                int all = index * stride, lampless = all + kindAt(1), solar = all + kindAt(2);
                for (int c = 0; c < 3; c++) {
                    smooth[at + c] = firstOrder[all + c];
                    smooth[at + 3 + c] = finalOrder[all + c];
                    if (hasEmitterLight) {
                        smooth[at + 6 + c] = firstOrder[lampless + c];
                        smooth[at + 9 + c] = finalOrder[lampless + c];
                    }
                    smooth[at + beam + c] = firstOrder[solar + c];
                    smooth[at + beam + 3 + c] = finalOrder[solar + c];
                }
            } else {
                int a = beside[4 * index + 2 * pass - 2], b = beside[4 * index + 2 * pass - 1];
                float wa = a < 0 ? 0 : alike(index, a), wb = b < 0 ? 0 : alike(index, b);
                for (int c = 0; c < width; c++) {
                    float sum = 2 * smooth[at + c];
                    if (wa > 0) sum += wa * smooth[a * width + c];
                    if (wb > 0) sum += wb * smooth[b * width + c];
                    smoothNext[at + c] = sum / (2 + wa + wb);
                }
            }
            if (++smoothCursor % count == 0 && pass > 0) {
                float[] swap = smooth; smooth = smoothNext; smoothNext = swap;
            }
            if ((index & 63) == 63 && clock.getAsLong() - start >= budgetNs) return false;
        }
        frozen = true;
        return true;
    }

    private Snapshot records() {
        int beam = hasEmitterLight ? 12 : 6, width = beam + 6;
        List<Sample> samples = new ArrayList<>(groupCount);
        for (int group = 0; group < groupCount; group++) {
            int at = group * width, mask = groupMask[group];
            int representative = groupRepresentative[group], normal = memberNormal(representative);
            int keyX = anchorX(memberX(representative), normal), keyY = anchorY(memberY(representative), normal), keyZ = anchorZ(memberZ(representative), normal);
            List<Member> values = new ArrayList<>(Integer.bitCount(mask));
            for (int lane = 0; lane < 4; lane++) {
                if ((mask & (1 << lane)) == 0) continue;
                int member = patchMember(keyX, keyY, keyZ, normal, lane);
                values.add(new Member(memberX(member), memberY(member), memberZ(member), normal, lane,
                    spectrum(primary, 9 * member), spectrum(primary, 9 * member + 3), spectrum(primary, 9 * member + 6),
                    skyVisibility[member], skyClass[member],
                    flag(member, SUNLIT), memberEmission[member], sunDetail[member] & SunDetail.MASK, sunDetail[member] >> 9));
            }
            Spectrum first = spectrum(smooth, at), higher = higher(smooth, at);
            Spectrum celestialFirst = hasEmitterLight ? spectrum(smooth, at + 6) : first;
            Spectrum celestialHigher = hasEmitterLight ? higher(smooth, at + 6) : higher;
            samples.add(new Sample(keyX, keyY, keyZ, normal, mask,
                memberX(representative), memberY(representative), memberZ(representative),
                spectrum(primary, 9 * representative),
                skyVisibility[representative], skyClass[representative], flag(representative, SUNLIT),
                first, higher, celestialFirst, celestialHigher, spectrum(smooth, at + beam), higher(smooth, at + beam),
                memberEmission[representative], values));
        }
        return new Snapshot(bounds, sun, quality, samples, knownCells, unknownCells);
    }

    /** Finds the groups that lie edge to edge with this one on its plane. Geometry and sky classes outlive a restart. */
    private void touch(int group) {
        int representative = groupRepresentative[group], normal = memberNormal(representative);
        int keyX = anchorX(memberX(representative), normal), keyY = anchorY(memberY(representative), normal), keyZ = anchorZ(memberZ(representative), normal);
        int axis = normal / 2, mask = groupMask[group];
        for (int side = 0; side < 4; side++) {
            beside[4 * group + side] = -1;
            boolean alongV = side >= 2;
            int step = (side & 1) == 0 ? -2 : 2;
            // U is X on Y/Z faces and Y on X faces; V is Z except on Z faces.
            int dx = !alongV && axis != 2 ? step : 0;
            int dy = !alongV && axis == 2 || alongV && axis == 1 ? step : 0;
            int dz = alongV && axis != 1 ? step : 0;
            for (int across = 0; across < 2 && beside[4 * group + side] < 0; across++) {
                // The lane on this side of the patch, and the one facing it.
                int near = (side & 1) == 0 ? 0 : 1, far = 1 - near;
                int mine = alongV ? across | near << 1 : near | across << 1;
                int theirs = alongV ? across | far << 1 : far | across << 1;
                if ((mask & (1 << mine)) == 0) continue;
                int member = patchMember(keyX + dx, keyY + dy, keyZ + dz, normal, theirs);
                if (member < 0) continue;
                beside[4 * group + side] = memberGroup[member];
            }
        }
    }

    /** How alike two groups' sky classes are, the weight of one in the other's average. */
    private float alike(int group, int other) {
        float apart = Math.abs(skyClass[groupRepresentative[other]] - skyClass[groupRepresentative[group]]);
        // The far shader's rule for faces: fully alike up to two rays in 24 apart, not at all from a quarter of the sky.
        float t = Math.clamp((apart - 1 / 12f) / (0.25f - 1 / 12f), 0f, 1f);
        return 1 - t * t * (3 - 2 * t);
    }

    /** The orders past the first: three values of the first order, then three of the final one. */
    private static Spectrum higher(float[] orders, int at) {
        return new Spectrum(Math.max(0, orders[at + 3] - orders[at]),
            Math.max(0, orders[at + 4] - orders[at + 1]),
            Math.max(0, orders[at + 5] - orders[at + 2]));
    }

    /** Drops the frozen copy once its consumer is done; the solve and its links stay for a restart. */
    public void releaseSnapshot() {
        snapshot = null; frozen = false; smoothCursor = 0;
        smooth = smoothNext = null;
    }

    private static Spectrum spectrum(float[] values, int offset) {
        return new Spectrum(values[offset], values[offset + 1], values[offset + 2]);
    }

    /** Retained Java storage: the arrays, and the frozen copy while there is one. */
    public long approximateBytes() {
        // Each face: its cell, flags, group, material and two sky values; then what a parked field gives up.
        long bytes = 512L + 4L * memberCell.length + memberFlags.length + 6L * groupRepresentative.length
            + hitMember.bytes() + 16L * memberCount;
        if (buffers != null) bytes += buffers.bytes();
        if (groupHitEnd != null) bytes += 4L * groupCount;
        if (beside != null) bytes += 16L * groupCount;
        if (snapshot != null) bytes += 256L * groupCount + 104L * memberCount;
        return bytes;
    }
}
