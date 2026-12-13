package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.HeldLight;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Ray;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Scene;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.function.LongSupplier;

/** Worker-owned face cache. Each sweep gathers from a complete preceding sweep, so
 * propagation speed is independent of traversal order and camera orientation. */
public final class DiffuseField {
    public static final int LAYERS = 5;

    /** Fixed-row callers cap output here. The sparse renderer caps physical spans at submission. */
    public enum PublicationPasses {
        ALL(8), COLD(6), WARM(6), REOPEN(6);

        private final int maxBands;
        PublicationPasses(int maxBands) { this.maxBands = maxBands; }

        /** Warm updates reuse certified visibility and have no intermediate display deadline. */
        public long sliceBudgetNs(Quality quality) {
            return this == WARM ? 500_000L : quality.sliceNs;
        }

        private boolean encodes(int sweep, Quality quality) {
            return switch (this) {
                case ALL -> true;
                case WARM -> sweep == quality.sweeps;
                case COLD -> sweep == quality.sweeps || sweep <= (quality == Quality.FAST ? 2 : 1);
                case REOPEN -> sweep == quality.sweeps || sweep <= 2;
            };
        }
    }
    public enum Quality {
        // Ordinary, nearby, immediate-corner and one-air-voxel gap sample counts,
        // then mixed-sky samples, reach, sweeps and cooperative deadline.
        FAST(12, 18, 30, 36, 96, 12, 4, 750_000),
        FULL(24, 60, 60, 60, 128, 18, 6, 1_500_000);

        private final double[][] hemisphere, nearHemisphere, cornerHemisphere, gapHemisphere;
        private final double[][] skyHemisphere, skyFacingX, skyFacingZ;
        private final int reach;
        private final int sweeps;
        public final long sliceNs;

        public int finalSweep() { return sweeps; }

        // Shared angular quadratures for spatially coarsened radiance. Callers never mutate them.
        double[][] ordinaryDirections() { return hemisphere; }
        double[][] nearDirections() { return nearHemisphere; }
        double[][] cornerDirections() { return cornerHemisphere; }
        double[][] gapDirections() { return gapHemisphere; }
        int transportReach() { return reach; }
        int skySampleCount() { return skyHemisphere.length; }

        Quality(int samples, int nearbySamples, int cornerSamples, int gapSamples, int skySamples,
                int reach, int sweeps, long sliceNs) {
            this.reach = reach;
            this.sweeps = sweeps;
            this.sliceNs = sliceNs;
            skyHemisphere = skyDirections(skySamples);
            // A wall's local u (+/-X faces) or v (+/-Z faces) is world Y.
            // Ray.cast can return SKY only for rising rays. All weights still
            // use the full disk area, including the omitted zero contributions.
            skyFacingX = Arrays.stream(skyHemisphere).filter(d -> d[0] > 0).toArray(double[][]::new);
            skyFacingZ = Arrays.stream(skyHemisphere).filter(d -> d[1] > 0).toArray(double[][]::new);
            hemisphere = directions(samples);
            nearHemisphere = directions(nearbySamples);
            cornerHemisphere = cornerSamples == nearbySamples ? nearHemisphere : directions(cornerSamples);
            gapHemisphere = gapSamples == cornerSamples ? cornerHemisphere : directions(gapSamples);
        }

        private double[][] directionsFor(int count) {
            if (count == hemisphere.length) return hemisphere;
            if (count == FULL.hemisphere.length) return FULL.hemisphere;
            if (count == nearHemisphere.length) return nearHemisphere;
            if (count == cornerHemisphere.length) return cornerHemisphere;
            return gapHemisphere;
        }

        double[][] risingSkyDirections(int normal) {
            if (VoxelTransport.DX[normal] != 0) return skyFacingX;
            if (VoxelTransport.DZ[normal] != 0) return skyFacingZ;
            return skyHemisphere; // A downward face has no coarse sky hit to refine.
        }

        // Each equal-area disk annulus has one sample in each quadrant. Quarter
        // turns give the same profile at a roof edge along either voxel axis.
        private static double[][] skyDirections(int samples) {
            int rings = samples / 4;
            var disk = new double[samples][];
            for (int i = 0; i < rings; i++) {
                double r2 = (i + 0.5) / rings;
                double phi = i * GOLDEN_ANGLE / 4;
                double u = Math.sqrt(r2) * Math.cos(phi), v = Math.sqrt(r2) * Math.sin(phi);
                double w = Math.sqrt(1 - r2);
                disk[4 * i]     = new double[] { u,  v, w};
                disk[4 * i + 1] = new double[] {-v,  u, w};
                disk[4 * i + 2] = new double[] {-u, -v, w};
                disk[4 * i + 3] = new double[] { v, -u, w};
            }
            return disk;
        }

        private static final double GOLDEN_ANGLE = 2.399963229728653;

        private static double[][] directions(int samples) {
            var directions = new double[samples][3];
            for (int i = 0; i < samples; i++) {
                double r2 = (i + 0.5) / samples;
                double phi = GOLDEN_ANGLE * i;
                directions[i] = new double[] {
                    Math.sqrt(r2) * Math.cos(phi), Math.sqrt(r2) * Math.sin(phi), Math.sqrt(1 - r2)
                };
            }
            return directions;
        }
    }

    /** Only exposed faces allocate ray links and per-sweep radiance. Relative hits
     * retain even donors outside the current domain so a recenter can admit them
     * without tracing again. One tagged int stores either a stable toroidal slot
     * (nonnegative), an occlusion (-1), or a relative out-of-domain hit (< -1). */
    private static final class FaceState {
        int[] hits;
        final float[] light;
        // The beam's share of each entry of light, then the sky's: six values where light has three.
        // What is left came from lamps. The three are kept apart through every bounce, so that a
        // frame can give each source the strength it has now.
        final float[] sources;
        Domain resolvedDomain;
        long dependencyBits, visibilityVersion = -1, validatedVersion = -1, primaryVersion;
        int material, computedLevel, tracedSamples, skyHits;
        float skyClass, directSky;
        byte emission;
        short sunDetail;
        boolean topologyChanged, sunlit;
        int shadowReach;
        // The beam reached the face through coloured glass: see the radiance alpha in writeTexels.
        boolean colouredSun;

        FaceState(Quality quality) {
            // After the orders: the settled light, a pass of it being made, and (light alone) the
            // settled light of the solve before.
            light = new float[3 * (quality.sweeps + 4)];
            sources = new float[6 * (quality.sweeps + 3)];
        }

        long bufferBytes() {
            // Approximate 8-byte-aligned objects with compressed references.
            return 96L + arrayBytes(hits.length) + arrayBytes(light.length) + arrayBytes(sources.length);
        }

        private static long arrayBytes(int length) {
            return (16L + 4L * length + 7) & ~7L;
        }
    }

