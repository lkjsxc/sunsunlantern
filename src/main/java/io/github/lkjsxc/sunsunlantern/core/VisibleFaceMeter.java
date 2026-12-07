package io.github.lkjsxc.sunsunlantern.core;

import java.util.Arrays;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Band;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Scene;

/** A fixed-size render-thread cache of selected, actually uploaded final rows.
 * The view's voxel rays are a conservative geometry proxy, not a depth readback.
 * A newly selected row that was not retained during publication is unavailable. */
public final class VisibleFaceMeter {
    @FunctionalInterface
    public interface SurfaceColor {
        int rgb(int x, int y, int z, int material);
    }

    private static final int N = CameraExposure.MAX_SAMPLES;
    private static final float[] LINEAR = new float[256];
    static {
        for (int i = 0; i < 256; i++) LINEAR[i] = ToneMapping.srgbToLinear(i / 255f);
    }
    private final VoxelTransport.Ray ray = new VoxelTransport.Ray();
    private final int[] rows = new int[N], faces = new int[N], materials = new int[N];
    private final int[] oldRows = new int[N];
    private final Band[] bands = new Band[N], oldBands = new Band[N];
    private final SurfaceColor surfaceColor;
    private int count, oldCount;
    private long generation;
    private boolean coherent;

    public VisibleFaceMeter() {
        this((x, y, z, material) -> material);
    }

    public VisibleFaceMeter(SurfaceColor surfaceColor) {
        this.surfaceColor = surfaceColor;
    }

    public void revoke(long revision) {
        generation = revision;
        coherent = false;
        count = oldCount = 0;
        Arrays.fill(bands, null);
        Arrays.fill(oldBands, null);
    }

    public void beginSelection() {
        oldCount = count;
        System.arraycopy(rows, 0, oldRows, 0, count);
        System.arraycopy(bands, 0, oldBands, 0, count);
        Arrays.fill(bands, null);
        count = 0;
    }

    public void select(Scene scene, Domain domain, double x, double y, double z, double dx, double dy, double dz) {
        if (count == N) return;
        double length = Math.sqrt(dx*dx + dy*dy + dz*dz);
        if (!(length > 0) || !Double.isFinite(length)) return;
        dx /= length; dy /= length; dz /= length;
        // Fully weighted near coverage only; skip edge/transition pixels.
        int material = ray.cast(scene, x, y, z, dx, dy, dz, domain.size() * FarOptics.FULL_RADIUS, false);
        if (!VoxelTransport.diffuse(material)) return;
        int lx = ray.x - domain.x(), ly = ray.y - domain.y(), lz = ray.z - domain.z();
        int size = domain.size();
        if (lx < FarOptics.EDGE_BLOCKS || ly < FarOptics.EDGE_BLOCKS || lz < FarOptics.EDGE_BLOCKS
            || lx >= size-FarOptics.EDGE_BLOCKS || ly >= size-FarOptics.EDGE_BLOCKS || lz >= size-FarOptics.EDGE_BLOCKS) return;
        if (!VoxelTransport.exposed(scene, ray.x, ray.y, ray.z, ray.normal)) return;
        int row = ly * size + lz, face = 6 * lx + ray.normal;
        for (int i = 0; i < count; i++) if (rows[i] == row && faces[i] == face) return;
        rows[count] = row;
        faces[count] = face;
        materials[count] = surfaceColor.rgb(ray.x, ray.y, ray.z, material);
        for (int i = 0; i < oldCount; i++) {
            if (oldRows[i] == row && oldBands[i] != null) {
                bands[count] = oldBands[i];
                break;
            }
        }
        count++;
    }

    /** Preserve enough final-row evidence to meter the selected faces on a sparse edit. */
    public java.util.BitSet selectedRows() {
        var selected = new java.util.BitSet();
        for (int i = 0; i < count; i++) selected.set(rows[i]);
        return selected;
    }

    public void endSelection() {
        Arrays.fill(oldBands, null);
        oldCount = 0;
    }

    /** Call only after the GPU upload has been accepted. Bands are immutable after advance(). */
    public void accept(long revision, Band band, int size, int finalSweep) {
        if (revision != generation || band.sweep() != finalSweep) return;
        int row = band.y() * size + band.z();
        for (int i = 0; i < count; i++) if (rows[i] == row) bands[i] = band;
    }

    public void complete(long revision) {
        if (revision == generation) coherent = true;
    }

    public void meter(long revision, CameraExposure exposure) {
        if (!coherent || generation != revision) return;
        for (int i = 0; i < count; i++) {
            int material = materials[i];
            exposure.addPublishedFace(bands[i], faces[i], LINEAR[(material >>> 16) & 255],
                LINEAR[(material >>> 8) & 255], LINEAR[material & 255], bands[i] != null);
        }
    }
}
