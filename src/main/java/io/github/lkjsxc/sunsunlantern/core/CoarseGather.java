package io.github.lkjsxc.sunsunlantern.core;

import static io.github.lkjsxc.sunsunlantern.core.VoxelTransport.*;

import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Gather rays start at face centres. For a given quadrature, face and reach the same
 * voxel walk serves every patch. Share only the offsets. Each solve remembers which
 * cells of its own immutable scene it has already found to be air.
 */
final class CoarseGather {
    // A tile with one section of neighbours on either side, plus the longest gather
    // from its outer faces. A fixed stride lets each step carry its linear offset.
    private static final int STRIDE = (CoarseTileDirectory.SECTIONS + 2) * 16
        + 2 * (DiffuseField.Quality.FULL.transportReach() + 1);

    // Quality owns a fixed set of immutable arrays. Array identity distinguishes the sets.
    private record Key(double[][] directions, int normal, double reach) {}
    private record Paths(Key key, long[][] steps, boolean[] rising) {}
    private static final ConcurrentHashMap<Key, Paths> PATHS = new ConcurrentHashMap<>();
    private final IdentityHashMap<double[][], Paths[]> sets = new IdentityHashMap<>();
    private final double reach;
    private final int x0, y0, z0;
    private final byte[] air;
    private Paths selected;

    CoarseGather(CoarseField.Bounds bounds, CoarseFieldBuffers buffers, double reach) {
        this.reach = reach;
        int pad = (int) Math.ceil(reach) + 1;
        x0 = bounds.x() - pad;
        y0 = bounds.y() - pad;
        z0 = bounds.z() - pad;
        // A scratch slab would dominate the memory of a field smaller than one section.
        air = bounds.cells() >= 16 * 16 * 16 && fits(bounds.x(), bounds.width(), pad)
            && fits(bounds.y(), bounds.height(), pad) && fits(bounds.z(), bounds.depth(), pad)
            ? buffers.air(STRIDE * STRIDE * (bounds.height() + 2 * pad)) : null;
    }

    private static boolean fits(int start, int length, int pad) {
        return length <= STRIDE - 2 * pad && start >= Integer.MIN_VALUE + pad
            && start + length <= Integer.MAX_VALUE - pad;
    }

    void select(double[][] directions, int normal) {
        var group = sets.computeIfAbsent(directions, ignored -> new Paths[6]);
        if (group[normal] == null)
            group[normal] = PATHS.computeIfAbsent(new Key(directions, normal, reach), Probe::paths);
        selected = group[normal];
    }

    int cast(Scene scene, Ray ray, int x, int y, int z, int index) {
        long[] path = selected.steps[index];
        if (path == null || air == null || ray.dependencies != null) return walk(scene, ray, x, y, z, index);

        ray.crossedPartial = false;
        ray.keptRed = ray.keptGreen = ray.keptBlue = 1;
        int origin = (x - x0) + STRIDE * ((z - z0) + STRIDE * (y - y0));
        for (long step : path) {
            int at = origin + (int) (step >> 32);
            if (air[at] != 0) continue;
            int dx = (byte) step, dy = (byte) (step >> 8), dz = (byte) (step >> 16);
            int material = scene.cell(x + dx, y + dy, z + dz);
            if (material == AIR) {
                air[at] = 1;
                continue;
            }
            // These need exact entry/exit times, shape intersections or sky-edge evidence.
            if (material == UNKNOWN || shaped(material) || partial(material))
                return walk(scene, ray, x, y, z, index);

            ray.casts++;
            ray.fullCubeHit = diffuse(material);
            ray.x = x + dx;
            ray.y = y + dy;
            ray.z = z + dz;
            ray.normal = (int) step >>> 24;
            return ray.fullCubeHit && step != path[0] ? material : OCCLUDED;
        }
        ray.casts++;
        ray.fullCubeHit = false;
        int last = (int) path[path.length - 1];
        return selected.rising[index] && scene.openSky(x + (byte) last, y + (byte) (last >> 8),
            z + (byte) (last >> 16)) ? SKY : OCCLUDED;
    }

    private int walk(Scene scene, Ray ray, int x, int y, int z, int index) {
        int n = selected.key.normal;
        var d = selected.key.directions[index];
        return gather(scene, ray, point(x, DX[n]), point(y, DY[n]), point(z, DZ[n]), n, d[0], d[1], d[2], reach);
    }

    /** Record the transport DDA itself in empty space. Edge and corner contacts visit
     * side cells in addition to the next voxel, so those walks always use Ray.cast. */
    private static final class Probe implements Scene {
        private final Ray ray = new Ray();
        private final long[] steps = new long[64];
        private int count, px, py, pz, pad;
        private boolean stable, rising;

        static Paths paths(Key key) {
            long[][] paths = new long[key.directions.length][];
            boolean[] rising = new boolean[paths.length];
            var probe = new Probe();
            // Only the normal coordinate of point() can round. Its crossing times are
            // monotone in that offset. Require the same single-axis steps and endpoint
            // at both limits of the rounding error for any integer world coordinate.
            double error = Math.ulp(0x1p31);
            for (int i = 0; i < paths.length; i++) {
                var a = probe.trace(key, i, -error);
                var b = probe.trace(key, i, error);
                if (Arrays.equals(a, b)) paths[i] = a;
                rising[i] = probe.rising;
            }
            return new Paths(key, paths, rising);
        }

        private long[] trace(Key key, int index, double offset) {
            int n = key.normal;
            var d = key.directions[index];
            pad = (int) Math.ceil(key.reach) + 1;
            count = 0;
            px = py = pz = 0;
            stable = true;
            rising = gather(this, ray, point(0, DX[n]) + DX[n] * offset, point(0, DY[n]) + DY[n] * offset,
                point(0, DZ[n]) + DZ[n] * offset, n, d[0], d[1], d[2], key.reach) == SKY;
            return stable ? Arrays.copyOf(steps, count) : null;
        }

        @Override public int cell(int x, int y, int z) {
            if (Math.abs(x - px) + Math.abs(y - py) + Math.abs(z - pz) != 1 || count == steps.length
                || Math.abs(x) > pad || Math.abs(y) > pad || Math.abs(z) > pad) stable = false;
            if (stable) {
                int n = x != px ? (x > px ? 4 : 5) : y != py ? (y > py ? 0 : 1) : (z > pz ? 2 : 3);
                int offset = x + STRIDE * (z + STRIDE * y);
                // High word indexes the air array. The low four bytes give signed x,y,z and hit normal.
                steps[count++] = (long) offset << 32 | (x & 255) | (y & 255) << 8 | (z & 255) << 16 | n << 24;
            }
            px = x;
            py = y;
            pz = z;
            return AIR;
        }

        @Override public boolean openSky(int x, int y, int z) { return true; }
        @Override public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
    }
}