    private Scene scene;
    private Domain domain;
    private final Quality quality;
    private final SectionDependencies dependencies;
    private final SectionDependencies.Recorder recorder;
    private final FaceState[] states;
    private final BitSet activeRows, activeFaces, publishedRows, finalRows, primaryChanges;
    // Local output-order rows that had no potentially published predecessor on this ticket.
    private final BitSet freshColdRows = new BitSet();
    private boolean rowNeedsUpload;
    // Domain-local cells whose complete previous ticket is already displayed. A bit
    // records any channel that could differ, including face presence and inspection layers.
    private BitSet editedCells, evidenceRows;
    private PublicationPasses passes;
    private int[] rowOrder, reopeningOrder;
    private final BitSet reopeningCells = new BitSet(), reopeningRows = new BitSet();
    private BitSet previousChanges, nextChanges;
    // The light does not stop where the sweeps end. Before the last order's rows are sent, the faces that
    // order still moved by a step a screen can show go round again, each pass from the whole pass before
    // it as the sweeps do, until no face moves by such a step: what every further bounce would have
    // added. Kept beside the last order and not in its place, and made again from that order whenever a
    // solve gathers anything, so it is the same light by whatever road the field came to a world.
    private final BitSet settleTouched;
    static final int SETTLE_PASSES = 48;
    private boolean settles = !Boolean.getBoolean("sunsunlantern.fixedBounces"), settled, settleStale = true;
    // 0 the last sweep, 1 start from it, 2 a pass, 3 keep the pass, 4 tell what changed.
    private int settleStage, settlePass, settleFace;
    private long settleGathers, settlePasses;
    private Sun sun;
    private List<HeldLight> heldLights;
    private final Ray ray = new Ray();
    private final SunFootprint sunFootprint = new SunFootprint();
    private int shadowReach;
    private int detailX, detailY, detailZ, detailKey = -1, detailMask, detailSample = 9;
    private boolean detailUnbounded;
    private long detailRays, detailCandidates, detailCertified;
    private int mixedSunFaces;
    private final int size, facesPerRow, faceCount;
    private long epoch = 1;
    private boolean reuseRadiance;
    private int sweep, face, phase;
    private int blockX, blockY, blockZ, blockSlot, surface;
    private FaceState current;
    private boolean changedMaterial;
    private float previousSkyClass;
    private double px, py, pz;
    private short[] pendingTexels;
    private int pendingRow, pendingFace;
    private long visibilityRebuilds, visibilityRays, gatheredFaces, reusedBounceFaces;

    public record Band(int y, int z, int sweep, short[] texels, BitSet changedCells) {
        public Band(int y, int z, int sweep, short[] texels) {
            this(y, z, sweep, texels, null);
        }

        public boolean requiresUpload(int x) { return changedCells == null || changedCells.get(x); }

        public boolean present(int x) {
            int first = x * 6 * LAYERS * 4;
            for (int face = 0; face < 6; face++) {
                if (texels[first + face * LAYERS * 4 + 3] != 0) return true;
            }
            return false;
        }

        public boolean lit(int x) {
            int start = x * 6 * LAYERS * 4;
            for (int at = start; at < start + 6 * LAYERS * 4; at += LAYERS * 4) {
                if ((texels[at] | texels[at+1] | texels[at+2] | texels[at+11]
                    | texels[at+16] | texels[at+17] | texels[at+18]) != 0) {
                    return true;
                }
            }
            return false;
        }
    }

    public DiffuseField(Scene scene, Domain domain, Sun sun) {
        this(scene, domain, sun, Quality.FULL);
    }

    public DiffuseField(Scene scene, Domain domain, Sun sun, Quality quality) {
        this.scene = scene;
        this.domain = domain;
        this.quality = quality;
        this.sun = sun;
        sunFootprint.bind(scene, false);
        heldLights = VoxelTransport.snapshotHeldLights(scene);
        size = domain.size();
        if (size <= 0) throw new IllegalArgumentException("empty diffuse domain");
        facesPerRow = Math.multiplyExact(size, 6);
        faceCount = Math.multiplyExact(facesPerRow, Math.multiplyExact(size, size));
        states = new FaceState[faceCount];
        dependencies = new SectionDependencies(domain, quality.reach);
        recorder = dependencies.recorder();
        activeRows = new BitSet(size * size);
        activeFaces = new BitSet(faceCount);
        publishedRows = new BitSet(size * size);
        finalRows = new BitSet(size * size);
        primaryChanges = new BitSet(faceCount);
        previousChanges = new BitSet(faceCount);
        nextChanges = new BitSet(faceCount);
        settleTouched = new BitSet(faceCount);
    }

    /** End on the last sweep as it stands, without the passes that settle it. Before the first slice. */
    void fixedBounces() {
        if (passes != null || sweep != 0 || face != 0) throw new IllegalStateException("bounces are fixed before the first slice");
        settles = false;
    }

    /** Faces gathered again, and passes made, to settle the last order since the field was made. */
    public long settleGathers() { return settleGathers; }
    public long settlePasses() { return settlePasses; }

    /** Legacy callers may supply a complete geometry equality proof, otherwise
     * conservatively rebuild. Prefer the explicit dirty-region overload. */
    public void restart(Scene scene, Sun sun, boolean sameGeometry) {
        restart(scene, sun, sameGeometry ? new DirtyRegions() : DirtyRegions.all());
    }

    public void restart(Scene scene, Sun sun, DirtyRegions dirty) {
        recenter(scene, domain, sun, dirty);
    }

    /** Move a same-size domain and apply all changes since the preceding snapshot.
     * Overlapping world faces keep their slots. The caller must invalidate/remap
     * its published texture when bounds change; new bands use the new local rows.
     * A new size or quality needs a new field. Safe even during an unfinished solve. */
    public void recenter(Scene scene, Domain bounds, Sun sun, DirtyRegions dirty) {
        if (bounds.size() != size) throw new IllegalArgumentException("diffuse domain size changed");
        var held = VoxelTransport.snapshotHeldLights(scene);
        reuseRadiance = complete();
        this.scene = scene;
        this.sun = sun;
        sunFootprint.bind(scene, dirty.isEmpty());
        mixedSunFaces = 0;
        heldLights = held;
        epoch++;
        if (!bounds.equals(domain)) {
            settleStale = true;
            clearLeaving(bounds);
            if (passes == PublicationPasses.ALL) publishedRows.clear();
            else retainPublishedRows(bounds);
            domain = bounds;
            dependencies.bounds(domain);
        }
        dependencies.invalidate(dirty, epoch);
        // A partial link batch is resumable if none of its observed sections
        // changed. Primary and Jacobi work are generation-specific.
        ray.dependencies = null;
        current = null;
        pendingTexels = null;
        passes = null;
        editedCells = evidenceRows = null;
        reopeningCells.clear();
        reopeningRows.clear();
        reopeningOrder = null;
        activeRows.clear();
        finalRows.clear();
        freshColdRows.clear();
        activeFaces.clear();
        primaryChanges.clear();
        previousChanges.clear();
        nextChanges.clear();
        sweep = face = phase = 0;
        settled = false;
        settleStage = settlePass = settleFace = 0;
        settleTouched.clear();
    }

