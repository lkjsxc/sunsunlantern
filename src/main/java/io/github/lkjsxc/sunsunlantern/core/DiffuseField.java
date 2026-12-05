package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Ray;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Scene;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.util.ArrayList;
import java.util.List;

/** Worker-owned face cache. Each sweep gathers from a complete preceding sweep, so
 * propagation speed is independent of traversal order and camera orientation. */
public final class DiffuseField {
    public static final int LAYERS = 5;
    private static final int SAMPLES = 24;
    private static final int SWEEPS = 6;
    private static final double[][] HEMISPHERE = new double[SAMPLES][3];

    static {
        for (int i = 0; i < SAMPLES; i++) {
            double r2 = (i + 0.5) / SAMPLES;
            double phi = 2.399963229728653 * i;
            HEMISPHERE[i] = new double[] {Math.sqrt(r2) * Math.cos(phi), Math.sqrt(r2) * Math.sin(phi), Math.sqrt(1 - r2)};
        }
    }

    private Scene scene;
    private final Domain domain;
    private Sun sun;
    private final Ray ray = new Ray();
    private final float[] direct;
    private final float[] first;
    private float[] previous;
    private float[] next;
    private final int[][] links;
    private final int[] material;
    private final float[] sky;
    private final byte[] emission;
    private final int facesPerRow;
    private final int faceCount;
    private boolean reuseVisibility;
    private int sweep;
    private int face;

    public record Band(int y, int z, int sweep, short[] texels) {}

    public DiffuseField(Scene scene, Domain domain, Sun sun) {
        this.scene = scene;
        this.domain = domain;
        this.sun = sun;
        facesPerRow = domain.size() * 6;
        faceCount = facesPerRow * domain.size() * domain.size();
        direct = new float[faceCount * 3];
        first = new float[faceCount * 3];
        previous = new float[faceCount * 3];
        next = new float[faceCount * 3];
        links = new int[faceCount][];
        material = new int[faceCount];
        sky = new float[faceCount];
        emission = new byte[faceCount];
    }

    /** Restart from primary lighting. A lamp or sun change keeps the geometry links. */
    public void restart(Scene scene, Sun sun, boolean sameGeometry) {
        this.scene = scene;
        this.sun = sun;
        reuseVisibility = sameGeometry && sweep > 0;
        sweep = 0;
        face = 0;
    }

    public boolean complete() {
        return sweep > SWEEPS;
    }

    /** Bound wall-clock work between faces and publish at most eight short texture rows per call. */
    public List<Band> advance(long budgetNs) {
        long end = System.nanoTime() + budgetNs;
        List<Band> bands = new ArrayList<>(8);
        while (!complete() && bands.size() < 8) {
            int index = face++;
            if (sweep == 0) {
                initialize(index);
            } else if (material[index] != 0) {
                gather(index);
            }
            if (face % facesPerRow == 0) {
                int row = index / facesPerRow;
                if (rowHasSurface(row)) {
                    bands.add(encode(row));
                }
            }
            if (face == faceCount) {
                face = 0;
                sweep++;
                if (sweep > 1) {
                    var old = previous;
                    previous = next;
                    next = old;
                }
                break;
            }
            if (System.nanoTime() >= end) break;
        }
        return bands;
    }

    private boolean rowHasSurface(int row) {
        int start = row * facesPerRow;
        for (int index = start; index < start + facesPerRow; index++) {
            if (material[index] != 0) return true;
        }
        return false;
    }

    private void initialize(int index) {
        int size = domain.size();
        int block = index / 6, normal = index % 6;
        int x = domain.x() + block % size;
        int y = domain.y() + block / (size * size);
        int z = domain.z() + block / size % size;
        if (!reuseVisibility) {
            int surface = scene.cell(x, y, z);
            material[index] = VoxelTransport.diffuse(surface) && VoxelTransport.exposed(scene, x, y, z, normal)
                ? surface : 0;
        }
        int rgb = index * 3;
        for (int c = rgb; c < rgb + 3; c++) {
            direct[c] = 0;
            first[c] = 0;
            previous[c] = 0;
            next[c] = 0;
        }
        if (material[index] == 0) {
            links[index] = null;
            return;
        }

        double px = VoxelTransport.point(x, VoxelTransport.DX[normal]);
        double py = VoxelTransport.point(y, VoxelTransport.DY[normal]);
        double pz = VoxelTransport.point(z, VoxelTransport.DZ[normal]);
        if (!reuseVisibility) {
            traceLinks(index, normal, px, py, pz);
        }
        VoxelTransport.direct(scene, sun, ray, px, py, pz, normal, sky[index], direct, rgb);
        emission[index] = (byte) scene.emission(x, y, z);
    }

