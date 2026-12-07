package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.DirtyRegions.Voxel;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.HeldLight;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Ray;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Scene;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Spectrum;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Sparse, world-anchored diffuse radiance patches over the original voxel scene.
 * Geometry is never downsampled: sky/donor rays use one real face in each connected
 * 2x2 tangent patch; directional and point-source primary are evaluated at every
 * member face. Only sky and indirect radiance are shared within a patch.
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
                         float skyVisibility, float skyClass, boolean sunlit, int emission,
                         Map<Voxel, Spectrum> placed) {
        public Member { placed = Map.copyOf(placed); }
        public Spectrum emitted() { return CoarseField.emitted(emission); }
    }

    public record Sample(int anchorX, int anchorY, int anchorZ, int normal, int mask,
                         int representativeX, int representativeY, int representativeZ,
                         Spectrum primary, float skyVisibility, float skyClass, boolean sunlit,
                         Spectrum firstBounce, Spectrum higherBounce, Spectrum celestialFirst, Spectrum celestialHigher, int emission,
                         List<Member> members, Map<Voxel, Spectrum> placedFirst, Map<Voxel, Spectrum> placedFinal) {
        public Sample {
            members = List.copyOf(members);
            placedFirst = Map.copyOf(placedFirst);
            placedFinal = Map.copyOf(placedFinal);
        }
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

    private static final class MemberState {
        final int id, x, y, z, normal, lane;
        final boolean openSky;
        final float[] primary = new float[6];
        Map<Voxel, Spectrum> placed = Map.of();
        int group, emission;
        float skyVisibility, skyClass;
        boolean sunlit;

        MemberState(int id, int x, int y, int z, int normal, boolean openSky) {
            this.id = id;
            this.x = x;
            this.y = y;
            this.z = z;
            this.normal = normal;
            lane = CoarseField.lane(x, y, z, normal);
            this.openSky = openSky;
        }
    }

    private static final class Patch {
        final Key key;
        final MemberState[] members = new MemberState[4];
        Patch(Key key) { this.key = key; }
    }

    private static final class Group {
        final Patch patch;
        final int mask;
        final MemberState representative;
        final double[][] directions;
        final int[] hits, materials;
        final float[] indirect, celestial;
        Map<Voxel, Spectrum> placedFirst = Map.of(), placedOdd = Map.of(), placedEven = Map.of();

        Group(Patch patch, int mask, double[][] directions, int sweeps) {
            this.patch = patch;
            this.mask = mask;
            representative = patch.members[Integer.numberOfTrailingZeros(mask)];
            this.directions = directions;
            hits = new int[directions.length];
            Arrays.fill(hits, -1);
            materials = new int[directions.length];
            indirect = new float[3 * sweeps];
            celestial = new float[3 * sweeps];
        }
    }

    private enum Phase { SCAN, GROUPS, LINKS, PRIMARY, BOUNCE, COMPLETE }

    private final Bounds bounds;
    private final Quality quality;
    private final List<Bounds> regions;
    private Scene rawScene;
    private Scene scene;
    private final CoarseDependencies dependencies;
    private final boolean evidence;
    private CoarseDependencies.Snapshot dependencySnapshot;
    private CoarseDependencies.Topology dependencyTopology;
    private CoarseDependencies.Tile[] dependencyTiles;
    private int[][] dependencyDonors;
    private short[] dependencyFaces;
    private short[][] dependencyWeights;
    private float[] dependencyProof;
    private Sun sun;
    private List<HeldLight> held;
    private final Map<Key, Patch> patches = new HashMap<>();
    private final List<Patch> patchOrder = new ArrayList<>();
    private final List<MemberState> members = new ArrayList<>();
    private final List<Group> groups = new ArrayList<>();
    private final Ray ray = new Ray();
    private Phase phase = Phase.SCAN;
    private int regionCursor, scan, patchCursor, linkGroup, linkSample, skyHits;
    private int remainingSkyLanes;
    private double[][] linkDirections;
    private int primaryCursor, bounceCursor, sweep = 1;
    private boolean refiningSky, skyBlockedByGeometry, primaryStarted, topologyComplete, hasEmitterLight, hasPlacedLight;
    private long visibilityRays, knownCells, unknownCells;
    private Snapshot snapshot;
    private List<Sample> snapshotSamples;
    private int snapshotCursor;

    public CoarseField(Scene scene, Bounds bounds, Sun sun, Quality quality) {
        this(scene, bounds, sun, quality, true);
    }

    /**
     * Without evidence the field records no dependencies: its owner must
     * revalidate whole regions itself, and {@link #dependencies()} is null.
     * The ray links are kept either way.
     */
    public CoarseField(Scene scene, Bounds bounds, Sun sun, Quality quality, boolean evidence) {
        this.evidence = evidence;
        rawScene = Objects.requireNonNull(scene);
        dependencies = new CoarseDependencies(rawScene, evidence);
        this.scene = dependencies;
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
        if (regions.isEmpty()) phase = Phase.GROUPS;
    }

    /**
     * Caller certifies identical voxel materials, sky-height evidence and exposure.
     * Source positions, emission and Sun may change. Geometry changes require a new
     * field. Complete donor/sky topology is retained; partial topology safely resumes.
     */
    public void restart(Scene scene, Sun sun) {
        rawScene = Objects.requireNonNull(scene);
        dependencies.source(rawScene);
        dependencySnapshot = null;
        this.sun = Objects.requireNonNull(sun);
        held = VoxelTransport.snapshotHeldLights(scene);
        snapshot = null; snapshotSamples = null; snapshotCursor = 0;
        primaryCursor = bounceCursor = 0;
        hasEmitterLight = false;
        hasPlacedLight = false;
        primaryStarted = false;
        dependencies.takePlacedLight();
        sweep = 1;
        if (topologyComplete) phase = members.isEmpty() ? Phase.COMPLETE : Phase.PRIMARY;
    }

    public void advance(long budgetNs) { advance(budgetNs, System::nanoTime); }

    /** A clock boundary follows every ray; geometry scans and gathers are bounded too. */
    void advance(long budgetNs, LongSupplier clock) {
        if (budgetNs < 0) throw new IllegalArgumentException("negative coarse budget");
        long start = clock.getAsLong();
        while (!complete()) {
            switch (phase) {
                case SCAN -> scanStep();
                case GROUPS -> groupStep();
                case LINKS -> linkStep();
                case PRIMARY -> primaryStep();
                case BOUNCE -> bounceStep();
                case COMPLETE -> { }
            }
            if (clock.getAsLong() - start >= budgetNs) return;
        }
    }

    private void scanStep() {
        Bounds region = regions.get(regionCursor);
        int x = region.x + scan % region.width;
        int z = region.z + scan / region.width % region.depth;
        int y = region.y + scan / (region.width * region.depth);
        int material = rawScene.cell(x, y, z);
        if (material == VoxelTransport.UNKNOWN) unknownCells++;
        else knownCells++;
        if (VoxelTransport.diffuse(material) || material == VoxelTransport.INSET_TOP) {
            for (int normal = 0; normal < 6; normal++) {
                if (material == VoxelTransport.INSET_TOP && normal != 1) continue;
                if (!VoxelTransport.exposed(rawScene, x, y, z, normal)) continue;
                // A newly exposed face is absent from the old atlas. Track
                // neighbor changes only when a completed face can go stale.
                dependencies.receiver(x, y, z);
                dependencies.receiverMaterial(x, y, z);
                dependencies.cell(x + VoxelTransport.DX[normal], y + VoxelTransport.DY[normal], z + VoxelTransport.DZ[normal]);
                boolean open = scene.openSky(x + VoxelTransport.DX[normal],
                    y + VoxelTransport.DY[normal], z + VoxelTransport.DZ[normal]);
                var member = new MemberState(members.size(), x, y, z, normal, open);
                members.add(member);
                Key key = key(x, y, z, normal);
                Patch patch = patches.get(key);
                if (patch == null) {
                    patch = new Patch(key);
                    patches.put(key, patch);
                    patchOrder.add(patch);
                }
                patch.members[member.lane] = member;
            }
        }
        if (++scan == region.cells()) {
            scan = 0;
            if (++regionCursor == regions.size()) phase = Phase.GROUPS;
        }
    }

    private void groupStep() {
        if (patchCursor == patchOrder.size()) {
            dependencies.linkGroups(groups.size());
            phase = Phase.LINKS;
            return;
        }
        Patch patch = patchOrder.get(patchCursor++);
        for (int open = 0; open <= 1; open++) {
            int remaining = 0;
            for (int lane = 0; lane < 4; lane++) {
                var member = patch.members[lane];
                if (member != null && member.openSky == (open != 0)) remaining |= 1 << lane;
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
                var representative = patch.members[Integer.numberOfTrailingZeros(component)];
                dependencies.receiver(representative.x, representative.y, representative.z);
                Group group = new Group(patch, component, directionsFor(representative), quality.finalSweep());
                for (int lane = 0; lane < 4; lane++) {
                    if ((component & (1 << lane)) != 0) patch.members[lane].group = groups.size();
                }
                groups.add(group);
                remaining &= ~component;
            }
        }
    }

    /** Same geometry-selected angular budgets as DiffuseField's exact receiver. */
    private double[][] directionsFor(MemberState member) {
        int normal = member.normal;
        int ax = member.x + VoxelTransport.DX[normal];
        int ay = member.y + VoxelTransport.DY[normal];
        int az = member.z + VoxelTransport.DZ[normal];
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
        if (linkGroup == groups.size()) {
            dependencies.finishLink();
            topologyComplete = true;
            phase = members.isEmpty() ? Phase.COMPLETE : Phase.PRIMARY;
            return;
        }
        Group group = groups.get(linkGroup);
        boolean representative = remainingSkyLanes == 0;
        MemberState member = representative ? group.representative
            : group.patch.members[Integer.numberOfTrailingZeros(remainingSkyLanes)];
        dependencies.receiver(member.x, member.y, member.z);
        dependencies.link(linkGroup);
        if (linkSample == 0 && !refiningSky) {
            linkDirections = representative ? group.directions : directionsFor(member);
        }
        var directions = refiningSky ? quality.risingSkyDirections(member.normal) : linkDirections;
        var direction = directions[linkSample];
        int result = VoxelTransport.gather(scene, ray,
            VoxelTransport.point(member.x, VoxelTransport.DX[member.normal]),
            VoxelTransport.point(member.y, VoxelTransport.DY[member.normal]),
            VoxelTransport.point(member.z, VoxelTransport.DZ[member.normal]),
            member.normal, direction[0], direction[1], direction[2], quality.transportReach());
        visibilityRays++;
        boolean sky = result == VoxelTransport.SKY;
        boolean donor = false;
        if (sky) skyHits++;
        if (representative && ray.fullCubeHit) skyBlockedByGeometry = true;
        if (representative && !refiningSky && VoxelTransport.diffuse(result)) {
            MemberState hit = find(ray.x, ray.y, ray.z, ray.normal);
            if (hit != null) {
                donor = true;
                group.hits[linkSample] = hit.id;
                // Material is the actual hit voxel, never the patch representative.
                group.materials[linkSample] = result;
            }
        }
        dependencies.finishLinkRay(sky, donor);
        if (++linkSample < directions.length) return;
        if (!refiningSky) {
            member.skyClass = (float) skyHits / directions.length;
            if (skyHits > 0 && skyHits < directions.length) {
                refiningSky = true;
                skyHits = linkSample = 0;
                return;
            }
            member.skyVisibility = member.skyClass;
        } else member.skyVisibility = (float) skyHits / quality.skySampleCount();
        if (representative) {
            int otherLanes = group.mask & (group.mask - 1);
            // A nearby solid can create a sky gradient across an upward patch.
            // Mixed rays at the capture boundary alone do not establish one.
            if (member.normal == 1 && refiningSky && skyBlockedByGeometry) remainingSkyLanes = otherLanes;
            else {
                for (int lanes = otherLanes; lanes != 0; lanes &= lanes - 1) {
                    MemberState neighbor = group.patch.members[Integer.numberOfTrailingZeros(lanes)];
                    neighbor.skyVisibility = member.skyVisibility;
                    neighbor.skyClass = member.skyClass;
                }
            }
        } else remainingSkyLanes &= remainingSkyLanes - 1;
        if (remainingSkyLanes == 0) linkGroup++;
        skyHits = linkSample = 0;
        refiningSky = skyBlockedByGeometry = false;
    }

    private void primaryStep() {
        dependencies.primary();
        MemberState member = members.get(primaryCursor);
        dependencies.receiver(member.x, member.y, member.z);
        if (!primaryStarted) {
            ray.primary.begin(scene, sun, ray,
                VoxelTransport.point(member.x, VoxelTransport.DX[member.normal]),
                VoxelTransport.point(member.y, VoxelTransport.DY[member.normal]),
                VoxelTransport.point(member.z, VoxelTransport.DZ[member.normal]),
                member.normal, member.skyVisibility, held);
            ray.primary.write(member.primary, 3);
            primaryStarted = true;
        } else if (!ray.primary.complete()) ray.primary.step(scene, ray);
        if (!ray.primary.complete()) return;
        ray.primary.write(member.primary, 0);
        member.placed = dependencies.takePlacedLight();
        hasPlacedLight |= !member.placed.isEmpty();
        hasEmitterLight |= member.primary[0] != member.primary[3]
            || member.primary[1] != member.primary[4] || member.primary[2] != member.primary[5];
        member.sunlit = ray.primary.sunlit();
        member.emission = scene.emission(member.x, member.y, member.z);
        primaryStarted = false;
        if (++primaryCursor == members.size()) phase = Phase.BOUNCE;
    }

    private void bounceStep() {
        Group group = groups.get(bounceCursor);
        if (sweep == 1) {
            firstBounce(group, group.indirect, 0);
            if (hasEmitterLight) firstBounce(group, group.celestial, 3);
        } else {
            higherBounce(group, group.indirect, false);
            if (hasEmitterLight) higherBounce(group, group.celestial, true);
        }
        var placed = hasPlacedLight ? placedBounce(group) : Map.<Voxel, Spectrum>of();
        if (sweep == 1) group.placedFirst = placed;
        if ((sweep & 1) == 0) group.placedEven = placed;
        else group.placedOdd = placed;
        if (++bounceCursor == groups.size()) {
            bounceCursor = 0;
            if (++sweep > quality.finalSweep()) phase = Phase.COMPLETE;
        }
    }

    /** The source terms follow the same fixed donor links as the mixed Jacobi rows. */
    private Map<Voxel, Spectrum> placedBounce(Group group) {
        Map<Voxel, Spectrum> result = null;
        for (int i = 0; i < group.hits.length; i++) {
            int hit = group.hits[i];
            if (hit < 0) continue;
            var donor = members.get(hit);
            var donorGroup = groups.get(donor.group);
            var indirect = sweep == 1 ? Map.<Voxel, Spectrum>of()
                : (sweep & 1) == 0 ? donorGroup.placedOdd : donorGroup.placedEven;
            if (donor.placed.isEmpty() && indirect.isEmpty()) continue;
            if (result == null) result = new HashMap<>();
            int material = group.materials[i];
            addPlaced(result, donor.placed, material, group.hits.length);
            addPlaced(result, indirect, material, group.hits.length);
        }
        return result == null ? Map.of() : result;
    }

    private static void addPlaced(Map<Voxel, Spectrum> result, Map<Voxel, Spectrum> incoming, int material, int samples) {
        for (var entry : incoming.entrySet()) {
            var incomingRgb = entry.getValue();
            var weighted = new Spectrum(VoxelTransport.albedo(material, 0) * incomingRgb.r() / samples,
                VoxelTransport.albedo(material, 1) * incomingRgb.g() / samples,
                VoxelTransport.albedo(material, 2) * incomingRgb.b() / samples);
            result.merge(entry.getKey(), weighted, CoarseSourceEdits::add);
        }
    }

    // Preserve the near solver's exact first bounce for the representative.
    private void firstBounce(Group group, float[] target, int offset) {
        float red = 0, green = 0, blue = 0;
        for (int i = 0; i < group.hits.length; i++) {
            int hit = group.hits[i];
            if (hit < 0) continue;
            float[] primary = members.get(hit).primary;
            int material = group.materials[i];
            red += VoxelTransport.albedo(material, 0) * primary[offset];
            green += VoxelTransport.albedo(material, 1) * primary[offset + 1];
            blue += VoxelTransport.albedo(material, 2) * primary[offset + 2];
        }
        target[0] = red / group.hits.length;
        target[1] = green / group.hits.length;
        target[2] = blue / group.hits.length;
    }

    private void higherBounce(Group group, float[] target, boolean celestial) {
        double red = 0, green = 0, blue = 0;
        int from = (sweep - 2) * 3, offset = celestial ? 3 : 0;
        for (int i = 0; i < group.hits.length; i++) {
            int hit = group.hits[i];
            if (hit < 0) continue;
            MemberState donor = members.get(hit);
            Group donorGroup = groups.get(donor.group);
            float[] indirect = celestial ? donorGroup.celestial : donorGroup.indirect;
            int material = group.materials[i];
            red += VoxelTransport.albedo(material, 0) * ((double) donor.primary[offset] + indirect[from]);
            green += VoxelTransport.albedo(material, 1) * ((double) donor.primary[offset + 1] + indirect[from + 1]);
            blue += VoxelTransport.albedo(material, 2) * ((double) donor.primary[offset + 2] + indirect[from + 2]);
        }
        int to = (sweep - 1) * 3;
        target[to] = (float) (red / group.hits.length);
        target[to + 1] = (float) (green / group.hits.length);
        target[to + 2] = (float) (blue / group.hits.length);
    }

    private MemberState find(int x, int y, int z, int normal) {
        if (!bounds.contains(x, y, z)) return null;
        Patch patch = patches.get(key(x, y, z, normal));
        return patch == null ? null : patch.members[lane(x, y, z, normal)];
    }

    public boolean complete() { return phase == Phase.COMPLETE; }
    public int groupCount() { return groups.size(); }
    public int faceCount() { return members.size(); }
    public long primaryRays() { return ray.casts - visibilityRays; }
    public long visibilityRays() { return visibilityRays; }
    /** Counts scanned receiver-region cells, not all ray-accessible scene cells. */
    public long knownCells() { return knownCells; }
    public long unknownCells() { return unknownCells; }

    public float[] incident(int x, int y, int z, int normal) {
        checkNormal(normal);
        float[] value = new float[9];
        if (!complete()) return value;
        MemberState member = find(x, y, z, normal);
        if (member == null) return value;
        Group group = groups.get(member.group);
        int finalOrder = (quality.finalSweep() - 1) * 3;
        for (int c = 0; c < 3; c++) {
            value[c] = member.primary[c];
            value[c + 3] = group.indirect[c];
            value[c + 6] = Math.max(0, group.indirect[finalOrder + c] - group.indirect[c]);
        }
        return value;
    }

    public Snapshot snapshot() {
        while (!prepareSnapshot(Long.MAX_VALUE)) { }
        return snapshot;
    }

    /** Freeze at most one small patch between clock checks, just like the solve. */
    public boolean prepareSnapshot(long budgetNs) { return prepareSnapshot(budgetNs, System::nanoTime); }
    boolean prepareSnapshot(long budgetNs, LongSupplier clock) {
        if (!complete()) throw new IllegalStateException("coarse solve is not complete");
        if (budgetNs < 0) throw new IllegalArgumentException("negative snapshot budget");
        if (snapshot != null) return true;
        long start = clock.getAsLong();
        if (snapshotSamples == null) {
            snapshotSamples = new ArrayList<>(groups.size());
            if (evidence) dependencyProof = new float[groups.size() * CoarseDependencies.Topology.PROOF_FIELDS];
            if (evidence && dependencyTopology == null) {
                dependencyTiles = new CoarseDependencies.Tile[groups.size()];
                dependencyDonors = new int[groups.size()][];
                dependencyFaces = new short[groups.size()];
                dependencyWeights = new short[groups.size()][];
            }
        }
        int finalOrder = (quality.finalSweep() - 1) * 3;
        while (snapshotCursor < groups.size()) {
            Group group = groups.get(snapshotCursor++);
            List<Member> values = new ArrayList<>(Integer.bitCount(group.mask));
            for (int lane = 0; lane < 4; lane++) {
                if ((group.mask & (1 << lane)) == 0) continue;
                MemberState member = group.patch.members[lane];
                values.add(new Member(member.x, member.y, member.z, member.normal, member.lane,
                    spectrum(member.primary, 0), spectrum(member.primary, 3), member.skyVisibility, member.skyClass,
                    member.sunlit, member.emission, member.placed));
            }
            var representative = group.representative;
            if (evidence && dependencyTopology == null) {
                int index = snapshotCursor - 1;
                dependencyTiles[index] = CoarseDependencies.Tile.at(representative.x, representative.y, representative.z);
                recordDonorGroups(group, index);
                dependencyFaces[index] = CoarseDependencies.Topology.groupFaces(group.patch.key, group.mask);
            }
            Key key = group.patch.key;
            Spectrum first = spectrum(group.indirect, 0), higher = higher(group.indirect, finalOrder);
            Spectrum celestialFirst = hasEmitterLight ? spectrum(group.celestial, 0) : first;
            Spectrum celestialHigher = hasEmitterLight ? higher(group.celestial, finalOrder) : higher;
            if (evidence) recordLossProof(group, finalOrder, snapshotCursor - 1);
            snapshotSamples.add(new Sample(key.x, key.y, key.z, key.normal, group.mask,
                representative.x, representative.y, representative.z, spectrum(representative.primary, 0),
                representative.skyVisibility, representative.skyClass, representative.sunlit,
                first, higher, celestialFirst, celestialHigher, representative.emission, values, group.placedFirst,
                (quality.finalSweep() & 1) == 0 ? group.placedEven : group.placedOdd));
            if (clock.getAsLong() - start >= budgetNs) return false;
        }
        snapshot = new Snapshot(bounds, sun, quality, snapshotSamples, knownCells, unknownCells);
        snapshotSamples = null;
        if (!evidence) return true;
        if (dependencyTopology == null) {
            dependencyTopology = new CoarseDependencies.Topology(dependencyTiles, dependencyDonors, dependencyFaces, dependencyWeights);
            dependencyTiles = null;
            dependencyDonors = null;
            dependencyFaces = null;
            dependencyWeights = null;
        }
        dependencySnapshot = dependencies.snapshot(quality.finalSweep(), dependencyTopology, dependencyProof);
        dependencyProof = null;
        return true;
    }

    private static Spectrum higher(float[] indirect, int finalOrder) {
        return new Spectrum(Math.max(0, indirect[finalOrder] - indirect[0]),
            Math.max(0, indirect[finalOrder + 1] - indirect[1]),
            Math.max(0, indirect[finalOrder + 2] - indirect[2]));
    }

    private void recordDonorGroups(Group group, int index) {
        int[] donors = new int[group.hits.length];
        double[] weights = new double[group.hits.length];
        int count = 0;
        for (int ray = 0; ray < group.hits.length; ray++) {
            int hit = group.hits[ray];
            if (hit < 0) continue;
            int donor = members.get(hit).group;
            int at = 0;
            while (at < count && donors[at] != donor) at++;
            if (at == count) donors[count++] = donor;
            int material = group.materials[ray];
            weights[at] += Math.max(VoxelTransport.albedo(material, 0),
                Math.max(VoxelTransport.albedo(material, 1), VoxelTransport.albedo(material, 2)));
        }
        dependencyDonors[index] = Arrays.copyOf(donors, count);
        short[] encoded = new short[count];
        for (int i = 0; i < count; i++)
            encoded[i] = (short) Math.ceil(Math.nextUp(65535.0 * weights[i] / group.hits.length));
        dependencyWeights[index] = encoded;
    }

    private void recordLossProof(Group group, int finalOrder, int index) {
        float source = 0, maxFirst = 0, maxBounce = 0, nonBeam = 0;
        float firstMargin = Float.POSITIVE_INFINITY, finalMargin = Float.POSITIVE_INFINITY;
        int normal = group.representative.normal;
        float beam = (float) (VoxelTransport.DX[normal] * sun.x() + VoxelTransport.DY[normal] * sun.y()
            + VoxelTransport.DZ[normal] * sun.z()) * sun.power();
        for (int channel = 0; channel < 3; channel++) {
            float beamChannel = beam * switch (channel) {
                case 0 -> sun.red();
                case 1 -> sun.green();
                default -> sun.blue();
            };
            float first = group.indirect[channel], last = group.indirect[finalOrder + channel];
            float higher = Math.max(0, last - first);
            float subtraction = 2 * Math.ulp(last);
            firstMargin = Math.min(firstMargin, halfMargin(first));
            finalMargin = Math.min(finalMargin, halfMargin(higher) - subtraction);
            maxFirst = Math.max(maxFirst, first);
            maxBounce = Math.max(maxBounce, last);
            for (int members = group.mask; members != 0; members &= members - 1) {
                MemberState member = group.patch.members[Integer.numberOfTrailingZeros(members)];
                float direct = member.primary[channel];
                float total = direct + first + higher;
                source = Math.max(source, Math.nextUp(direct + last));
                // An unchanged beam is a lower bound on the new primary, even
                // when the exact sky term and point-source sum were rounded.
                float residual = direct - (member.sunlit ? beamChannel : 0);
                if (residual > 0) nonBeam = Math.max(nonBeam, Math.nextUp(residual));
                finalMargin = Math.min(finalMargin, halfMargin(total) - subtraction - 4 * Math.ulp(total));
            }
        }
        int base = index * CoarseDependencies.Topology.PROOF_FIELDS;
        dependencyProof[base] = source;
        // Higher orders accumulate in double and round once to float. Two
        // float ulps cover both endpoints and the preceding double operations.
        dependencyProof[base + CoarseDependencies.Topology.LATER_ROUNDING] = 2 * Math.ulp(maxBounce);
        dependencyProof[base + 2] = firstMargin;
        dependencyProof[base + 3] = finalMargin;
        dependencyProof[base + 4] = maxBounce;
        dependencyProof[base + 5] = nonBeam;
        // First order uses the near field's float products and sum.
        dependencyProof[base + CoarseDependencies.Topology.FIRST_ROUNDING] =
            Math.nextUp(maxFirst * (4 * (group.hits.length + 4) * 0x1.0p-24f));
    }

    private static float halfMargin(float value) {
        short code = Float.floatToFloat16(value);
        if (code < 0 || code >= 0x7bff) return 0;
        float rounded = Float.float16ToFloat(code);
        float lower = code == 0 ? -Float.float16ToFloat((short) 1) : Float.float16ToFloat((short) (code - 1));
        float upper = Float.float16ToFloat((short) (code + 1));
        return Math.nextDown(Math.min(value - (rounded + lower) * .5f, (rounded + upper) * .5f - value));
    }

    public CoarseDependencies.Snapshot dependencies() {
        snapshot();
        return dependencySnapshot;
    }

    /** Drops the frozen copy once its consumer is done; the solve and its links stay for a restart. */
    public void releaseSnapshot() {
        if (evidence) throw new IllegalStateException("an endpoint's evidence lives in its snapshot");
        snapshot = null; snapshotCursor = 0;
    }

    private static Spectrum spectrum(float[] values, int offset) {
        return new Spectrum(values[offset], values[offset + 1], values[offset + 2]);
    }

    /** Approximate retained Java storage, including arrays and sparse map entries. */
    public long approximateBytes() {
        long bytes = 256L + 144L * patches.size() + 112L * members.size() + dependencies.approximateBytes();
        if (dependencySnapshot != null) bytes += dependencySnapshot.approximateBytes();
        for (Group group : groups)
            bytes += 128L + 8L * group.hits.length + 8L * group.indirect.length;
        if (snapshot != null) bytes += 272L * groups.size() + 112L * members.size();
        return bytes;
    }
}