    /** Freeze the near cube and Sun index at ticket issue, before any worker slice.
     * Default reference callers keep the center-only transport representation. */
    public void sunDetail(int cameraX, int cameraY, int cameraZ, int key) {
        if (passes != null || sweep != 0 || face != 0) throw new IllegalStateException("detail must precede the first slice");
        if (key < 0 || key >= SunDetail.KEYS) throw new IllegalArgumentException("invalid Sun index");
        detailX = cameraX;
        detailY = cameraY;
        detailZ = cameraZ;
        detailKey = key;
    }

    public int sunDetailRadius() { return quality == Quality.FAST ? 8 : 12; }

    /** A face that turns to the Sun and may be drawn with a Sun mask. */
    private boolean sunReceiver(int normal) {
        return detailKey >= 0 && VoxelTransport.diffuse(surface) && sun.power() > 0
            && VoxelTransport.DX[normal] * sun.x() + VoxelTransport.DY[normal] * sun.y()
                + VoxelTransport.DZ[normal] * sun.z() > 0;
    }

    private boolean detailReceiver(int normal) {
        int radius = sunDetailRadius();
        return sunReceiver(normal)
            && Math.abs((long) blockX - detailX) <= radius
            && Math.abs((long) blockY - detailY) <= radius
            && Math.abs((long) blockZ - detailZ) <= radius;
    }

    /** Called after recenter only for a warm, same-domain edit against its fully submitted
     * predecessor. The caller includes receivers whose publication must be refreshed even
     * when their transport is identical. Interrupted solves use ordinary complete final rows. */
    public void restrictEditOutput(BitSet refresh) { restrictEditOutput(refresh, new BitSet()); }

    public void restrictEditOutput(BitSet refresh, BitSet rowsForMeter) {
        if (!reuseRadiance || passes != null) throw new IllegalStateException("edit output requires a completed predecessor");
        editedCells = (BitSet) refresh.clone();
        evidenceRows = (BitSet) rowsForMeter.clone();
    }

    /** Domain-local receivers known to have been dark on screen. Their primary and
     * early indirect rows may be shown while the rest of the edit waits for convergence.
     * This display selection is valid even when the preceding solve was interrupted. */
    public void enableReopening(BitSet domainLocalCells) {
        if (passes != null) throw new IllegalStateException("reopening must precede the first worker slice");
        if (domainLocalCells.length() > faceCount / 6) throw new IllegalArgumentException("reopening cell outside domain");
        reopeningCells.clear();
        reopeningCells.or(domainLocalCells);
        reopeningRows.clear();
        for (int i = reopeningCells.nextSetBit(0); i >= 0;) {
            int row = i / size;
            reopeningRows.set(row);
            i = reopeningCells.nextSetBit((row + 1) * size);
        }
    }

    private boolean earlyReopening() { return passes == PublicationPasses.REOPEN && sweep < quality.sweeps; }

    private void changedOutput(int ordinal) {
        if (editedCells != null) {
            int row = localRow(ordinal / facesPerRow);
            editedCells.set(row * size + ordinal % facesPerRow / 6);
        }
    }

    private void retainPublishedRows(Domain bounds) {
        // Radiance is wrapped by world coordinates; the client retains the overlapping published cells.
        if (domain.x() + size <= bounds.x() || bounds.x() + size <= domain.x()) {
            publishedRows.clear();
            return;
        }
        if (domain.y() == bounds.y() && domain.z() == bounds.z()) return;
        for (int y = domain.y(); y < domain.y() + size; y++) {
            for (int z = domain.z(); z < domain.z() + size; z++) {
                if (y < bounds.y() || y >= bounds.y() + size || z < bounds.z() || z >= bounds.z() + size) {
                    publishedRows.clear(atlasRow(y, z));
                }
            }
        }
    }

    private int atlasRow(int y, int z) {
        return Math.floorMod(y, size) * size + Math.floorMod(z, size);
    }

    private int localRow(int ordinal) {
        if (passes == PublicationPasses.ALL) return ordinal;
        return reopeningOrder == null ? rowOrder[ordinal] : reopeningOrder[ordinal];
    }

    private int atlasRow(int localRow) {
        return atlasRow(domain.y() + localRow / size, domain.z() + localRow % size);
    }

    private void clearLeaving(Domain bounds) {
        int x0 = Math.max(domain.x(), bounds.x()), x1 = Math.min(domain.x() + size, bounds.x() + size);
        if (x0 >= x1 || domain.y() + size <= bounds.y() || bounds.y() + size <= domain.y()
            || domain.z() + size <= bounds.z() || bounds.z() + size <= domain.z()) {
            Arrays.fill(states, null);
            return;
        }
        if (complete() && domain.y() == bounds.y() && domain.z() == bounds.z()) {
            // Every live face of a finished solve has an encoded row. Previously encoded empty
            // rows are harmless. An interrupted primary scan can hold a face before its first band.
            for (int row = publishedRows.nextSetBit(0); row >= 0; row = publishedRows.nextSetBit(row + 1)) {
                int base = row * facesPerRow;
                clearRange(base, domain.x(), x0);
                clearRange(base, x1, domain.x() + size);
            }
            return;
        }
        for (int y = domain.y(); y < domain.y() + size; y++) {
            for (int z = domain.z(); z < domain.z() + size; z++) {
                int row = (Math.floorMod(y, size) * size + Math.floorMod(z, size)) * facesPerRow;
                if (y < bounds.y() || y >= bounds.y() + size || z < bounds.z() || z >= bounds.z() + size) {
                    Arrays.fill(states, row, row + facesPerRow, null);
                } else {
                    clearRange(row, domain.x(), x0);
                    clearRange(row, x1, domain.x() + size);
                }
            }
        }
    }

    private void clearRange(int row, int from, int to) {
        if (from >= to) return;
        int x = Math.floorMod(from, size);
        int first = Math.min(to - from, size - x);
        Arrays.fill(states, row + x * 6, row + (x + first) * 6, null);
        if (first < to - from) Arrays.fill(states, row, row + (to - from - first) * 6, null);
    }

    private int slot(int x, int y, int z, int normal) {
        return ((Math.floorMod(y, size) * size + Math.floorMod(z, size)) * size + Math.floorMod(x, size)) * 6 + normal;
    }

    private int localSlot(int index) {
        int block = index / 6;
        int row = localRow(block / size);
        return slot(domain.x() + block % size, domain.y() + row / size,
            domain.z() + row % size, index % 6);
    }

    public boolean complete() {
        return sweep > quality.sweeps;
    }

    /** At most one ray, one emitter, one gather, or a small encoding batch between
     * deadline checks. No deadline can preempt a JVM pause or a Scene callback.
     * Even a zero budget advances one work quantum. */
    public List<Band> advance(long budgetNs) {
        return advance(budgetNs, PublicationPasses.ALL);
    }

    public List<Band> advance(long budgetNs, PublicationPasses output) {
        return advance(budgetNs, output, System::nanoTime);
    }

    List<Band> advance(long budgetNs, LongSupplier clock) {
        return advance(budgetNs, PublicationPasses.ALL, clock);
    }