    private void traceLinks(int index, int normal, double px, double py, double pz) {
        int[] receivers = links[index];
        if (receivers == null) receivers = new int[SAMPLES];
        int open = 0;
        for (int i = 0; i < SAMPLES; i++) {
            var sample = HEMISPHERE[i];
            int result = VoxelTransport.gather(scene, ray, px, py, pz, normal, sample[0], sample[1], sample[2]);
            if (result == VoxelTransport.SKY) open++;
            receivers[i] = VoxelTransport.diffuse(result)
                ? domain.face(ray.x, ray.y, ray.z, ray.normal) : VoxelTransport.OCCLUDED;
        }
        links[index] = receivers;
        sky[index] = (float) open / SAMPLES;
    }

    private void gather(int index) {
        float red = 0, green = 0, blue = 0;
        for (int hit : links[index]) {
            if (hit < 0) continue;
            int from = 3 * hit;
            int surface = material[hit];
            red += VoxelTransport.albedo(surface, 0) * (direct[from] + previous[from]);
            green += VoxelTransport.albedo(surface, 1) * (direct[from + 1] + previous[from + 1]);
            blue += VoxelTransport.albedo(surface, 2) * (direct[from + 2] + previous[from + 2]);
        }
        int to = 3 * index;
        next[to] = red / SAMPLES;
        next[to + 1] = green / SAMPLES;
        next[to + 2] = blue / SAMPLES;
        if (sweep == 1) {
            System.arraycopy(next, to, first, to, 3);
        }
    }

    private Band encode(int row) {
        short[] data = new short[facesPerRow * LAYERS * 4];
        int start = row * facesPerRow;
        for (int i = 0; i < facesPerRow; i++) {
            int index = start + i;
            if (material[index] == 0) continue;
            int rgb = index * 3;
            int to = i * LAYERS * 4;
            for (int c = 0; c < 3; c++) {
                data[to + c] = Float.floatToFloat16(direct[rgb + c] * VoxelTransport.albedo(material[index], c));
                data[to + 4 + c] = Float.floatToFloat16(direct[rgb + c]);
                data[to + 8 + c] = Float.floatToFloat16(first[rgb + c]);
                data[to + 12 + c] = sweep < 2 ? 0 : Float.floatToFloat16(Math.max(0, next[rgb + c] - first[rgb + c]));
                int light = Byte.toUnsignedInt(emission[index]);
                data[to + 16 + c] = Float.floatToFloat16(((light & 15) / 15.0f) * VoxelTransport.emitterTint(light >> 4, c));
            }
            data[to + 3] = Float.floatToFloat16(sky[index]);
            data[to + 7] = Float.floatToFloat16(1);
        }
        return new Band(row / domain.size(), row % domain.size(), sweep, data);
    }

    public float[] incident(int x, int y, int z, int normal) {
        int index = domain.face(x, y, z, normal);
        if (index < 0) return new float[9];
        int rgb = 3 * index;
        float[] result = new float[9];
        for (int c = 0; c < 3; c++) {
            result[c] = direct[rgb + c];
            result[3 + c] = first[rgb + c];
            result[6 + c] = Math.max(0, previous[rgb + c] - first[rgb + c]);
        }
        return result;
    }

    public int completedSweeps() {
        return sweep;
    }

    public long bufferBytes() {
        long base = (long) faceCount * (14 * Float.BYTES + Integer.BYTES + Byte.BYTES);
        for (var receiver : links) {
            if (receiver != null) base += 16 + SAMPLES * Integer.BYTES;
        }
        return base;
    }
}
