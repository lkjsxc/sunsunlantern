package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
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
 * A snapshot shows each patch's indirect radiance averaged with the patches it touches
 * on its own plane: see {@link #prepareSnapshot(long)}.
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
                         Spectrum solarPrimary, float skyVisibility, float skyClass, boolean sunlit, int emission, int sunDetail) {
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

    private static final class MemberState {
        final int id, x, y, z, normal, lane;
        final boolean openSky;
        // All light, then the Sun's and the sky's without lamps, then the Sun's beam alone.
        final float[] primary = new float[9];
        int group, emission;
        float skyVisibility, skyClass;
        boolean sunlit;
        // The beam reached the centre through coloured glass (see VoxelTransport.laneLit).
        boolean colouredSun;
        // The Sun's ray from the centre met leaves or another partial block: its lanes may each find their own gap.
        boolean throughLeaves;
        // The Sun on a 3 by 3 grid across a face the shadow's edge crosses (SunDetail's mask), or zero.
        int sunDetail;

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
        // Bounced light of every order: all of it, the Sun's and the sky's without lamps, the Sun's alone.
        final float[] indirect, celestial, solar;
        // The groups this one touches along -U, +U, -V and +V on its own plane, or -1, and how alike they are.
        int[] beside;
        float[] alike;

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
            solar = new float[3 * sweeps];
        }
    }

    private enum Phase { SCAN, GROUPS, LINKS, PRIMARY, DETAIL, BOUNCE, COMPLETE }

    private final Bounds bounds;
    private final Quality quality;
    // In cells.
    private final double gatherReach, sunReach;
    private final int cellBlocks;
    private final List<Bounds> regions;
    private Scene scene;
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
    private int primaryCursor, detailCursor, bounceCursor, sweep = 1;
    private boolean refiningSky, skyBlockedByGeometry, primaryStarted, topologyComplete, hasEmitterLight;
    private long visibilityRays, knownCells, unknownCells;
    private Snapshot snapshot;
    private List<Sample> snapshotSamples;
    private int snapshotCursor, smoothCursor;
    // Each group's first and final indirect order, twice when emitters add a second copy, while a snapshot is built.
    private float[] smooth, smoothNext;
    private final float[] sources = new float[6];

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
        if (regions.isEmpty()) phase = Phase.GROUPS;
    }

    /**
     * Caller certifies identical voxel materials, sky-height evidence and exposure.
     * Source positions, emission and Sun may change. Geometry changes require a new
     * field. Complete donor/sky topology is retained; partial topology safely resumes.
     */
    public void restart(Scene scene, Sun sun) {
        this.scene = Objects.requireNonNull(scene);
        this.sun = Objects.requireNonNull(sun);
        held = VoxelTransport.snapshotHeldLights(scene);
        snapshot = null; snapshotSamples = null; snapshotCursor = smoothCursor = 0;
        smooth = smoothNext = null;
        primaryCursor = detailCursor = bounceCursor = 0;
        hasEmitterLight = false;
        primaryStarted = false;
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
                case DETAIL -> detailStep();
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
        int material = scene.cell(x, y, z);
        if (material == VoxelTransport.UNKNOWN) unknownCells++;
        else knownCells++;
        if (VoxelTransport.receives(material)) {
            for (int normal = 0; normal < 6; normal++) {
                if (!VoxelTransport.exposed(scene, x, y, z, normal)) continue;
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
            topologyComplete = true;
            phase = members.isEmpty() ? Phase.COMPLETE : Phase.PRIMARY;
            return;
        }
        Group group = groups.get(linkGroup);
        boolean representative = remainingSkyLanes == 0;
        MemberState member = representative ? group.representative
            : group.patch.members[Integer.numberOfTrailingZeros(remainingSkyLanes)];
        if (linkSample == 0 && !refiningSky) {
            linkDirections = representative ? group.directions : directionsFor(member);
        }
        var directions = refiningSky ? quality.risingSkyDirections(member.normal) : linkDirections;
        var direction = directions[linkSample];
        int result = VoxelTransport.gather(scene, ray,
            VoxelTransport.point(member.x, VoxelTransport.DX[member.normal]),
            VoxelTransport.point(member.y, VoxelTransport.DY[member.normal]),
            VoxelTransport.point(member.z, VoxelTransport.DZ[member.normal]),
            member.normal, direction[0], direction[1], direction[2], gatherReach);
        visibilityRays++;
        if (result == VoxelTransport.SKY) skyHits++;
        if (representative && ray.fullCubeHit) skyBlockedByGeometry = true;
        if (representative && !refiningSky && VoxelTransport.diffuse(result)) {
            MemberState hit = find(ray.x, ray.y, ray.z, ray.normal);
            if (hit != null) {
                group.hits[linkSample] = hit.id;
                // Material is the actual hit voxel, never the patch representative.
                group.materials[linkSample] = result;
            }
        }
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
        MemberState member = members.get(primaryCursor);
        if (!primaryStarted) {
            ray.primary.begin(scene, sun, ray,
                VoxelTransport.point(member.x, VoxelTransport.DX[member.normal]),
                VoxelTransport.point(member.y, VoxelTransport.DY[member.normal]),
                VoxelTransport.point(member.z, VoxelTransport.DZ[member.normal]),
                member.normal, member.skyVisibility, held, sunReach, cellBlocks);
            double cosine = VoxelTransport.DX[member.normal] * sun.x() + VoxelTransport.DY[member.normal] * sun.y()
                + VoxelTransport.DZ[member.normal] * sun.z();
            member.throughLeaves = sun.power() > 0 && cosine > 0 && ray.crossedPartial;
            ray.primary.write(member.primary, 3);
            ray.primary.writeSources(sources, 0);
            System.arraycopy(sources, 0, member.primary, 6, 3);
            primaryStarted = true;
        } else if (!ray.primary.complete()) ray.primary.step(scene, ray);
        if (!ray.primary.complete()) return;
        ray.primary.write(member.primary, 0);
        hasEmitterLight |= member.primary[0] != member.primary[3]
            || member.primary[1] != member.primary[4] || member.primary[2] != member.primary[5];
        member.sunlit = ray.primary.sunlit();
        member.colouredSun = ray.primary.colouredSun();
        member.emission = scene.emission(member.x, member.y, member.z);
        primaryStarted = false;
        if (++primaryCursor == members.size()) phase = Phase.DETAIL;
    }

    /**
     * A face in the beam beside a face of its plane in shade, or the reverse, has the shadow's edge
     * across it or close by, and a face whose Sun ray met leaves may have gaps across it. Eight more Sun rays on a 3 by 3 grid find where: the edge is then drawn
     * in thirds of a face and not as a step a face wide. The face's light and what it passes on stay
     * those of its centre; the mask only moves the beam where the face is drawn.
     */
    private void detailStep() {
        MemberState member = members.get(detailCursor);
        member.sunDetail = 0;
        int normal = member.normal;
        double cosine = VoxelTransport.DX[normal] * sun.x() + VoxelTransport.DY[normal] * sun.y()
            + VoxelTransport.DZ[normal] * sun.z();
        // Under a canopy a face may be in shade like every face beside it and still have gaps in it.
        if (sun.power() > 0 && cosine > 0 && (member.throughLeaves || besideShadowEdge(member))) {
            double px = VoxelTransport.point(member.x, VoxelTransport.DX[normal]);
            double py = VoxelTransport.point(member.y, VoxelTransport.DY[normal]);
            double pz = VoxelTransport.point(member.z, VoxelTransport.DZ[normal]);
            int mask = member.sunlit ? 1 << SunDetail.CENTER : 0;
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
                if (VoxelTransport.laneLit(ray, hit, member.sunlit, member.colouredSun)) mask |= 1 << sample;
            }
            if (mask != 0 && mask != SunDetail.MASK) member.sunDetail = mask;
        }
        if (++detailCursor == members.size()) phase = Phase.BOUNCE;
    }

    private boolean besideShadowEdge(MemberState member) {
        int axis = member.normal / 2;
        for (int side = 0; side < 6; side++) {
            if (side / 2 == axis) continue;
            int x = member.x + VoxelTransport.DX[side], y = member.y + VoxelTransport.DY[side];
            int z = member.z + VoxelTransport.DZ[side];
            Patch patch = patches.get(key(x, y, z, member.normal));
            MemberState beside = patch == null ? null : patch.members[lane(x, y, z, member.normal)];
            if (beside != null && beside.sunlit != member.sunlit) return true;
        }
        return false;
    }

    private void bounceStep() {
        Group group = groups.get(bounceCursor);
        if (sweep == 1) {
            firstBounce(group, group.indirect, 0);
            if (hasEmitterLight) firstBounce(group, group.celestial, 3);
            firstBounce(group, group.solar, 6);
        } else {
            higherBounce(group, group.indirect, 0);
            if (hasEmitterLight) higherBounce(group, group.celestial, 3);
            higherBounce(group, group.solar, 6);
        }
        if (++bounceCursor == groups.size()) {
            bounceCursor = 0;
            if (++sweep > quality.finalSweep()) phase = Phase.COMPLETE;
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

    /** @param offset the part of a face's primary this order continues: 0 all, 3 without lamps, 6 the beam */
    private void higherBounce(Group group, float[] target, int offset) {
        double red = 0, green = 0, blue = 0;
        int from = (sweep - 2) * 3;
        for (int i = 0; i < group.hits.length; i++) {
            int hit = group.hits[i];
            if (hit < 0) continue;
            MemberState donor = members.get(hit);
            Group donorGroup = groups.get(donor.group);
            float[] indirect = offset == 6 ? donorGroup.solar : offset == 3 ? donorGroup.celestial : donorGroup.indirect;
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

    /**
     * Freeze at most one small patch between clock checks, just like the solve.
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
        if (snapshot != null) return true;
        long start = clock.getAsLong();
        int finalOrder = (quality.finalSweep() - 1) * 3;
        // The beam's orders come last, after the copy emitters add.
        int beam = hasEmitterLight ? 12 : 6, width = beam + 6, count = groups.size();
        if (smooth == null) {
            smooth = new float[width * count];
            smoothNext = new float[width * count];
        }
        // Three passes over the groups: copy the solved orders, average along U, average along V.
        while (smoothCursor < 3 * count) {
            int pass = smoothCursor / count, index = smoothCursor % count, at = index * width;
            Group group = groups.get(index);
            if (pass == 0) {
                if (group.beside == null) touch(group);
                for (int c = 0; c < 3; c++) {
                    smooth[at + c] = group.indirect[c];
                    smooth[at + 3 + c] = group.indirect[finalOrder + c];
                    if (hasEmitterLight) {
                        smooth[at + 6 + c] = group.celestial[c];
                        smooth[at + 9 + c] = group.celestial[finalOrder + c];
                    }
                    smooth[at + beam + c] = group.solar[c];
                    smooth[at + beam + 3 + c] = group.solar[finalOrder + c];
                }
            } else {
                int a = group.beside[2 * pass - 2], b = group.beside[2 * pass - 1];
                float wa = a < 0 ? 0 : group.alike[2 * pass - 2], wb = b < 0 ? 0 : group.alike[2 * pass - 1];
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
        if (snapshotSamples == null) {
            snapshotSamples = new ArrayList<>(groups.size());
        }
        while (snapshotCursor < groups.size()) {
            int at = snapshotCursor * width;
            Group group = groups.get(snapshotCursor++);
            List<Member> values = new ArrayList<>(Integer.bitCount(group.mask));
            for (int lane = 0; lane < 4; lane++) {
                if ((group.mask & (1 << lane)) == 0) continue;
                MemberState member = group.patch.members[lane];
                values.add(new Member(member.x, member.y, member.z, member.normal, member.lane,
                    spectrum(member.primary, 0), spectrum(member.primary, 3), spectrum(member.primary, 6),
                    member.skyVisibility, member.skyClass,
                    member.sunlit, member.emission, member.sunDetail));
            }
            var representative = group.representative;
            Key key = group.patch.key;
            Spectrum first = spectrum(smooth, at), higher = higher(smooth, at);
            Spectrum celestialFirst = hasEmitterLight ? spectrum(smooth, at + 6) : first;
            Spectrum celestialHigher = hasEmitterLight ? higher(smooth, at + 6) : higher;
            snapshotSamples.add(new Sample(key.x, key.y, key.z, key.normal, group.mask,
                representative.x, representative.y, representative.z, spectrum(representative.primary, 0),
                representative.skyVisibility, representative.skyClass, representative.sunlit,
                first, higher, celestialFirst, celestialHigher, spectrum(smooth, at + beam), higher(smooth, at + beam),
                representative.emission, values));
            if (clock.getAsLong() - start >= budgetNs) return false;
        }
        snapshot = new Snapshot(bounds, sun, quality, snapshotSamples, knownCells, unknownCells);
        snapshotSamples = null;
        smooth = smoothNext = null;
        return true;
    }

    /** Finds the groups that lie edge to edge with this one on its plane. Geometry and sky classes outlive a restart. */
    private void touch(Group group) {
        group.beside = new int[] {-1, -1, -1, -1};
        group.alike = new float[4];
        Key key = group.patch.key;
        int axis = key.normal / 2;
        for (int side = 0; side < 4; side++) {
            boolean alongV = side >= 2;
            int step = (side & 1) == 0 ? -2 : 2;
            // U is X on Y/Z faces and Y on X faces; V is Z except on Z faces.
            int dx = !alongV && axis != 2 ? step : 0;
            int dy = !alongV && axis == 2 || alongV && axis == 1 ? step : 0;
            int dz = alongV && axis != 1 ? step : 0;
            Patch other = patches.get(new Key(key.x + dx, key.y + dy, key.z + dz, key.normal));
            if (other == null) continue;
            for (int across = 0; across < 2 && group.beside[side] < 0; across++) {
                // The lane on this side of the patch, and the one facing it.
                int near = (side & 1) == 0 ? 0 : 1, far = 1 - near;
                int mine = alongV ? across | near << 1 : near | across << 1;
                int theirs = alongV ? across | far << 1 : far | across << 1;
                MemberState member = other.members[theirs];
                if ((group.mask & (1 << mine)) == 0 || member == null) continue;
                group.beside[side] = member.group;
                float apart = Math.abs(groups.get(member.group).representative.skyClass - group.representative.skyClass);
                // The far shader's rule for faces: fully alike up to two rays in 24 apart, not at all from a quarter of the sky.
                float t = Math.clamp((apart - 1 / 12f) / (0.25f - 1 / 12f), 0f, 1f);
                group.alike[side] = 1 - t * t * (3 - 2 * t);
            }
        }
    }

    /** The orders past the first: three values of the first order, then three of the final one. */
    private static Spectrum higher(float[] orders, int at) {
        return new Spectrum(Math.max(0, orders[at + 3] - orders[at]),
            Math.max(0, orders[at + 4] - orders[at + 1]),
            Math.max(0, orders[at + 5] - orders[at + 2]));
    }

    /** Drops the frozen copy once its consumer is done; the solve and its links stay for a restart. */
    public void releaseSnapshot() {
        snapshot = null; snapshotCursor = smoothCursor = 0;
    }

    private static Spectrum spectrum(float[] values, int offset) {
        return new Spectrum(values[offset], values[offset + 1], values[offset + 2]);
    }

    /** Approximate retained Java storage, including arrays and sparse map entries. */
    public long approximateBytes() {
        long bytes = 256L + 144L * patches.size() + 104L * members.size();
        for (Group group : groups)
            bytes += 104L + 8L * group.hits.length + 12L * group.indirect.length + (group.beside == null ? 0 : 64);
        if (snapshot != null) bytes += 256L * groups.size() + 104L * members.size();
        return bytes;
    }
}