    /** Sparse renderer batches may span several draws. The render thread independently caps physical copies. */
    public List<Band> advanceSparse(long budgetNs, PublicationPasses output) {
        if (output == PublicationPasses.ALL) throw new IllegalArgumentException("Sparse output requires a renderer pass");
        return advance(budgetNs, output, System::nanoTime, GiSparseTransfers.MAX_WRITES);
    }

    List<Band> advance(long budgetNs, PublicationPasses output, LongSupplier clock) {
        return advance(budgetNs, output, clock, output.maxBands);
    }

    private List<Band> advance(long budgetNs, PublicationPasses output, LongSupplier clock, int maxBands) {
        long start = clock.getAsLong();
        if (passes == null) {
            passes = java.util.Objects.requireNonNull(output);
            if (passes != PublicationPasses.ALL && rowOrder == null) {
                int rows = size * size;
                rowOrder = new int[rows];
                int bits = Integer.SIZE - Integer.numberOfLeadingZeros(rows - 1);
                // Enumerating a padded radix-two range and omitting out-of-domain rows also works for odd sizes.
                for (int i = 0, n = 0; n < rows; i++) {
                    int row = Integer.reverse(i) >>> (Integer.SIZE - bits);
                    if (row < rows) rowOrder[n++] = row;
                }
            }
            if (passes == PublicationPasses.REOPEN && !reopeningRows.isEmpty()) {
                // Preserve the distributed scan order within each group. Visiting the
                // reopening rows first lets primary light reach them within a slice.
                reopeningOrder = new int[rowOrder.length];
                int first = 0, rest = reopeningRows.cardinality();
                for (int row : rowOrder) {
                    if (reopeningRows.get(row)) reopeningOrder[first++] = row;
                    else reopeningOrder[rest++] = row;
                }
                // A temporary early target always needs its final value, including
                // when that value equals the prior generation's converged target.
                if (editedCells != null) editedCells.or(reopeningCells);
            }
        } else if (passes != output) {
            throw new IllegalArgumentException("Cannot change publication passes during a solve");
        }
        List<Band> bands = new ArrayList<>(maxBands);
        while (!complete() && bands.size() < maxBands) {
            if (pendingTexels != null) {
                int rowStart = pendingRow * facesPerRow;
                int rowEnd = rowStart + facesPerRow;
                int row = localRow(pendingRow);
                for (int work = 0; work < 8 && pendingFace >= 0 && pendingFace < rowEnd; work++) {
                    int index = pendingFace - rowStart;
                    if (!earlyReopening() || reopeningCells.get(row * size + index / 6)) encodeFace(index);
                    pendingFace = activeFaces.nextSetBit(pendingFace + 1);
                }
                if (pendingFace < 0 || pendingFace >= rowEnd) {
                    var cells = earlyReopening() ? reopeningCells : editedCells;
                    var changed = cells == null ? null : cells.get(row * size, (row + 1) * size);
                    bands.add(new Band(row / size, row % size, sweep, pendingTexels, changed));
                    // A later ticket can supersede even a returned clear band before the render thread accepts it.
                    // Remember the potentially published receiver row until it leaves the world overlap.
                    if (passes == PublicationPasses.ALL) publishedRows.set(atlasRow(row), activeRows.get(pendingRow));
                    else if (activeRows.get(pendingRow)) publishedRows.set(atlasRow(row));
                    pendingTexels = null;
                    if (face == faceCount) {
                        finishSweep();
                        break;
                    }
                }
            } else {
                if (settles && !settled && sweep == quality.sweeps) {
                    settleStep();
                    if (clock.getAsLong() - start >= budgetNs) break;
                    continue;
                }
                if (sweep > 0 && face % facesPerRow == 0) {
                    var rows = sweep == quality.sweeps && passes != PublicationPasses.ALL ? finalRows : activeRows;
                    int row = rows.nextSetBit(face / facesPerRow);
                    if (row < 0) {
                        finishSweep();
                        if (passes != PublicationPasses.WARM || complete() || clock.getAsLong() - start >= budgetNs) break;
                        // This order has no published output. Its Jacobi dependencies are complete.
                        continue;
                    }
                    face = row * facesPerRow;
                    rowNeedsUpload = !freshColdRows.get(row) || sweep == quality.sweeps || !passes.encodes(sweep, quality);
                }
                int before = face;
                if (sweep == 0) {
                    primaryStep();
                } else {
                    int rowEnd = (face / facesPerRow + 1) * facesPerRow;
                    int nextFace = activeFaces.nextSetBit(face);
                    if (nextFace < 0 || nextFace >= rowEnd) {
                        face = rowEnd;
                    } else {
                        int slot = localSlot(nextFace);
                        gather(slot, nextFace);
                        if (!rowNeedsUpload && (!earlyReopening()
                            || reopeningCells.get(localRow(nextFace / facesPerRow) * size + nextFace % facesPerRow / 6))
                            && addedIndirect(states[slot])) rowNeedsUpload = true;
                        face = nextFace + 1;
                    }
                }
                if (face != before && face % facesPerRow == 0) {
                    int row = before / facesPerRow;
                    boolean active = activeRows.get(row);
                    boolean clear = sweep == 0 && publishedRows.get(atlasRow(localRow(row)));
                    if (passes != PublicationPasses.ALL && sweep == 0 && (active || clear)) finalRows.set(row);
                    if (sweep == 0 && active && (passes == PublicationPasses.COLD && !clear
                        || earlyReopening() && reopeningRows.get(localRow(row)))) freshColdRows.set(row);
                    int firstCell = localRow(row) * size;
                    int nextEdit = editedCells == null ? -1 : editedCells.nextSetBit(firstCell);
                    boolean needsBand = earlyReopening() ? reopeningRows.get(firstCell / size)
                        : editedCells == null || evidenceRows.get(firstCell / size)
                            || nextEdit >= firstCell && nextEdit < firstCell + size;
                    if (needsBand && passes.encodes(sweep, quality) && (sweep == 0 || rowNeedsUpload)
                        && (active || clear || sweep == quality.sweeps && finalRows.get(row))) {
                        pendingRow = row;
                        pendingFace = activeFaces.nextSetBit(row * facesPerRow);
                        pendingTexels = new short[facesPerRow * LAYERS * 4];
                    } else if (face == faceCount) {
                        finishSweep();
                        if (passes != PublicationPasses.WARM) break;
                    }
                }
            }
            if (clock.getAsLong() - start >= budgetNs) break;
        }
        return bands;
    }

    private void finishSweep() {
        face = 0;
        if (sweep == 0 && activeRows.isEmpty()) {
            // An empty gather has no dependencies. Only retained row clears can still need a final upload.
            sweep = finalRows.isEmpty() ? quality.finalSweep() + 1 : quality.finalSweep();
            return;
        }
        sweep++;
        if (sweep > 1) {
            var old = previousChanges;
            previousChanges = nextChanges;
            nextChanges = old;
            nextChanges.clear();
        }
    }

    private void primaryStep() {
        int normal = face % 6;
        if (phase == 0) {
            if (normal == 0) {
                int block = face / 6;
                blockX = domain.x() + block % size;
                int row = localRow(block / size);
                blockY = domain.y() + row / size;
                blockZ = domain.z() + row % size;
                blockSlot = slot(blockX, blockY, blockZ, 0);
                surface = scene.cell(blockX, blockY, blockZ);
                if (!VoxelTransport.receives(surface)) {
                    for (int i = blockSlot; i < blockSlot + 6; i++) remove(i);
                    face += 6;
                    return;
                }
            }
            int slot = blockSlot + normal;
            current = states[slot];
            boolean reusable = current != null && current.material == surface
                && dependencies.valid(current.dependencyBits, blockX, blockY, blockZ, current.validatedVersion);
            boolean valid = reusable && current.visibilityVersion >= 0;
            if (!valid && !VoxelTransport.exposed(scene, blockX, blockY, blockZ, normal)) {
                remove(slot);
                current = null;
                face++;
                return;
            }
            changedMaterial = current == null || current.material != surface;
            if (current == null) current = states[slot] = new FaceState(quality);
            previousSkyClass = current.skyClass;
            current.material = surface;
            current.validatedVersion = epoch;
            current.topologyChanged = !valid;
            px = VoxelTransport.point(blockX, VoxelTransport.DX[normal]);
            py = VoxelTransport.point(blockY, VoxelTransport.DY[normal]);
            pz = VoxelTransport.point(blockZ, VoxelTransport.DZ[normal]);
            if (valid) {
                phase = 2;
            } else {
                recorder.begin(blockX, blockY, blockZ, reusable ? current.dependencyBits : 0);
                if (!reusable) {
                    recorder.visit(blockX, blockY, blockZ);
                    recorder.visit(blockX + VoxelTransport.DX[normal],
                        blockY + VoxelTransport.DY[normal], blockZ + VoxelTransport.DZ[normal]);
                    int samples = neighborhoodSamples(normal);
                    if (current.hits == null || current.hits.length != samples) current.hits = new int[samples];
                    current.tracedSamples = current.skyHits = 0;
                    current.visibilityVersion = -1;
                    visibilityRebuilds++;
                }
                current.dependencyBits = recorder.bits();
                phase = 1;
            }
        } else if (phase == 1) {
            traceLink(normal);
        } else if (phase == 2) {
            if (current.topologyChanged || current.resolvedDomain != domain) resolveLinks();
            boolean detail = detailReceiver(normal);
            // Out of the camera's cube a face is still drawn in thirds where the Sun comes through leaves:
            // a canopy's shade is light and dark in patches smaller than a block at any distance.
            boolean leafCandidate = !detail && sunReceiver(normal);
            boolean certify = false;
            if (detail || leafCandidate) sunFootprint.begin(scene, normal);
            if (detail) {
                detailCandidates++;
                double endNormal = VoxelTransport.DX[normal] != 0 ? px + 56 * sun.x()
                    : VoxelTransport.DY[normal] != 0 ? py + 56 * sun.y() : pz + 56 * sun.z();
                // Conservative DDA contacts can straddle the range cutoff on this slab.
                certify = ray.dependencies == null
                    && Math.abs(endNormal - Math.rint(endNormal)) > 1e-8 + 4 * Math.ulp(endNormal);
            }
            ray.primary.begin(detail || leafCandidate ? sunFootprint : scene, sun, ray, px, py, pz, normal,
                current.directSky, heldLights);
            shadowReach = ray.primary.shadowReach();
            detailMask = 0;
            detailSample = 9;
            // A mask traced through leaves holds wherever the camera goes: the Region does not fade it.
            detailUnbounded = (detail || leafCandidate) && sunFootprint.leaves;
            if (leafCandidate && sunFootprint.leaves && (ray.primary.sunlit() || ray.fullCubeHit)) {
                detailMask = ray.primary.sunlit() ? SunDetail.MASK : 0;
                detailSample = 0;
            } else if (detail && (ray.primary.sunlit() || ray.fullCubeHit)) {
                if (certify && sunFootprint.uniform) {
                    detailCertified++;
                    // Every lane passes the captured blocks as the centre did. Over far terrain each
                    // ends at its own point, and the edge of a far shadow may lie between them.
                    if (sun.far() != null && ray.sunPastCells()) {
                        detailMask = farDetail(normal, ray.sunSkyAt());
                        if (detailMask != SunDetail.MASK) shadowReach = VoxelTransport.Ray.KEEP_SHADE;
                    }
                } else {
                    detailMask = ray.primary.sunlit() ? SunDetail.MASK : 0;
                    detailSample = 0;
                }
            }
            phase = 3;
        } else if (detailSample < 9) {
            traceSunDetail(normal);
        } else if (!ray.primary.complete()) {
            ray.primary.step(scene, ray);
        } else {
            int slot = blockSlot + normal;
            boolean changed = ray.primary.write(current.light, 0);
            ray.primary.writeSources(current.sources, 0);
            if (!reuseRadiance || changedMaterial || changed) primaryChanges.set(slot);
            byte emission = (byte) scene.emission(blockX, blockY, blockZ);
            // A retrace can select identical sky and radiance even when its donor
            // links change. The links still drive every affected Jacobi gather.
            short word = Float.floatToFloat16(SunDetail.word(detailMask, detailKey, detailUnbounded));
            if (changed || changedMaterial || previousSkyClass != current.skyClass || current.sunlit != ray.primary.sunlit()
                || current.colouredSun != ray.primary.colouredSun() || current.emission != emission || current.sunDetail != word) changedOutput(face);
            if (liveBeam && current.shadowReach != shadowReach) changedOutput(face);
            current.shadowReach = shadowReach;
            current.sunDetail = word;
            if (word != 0) mixedSunFaces++;
            current.sunlit = ray.primary.sunlit();
            current.colouredSun = ray.primary.colouredSun();
            current.emission = emission;
            current.primaryVersion = epoch;
            current.computedLevel = 0;
            activeRows.set(face / facesPerRow);
            activeFaces.set(face);
            current = null;
            phase = 0;
            face++;
        }
    }

    private int farDetail(int normal, double along) {
        int mask = 0;
        for (int sample = 0; sample < 9; sample++) {
            double u = (sample % 3 - 1) / 3.0, v = (sample / 3 - 1) / 3.0;
            double x = px + (VoxelTransport.DX[normal] == 0 ? u : 0);
            double y = py + (VoxelTransport.DY[normal] != 0 ? 0 : VoxelTransport.DX[normal] != 0 ? u : v);
            double z = pz + (VoxelTransport.DZ[normal] == 0 ? v : 0);
            if (sun.far().lit(x + sun.x() * along, y + sun.y() * along, z + sun.z() * along)) mask |= 1 << sample;
        }
        return mask;
    }

    private void traceSunDetail(int normal) {
        double u = (detailSample % 3 - 1) / 3.0, v = (detailSample / 3 - 1) / 3.0;
        double x = px + (VoxelTransport.DX[normal] == 0 ? u : 0);
        double y = py + (VoxelTransport.DY[normal] != 0 ? 0 : VoxelTransport.DX[normal] != 0 ? u : v);
        double z = pz + (VoxelTransport.DZ[normal] == 0 ? v : 0);
        // Like the center primary, these 56-block rays are re-traced on every ticket.
        // The cached donor recorder only covers 12/18 blocks and is intentionally not attached.
        int hit = ray.castSun(scene, sun, x, y, z, 56, 1);
        boolean lit = VoxelTransport.laneLit(ray, hit, ray.primary.sunlit(), ray.primary.colouredSun());
        if (lit) detailMask |= 1 << detailSample;
        else {
            detailMask &= ~(1 << detailSample);
            shadowReach = Math.max(shadowReach, ray.shadowReach());
        }
        detailRays++;
        if (++detailSample == 4) detailSample++; // the center is the original primary ray
    }

    private void remove(int slot) {
        if (states[slot] != null) {
            states[slot] = null;
            primaryChanges.set(slot);
            changedOutput(face);
        }
    }

    /** Classify receiver-side geometry within two voxels, not source strength.
     * Record all queries, including negative tests, so a later edit can enter or
     * leave the refined class. Open planar faces keep their ordinary
     * estimator. A close perpendicular wall, corner or one-cell passage uses a
     * denser equal-area disk quadrature, still from the exact face center.
     * An opposing face across one air voxel gets a dedicated gap budget: a
     * small opening in such a nearby plane has a particularly small projected
     * solid angle. Fast grades the budgets by proximity; Full uses 60 for
     * each refined class. The geometry queries stay in the same
     * bounded dependency mask. Neither emitters nor time select it. */
    private int neighborhoodSamples(int normal) {
        int ax = blockX + VoxelTransport.DX[normal];
        int ay = blockY + VoxelTransport.DY[normal];
        int az = blockZ + VoxelTransport.DZ[normal];
        if (nearOccupied(ax + VoxelTransport.DX[normal],
            ay + VoxelTransport.DY[normal], az + VoxelTransport.DZ[normal]))
            return quality.gapHemisphere.length;
        for (int side = 0; side < 6; side++) {
            if (side / 2 == normal / 2) continue;
            if (nearOccupied(ax + VoxelTransport.DX[side],
                ay + VoxelTransport.DY[side], az + VoxelTransport.DZ[side]))
                return quality.cornerHemisphere.length;
        }
        for (int side = 0; side < 6; side++) {
            if (side / 2 == normal / 2) continue;
            if (nearOccupied(ax + 2 * VoxelTransport.DX[side],
                ay + 2 * VoxelTransport.DY[side], az + 2 * VoxelTransport.DZ[side]))
                return quality.nearHemisphere.length;
        }
        // Under an overhead blocker, lateral sky can supply all of the primary light.
        // Resolve its angular extent at the ordinary Full density, still within Fast reach.
        // The exposure check already registered this air cell and its heightmap section.
        if (quality == Quality.FAST && normal == 1 && !scene.openSky(ax, ay, az))
            return Quality.FULL.hemisphere.length;
        return quality.hemisphere.length;
    }

    private boolean nearOccupied(int x, int y, int z) {
        recorder.visit(x, y, z);
        return scene.cell(x, y, z) != VoxelTransport.AIR;
    }

    private void traceLink(int normal) {
        int donors = current.hits.length;
        int sample = current.tracedSamples;
        boolean donor = sample < donors;
        var directions = donor ? quality.directionsFor(donors) : quality.risingSkyDirections(normal);
        var direction = directions[donor ? sample : sample - donors];
        int result;
        ray.dependencies = recorder;
        try {
            result = VoxelTransport.gather(scene, ray, px, py, pz, normal,
                direction[0], direction[1], direction[2], quality.reach);
        } finally {
            ray.dependencies = null;
        }
        current.dependencyBits = recorder.bits();
        visibilityRays++;
        if (result == VoxelTransport.SKY) current.skyHits++;
        current.tracedSamples++;
        if (donor) {
            current.hits[sample] = VoxelTransport.diffuse(result)
                ? relativeHit(ray.x, ray.y, ray.z, ray.normal) : VoxelTransport.OCCLUDED;
            if (current.tracedSamples < donors) return;
            current.skyClass = (float) current.skyHits / donors;
            if (current.skyHits > 0 && current.skyHits < donors) {
                // Keep the donor-grid class for exact shade and history matches.
                // Only the sky irradiance needs the finer angular integral.
                current.skyHits = 0;
                return;
            }
            current.directSky = current.skyClass;
        } else {
            if (current.tracedSamples - donors < directions.length) return;
            current.directSky = (float) current.skyHits / quality.skyHemisphere.length;
        }
        current.visibilityVersion = epoch;
        // All donor hits are now relative, including previously out-of-domain hits.
        current.resolvedDomain = null;
        phase = 2;
    }

    private int relativeHit(int x, int y, int z, int normal) {
        // Reach is at most 18; each hit delta fits in six signed-offset bits.
        int packed = ((x - blockX + 32) << 15) | ((y - blockY + 32) << 9)
            | ((z - blockZ + 32) << 3) | normal;
        return -2 - packed;
    }

    private int unwrap(int coordinate, int origin) {
        return origin + Math.floorMod(coordinate - Math.floorMod(origin, size), size);
    }

    private void resolveLinks() {
        for (int i = 0; i < current.hits.length; i++) {
            int old = current.hits[i];
            if (old == VoxelTransport.OCCLUDED) continue;
            int x, y, z, normal;
            if (old >= 0) {
                // Decode a previously admitted toroidal slot in its original
                // domain. If it leaves the new domain, keep its relative hit.
                int block = old / 6;
                Domain prior = current.resolvedDomain;
                x = unwrap(block % size, prior.x());
                y = unwrap(block / (size * size), prior.y());
                z = unwrap(block / size % size, prior.z());
                normal = old % 6;
            } else {
                int relative = -2 - old;
                x = blockX + (relative >>> 15) - 32;
                y = blockY + ((relative >>> 9) & 63) - 32;
                z = blockZ + ((relative >>> 3) & 63) - 32;
                normal = relative & 7;
            }
            int hit = domain.face(x, y, z, normal) >= 0 ? slot(x, y, z, normal) : relativeHit(x, y, z, normal);
            if (old != hit) current.topologyChanged = true;
            current.hits[i] = hit;
        }
        current.resolvedDomain = domain;
    }

    /** One face of one stage of settling the last order, or the end of the stage. */
    private void settleStep() {
        int last = quality.sweeps * 3, kept = last + 3, pass = last + 6, old = last + 9;
        if (settleStage == 3) {
            int slot = settleTouched.nextSetBit(settleFace);
            if (slot >= 0) {
                var state = states[slot];
                System.arraycopy(state.light, pass, state.light, kept, 3);
                System.arraycopy(state.sources, 2 * pass, state.sources, 2 * kept, 6);
                settleFace = slot + 1;
                return;
            }
            settleTouched.clear();
            settlePasses++;
            var swap = previousChanges;
            previousChanges = nextChanges;
            nextChanges = swap;
            nextChanges.clear();
            settleFace = 0;
            settleStage = previousChanges.isEmpty() || ++settlePass == SETTLE_PASSES ? 4 : 2;
            return;
        }
        int next = activeFaces.nextSetBit(settleFace);
        if (next >= 0) {
            int slot = localSlot(next);
            var state = states[slot];
            float[] light = state.light;
            switch (settleStage) {
                case 0 -> gather(slot, next);
                case 1 -> {
                    System.arraycopy(light, kept, light, old, 3);
                    System.arraycopy(light, last, light, kept, 3);
                    System.arraycopy(state.sources, 2 * last, state.sources, 2 * kept, 6);
                    // The order this sweep added is the step the next would add, times what the room gives back.
                    if (settleStep(light[last], light[last - 3], light[0]) || settleStep(light[last + 1], light[last - 2], light[1])
                        || settleStep(light[last + 2], light[last - 1], light[2])) previousChanges.set(slot);
                }
                case 2 -> settleGather(slot);
                default -> {
                    if (light[kept] != light[old] || light[kept + 1] != light[old + 1] || light[kept + 2] != light[old + 2]) {
                        changedOutput(next);
                    }
                }
            }
            settleFace = next + 1;
            return;
        }
        settleFace = 0;
        switch (settleStage) {
            case 0 -> {
                // Nothing gathered since the light last settled: it stands.
                if (settleStale || !primaryChanges.isEmpty()) {
                    settleStale = true;
                    previousChanges.clear();
                    nextChanges.clear();
                    settleStage = 1;
                } else settled = true;
            }
            case 1 -> {
                settlePass = 0;
                settleStage = previousChanges.isEmpty() ? 4 : 2;
            }
            case 2 -> settleStage = 3;
            default -> {
                settleStale = false;
                settled = true;
            }
        }
    }

    /** A pass of the settled light on one face, from the pass before on the faces it sees, where any of those moved. */
    private void settleGather(int slot) {
        var state = states[slot];
        boolean due = false;
        for (int hit : state.hits) {
            if (hit >= 0 && previousChanges.get(hit)) {
                due = true;
                break;
            }
        }
        if (!due) return;
        int at = quality.sweeps * 3 + 3, sourcesAt = at * 2;
        float red = 0, green = 0, blue = 0;
        float s0 = 0, s1 = 0, s2 = 0, s3 = 0, s4 = 0, s5 = 0;
        for (int hit : state.hits) {
            if (hit < 0) continue;
            var donor = states[hit];
            if (donor == null) continue;
            int material = donor.material;
            float ar = VoxelTransport.albedo(material, 0), ag = VoxelTransport.albedo(material, 1),
                ab = VoxelTransport.albedo(material, 2);
            float[] given = donor.sources;
            red += ar * (donor.light[0] + donor.light[at]);
            green += ag * (donor.light[1] + donor.light[at + 1]);
            blue += ab * (donor.light[2] + donor.light[at + 2]);
            s0 += ar * (given[0] + given[sourcesAt]); s1 += ag * (given[1] + given[sourcesAt + 1]);
            s2 += ab * (given[2] + given[sourcesAt + 2]); s3 += ar * (given[3] + given[sourcesAt + 3]);
            s4 += ag * (given[4] + given[sourcesAt + 4]); s5 += ab * (given[5] + given[sourcesAt + 5]);
        }
        int n = state.hits.length;
        red /= n;
        green /= n;
        blue /= n;
        float[] light = state.light, kept = state.sources;
        if (settleStep(red, light[at], light[0]) || settleStep(green, light[at + 1], light[1])
            || settleStep(blue, light[at + 2], light[2])) nextChanges.set(slot);
        int to = at + 3;
        light[to] = red;
        light[to + 1] = green;
        light[to + 2] = blue;
        kept[2 * to] = s0 / n; kept[2 * to + 1] = s1 / n; kept[2 * to + 2] = s2 / n;
        kept[2 * to + 3] = s3 / n; kept[2 * to + 4] = s4 / n; kept[2 * to + 5] = s5 / n;
        settleTouched.set(slot);
        settleGathers++;
    }

    /** Whether a channel moved by a step worth another pass: a 256th of the light on the face. */
    private static boolean settleStep(float now, float before, float primary) {
        return Math.abs(now - before) > (primary + now) * (1 / 256f) + 1e-7f;
    }

    /** Where a face's light of this order is kept: for the last order, the settled light. */
    private int shown(int order) {
        return settles && order == quality.sweeps ? order + 1 : order;
    }

    private void gather(int slot, int ordinal) {
        var state = states[slot];
        if (settled) {
            state.computedLevel = sweep;
            return;
        }
        boolean changed = !reuseRadiance || state.topologyChanged;
        if (!changed) {
            for (int hit : state.hits) {
                if (hit >= 0 && (primaryChanges.get(hit) || previousChanges.get(hit))) {
                    changed = true;
                    break;
                }
            }
        }
        if (changed) {
            float red = 0, green = 0, blue = 0;
            float s0 = 0, s1 = 0, s2 = 0, s3 = 0, s4 = 0, s5 = 0;
            int from = (sweep - 1) * 3, sourcesFrom = from * 2;
            for (int hit : state.hits) {
                if (hit < 0) continue;
                var donor = states[hit];
                if (donor == null) continue;
                int material = donor.material;
                float ar = VoxelTransport.albedo(material, 0), ag = VoxelTransport.albedo(material, 1),
                    ab = VoxelTransport.albedo(material, 2);
                float[] given = donor.sources;
                if (sweep == 1) {
                    red += ar * donor.light[0]; green += ag * donor.light[1]; blue += ab * donor.light[2];
                    s0 += ar * given[0]; s1 += ag * given[1]; s2 += ab * given[2];
                    s3 += ar * given[3]; s4 += ag * given[4]; s5 += ab * given[5];
                } else {
                    red += ar * (donor.light[0] + donor.light[from]);
                    green += ag * (donor.light[1] + donor.light[from + 1]);
                    blue += ab * (donor.light[2] + donor.light[from + 2]);
                    s0 += ar * (given[0] + given[sourcesFrom]); s1 += ag * (given[1] + given[sourcesFrom + 1]);
                    s2 += ab * (given[2] + given[sourcesFrom + 2]); s3 += ar * (given[3] + given[sourcesFrom + 3]);
                    s4 += ag * (given[4] + given[sourcesFrom + 4]); s5 += ab * (given[5] + given[sourcesFrom + 5]);
                }
            }
            int to = sweep * 3;
            red /= state.hits.length;
            green /= state.hits.length;
            blue /= state.hits.length;
            float[] kept = state.sources;
            int n = state.hits.length;
            kept[2 * to] = s0 / n; kept[2 * to + 1] = s1 / n; kept[2 * to + 2] = s2 / n;
            kept[2 * to + 3] = s3 / n; kept[2 * to + 4] = s4 / n; kept[2 * to + 5] = s5 / n;
            if (red != state.light[to] || green != state.light[to + 1] || blue != state.light[to + 2]) {
                nextChanges.set(slot);
                if (sweep == 1 || sweep == quality.sweeps) changedOutput(ordinal);
            }
            state.light[to] = red;
            state.light[to + 1] = green;
            state.light[to + 2] = blue;
            settleStale = true;
            gatheredFaces++;
        } else {
            reusedBounceFaces++;
        }
        state.computedLevel = sweep;
    }

    /** For a fresh row the primary has already been sent. The first two indirect orders can
     * be intermediate outputs. Their other encoded channels remain identical. */
    private boolean addedIndirect(FaceState state) {
        float[] light = state.light;
        if (sweep == 1) return light[3] > 0 || light[4] > 0 || light[5] > 0;
        // encodeFace clamps the higher-bounce contribution to zero when it is below the first.
        return light[6] > light[3] || light[7] > light[4] || light[8] > light[5];
    }

    /**
     * Set where the white beam is traced toward each frame's own Sun as the faces are drawn (live_beam.glsl).
     * A face's published light then leaves out what the beam itself gave it: the beam's bounces, the sky and
     * lamps stay, and so does a beam that glass coloured. Its class still says whether the solved Sun reached it.
     * The exposure meter reads published faces and reads them without that beam.
     */
    public static volatile boolean liveBeam;

    private void encodeFace(int i) {
        var state = states[localSlot(pendingRow * facesPerRow + i)];
        if (state == null) return;
        int to = i * LAYERS * 4;
        int normal = (pendingRow * facesPerRow + i) % 6;
        double cosine = VoxelTransport.DX[normal] * sun.x() + VoxelTransport.DY[normal] * sun.y() + VoxelTransport.DZ[normal] * sun.z();
        boolean live = liveBeam && state.sunlit && !state.colouredSun && cosine > 0;
        for (int c = 0; c < 3; c++) {
            float own = live ? Math.min(state.sources[c], (float) cosine * sun.power() * tint(sun, c)) : 0;
            float direct = state.light[c] - own;
            float first = sweep == 0 ? 0 : state.light[3 + c];
            float higher = sweep < 2 ? 0 : Math.max(0, state.light[shown(sweep) * 3 + c] - first);
            // Only matching shaded faces can interpolate their incident light.
            float total = direct + first + higher;
            pendingTexels[to + c] = Float.floatToFloat16(total);
            // The same light by where it came from: the beam and the sky, each for a source of strength
            // one, and lamps. A frame gives the first two the strength the Sun and the sky have now;
            // see lanternSourced in the shaders.
            int order = sweep < 2 || higher == 0 ? Math.min(sweep, 1) : shown(sweep);
            float beam = state.sources[c] - own + (order == 0 ? 0 : state.sources[order * 6 + c]);
            float sky = state.sources[3 + c] + (order == 0 ? 0 : state.sources[order * 6 + 3 + c]);
            pendingTexels[to + 4 + c] = Float.floatToFloat16(VoxelTransport.unit(beam, sun.power() * tint(sun, c)));
            pendingTexels[to + 8 + c] = Float.floatToFloat16(VoxelTransport.unit(sky, sun.skyPower() * skyTint(sun, c)));
            pendingTexels[to + 12 + c] = Float.floatToFloat16(Math.max(0, total - beam - sky));
            // A block that is not a cube shows its glow on its top alone, as it did when only that was solved:
            // on every side it hid the block's own texture.
            boolean side = !VoxelTransport.diffuse(state.material) && (pendingRow * facesPerRow + i) % 6 != 1;
            int light = side ? 0 : Byte.toUnsignedInt(state.emission);
            pendingTexels[to + 16 + c] = Float.floatToFloat16(((light & 15) / 15.0f) * VoxelTransport.emitterTint(light >> 4, c));
        }
        // Combined radiance alpha: zero for absent faces, [1, 2] for shaded faces, [3, 4] for beam-lit
        // faces and [5, 6] for faces the beam reached through coloured glass. Its coarse visibility is the
        // filter match key: a beam the glass coloured is not the beam on the faces around it.
        pendingTexels[to + 3] = Float.floatToFloat16((state.sunlit ? state.colouredSun ? 5 : 3 : 1) + state.skyClass);
        pendingTexels[to + 7] = Float.floatToFloat16(1);
        pendingTexels[to + 11] = state.sunDetail;
        // The low bit certifies a dry full-footprint inset top. The next five bits bound
        // every shaded sample, including the centre. A far lane protects the whole face.
        int inset = state.material == VoxelTransport.INSET_TOP && normal == 1 ? 1 : 0;
        pendingTexels[to + 19] = Float.floatToFloat16(inset | (liveBeam ? state.shadowReach << 1 : 0));
    }

    private static float tint(Sun sun, int channel) { return channel == 0 ? sun.red() : channel == 1 ? sun.green() : sun.blue(); }
    private static float skyTint(Sun sun, int channel) {
        return channel == 0 ? sun.skyRed() : channel == 1 ? sun.skyGreen() : sun.skyBlue();
    }

    public float[] incident(int x, int y, int z, int normal) {
        float[] result = new float[9];
        if (domain.face(x, y, z, normal) < 0) return result;
        var state = states[slot(x, y, z, normal)];
        // Never expose a prior generation's possibly blocked radiance.
        if (state == null || state.primaryVersion != epoch) return result;
        for (int c = 0; c < 3; c++) {
            result[c] = state.light[c];
            if (state.computedLevel >= 1) result[3 + c] = state.light[3 + c];
            if (state.computedLevel >= 2) result[6 + c] = Math.max(0, state.light[3 * shown(state.computedLevel) + c] - state.light[3 + c]);
        }
        return result;
    }

    long visibilityVersion(int x, int y, int z, int normal) {
        if (domain.face(x, y, z, normal) < 0) return -1;
        var state = states[slot(x, y, z, normal)];
        return state == null ? -1 : state.visibilityVersion;
    }

    /** Completed donor-link budget, for deterministic geometry witnesses. */
    int visibilitySamples(int x, int y, int z, int normal) {
        if (domain.face(x, y, z, normal) < 0) return 0;
        var state = states[slot(x, y, z, normal)];
        return state == null || state.visibilityVersion < 0 ? 0 : state.hits.length;
    }

    public int completedSweeps() { return sweep; }
    public long visibilityRebuilds() { return visibilityRebuilds; }
    public long visibilityRays() { return visibilityRays; }
    public long primaryRays() { return ray.casts - visibilityRays; }
    public long sunDetailRays() { return detailRays; }
    public long sunDetailCandidates() { return detailCandidates; }
    public long sunDetailCertified() { return detailCertified; }
    public int mixedSunFaces() { return mixedSunFaces; }
    public long gatheredFaces() { return gatheredFaces; }
    public long reusedBounceFaces() { return reusedBounceFaces; }

    /** Accounted cache storage, including sparse arrays and approximate object
     * headers with compressed references. Excludes transient returned bands. */
    public long bufferBytes() {
        long base = 16L + (long) faceCount * 4 + dependencies.bufferBytes() + sunFootprint.bufferBytes();
        if (rowOrder != null) base += 16L + (long) rowOrder.length * Integer.BYTES;
        base += (long) (activeRows.size() + activeFaces.size() + publishedRows.size() + finalRows.size() + primaryChanges.size()
            + previousChanges.size() + nextChanges.size()) / 8;
        for (var state : states) {
            if (state != null) base += state.bufferBytes();
        }
        return base;
    }
}
