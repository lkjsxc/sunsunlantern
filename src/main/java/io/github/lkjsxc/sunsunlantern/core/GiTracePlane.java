package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import java.nio.ByteBuffer;

/** The upward face of one world-space plane in the submitted radiance and validity textures. */
public final class GiTracePlane {
    public enum State { valid, revoked, pending, absent, outside }

    public record Sample(State state, float red, float green, float blue, float centerY, float meanY,
                         float bounce1Y, float bounce2Y, double coverage) {
        private static Sample empty(State state) {
            float value = state == State.revoked ? 0 : Float.NaN;
            return new Sample(state, value, value, value, value, value, value, value, state == State.revoked ? 1 : 0);
        }
    }

    private static final int FACE_WORDS = DiffuseField.LAYERS * 4;
    private final int size, worldY;
    private final byte[] validity;
    private final short[] faces;

    public GiTracePlane(int size, int worldY) {
        this.size = size;
        this.worldY = worldY;
        validity = new byte[size * size];
        faces = new short[size * size * FACE_WORDS];
    }

    public boolean includesRow(int atlasRow) {
        return atlasRow / size == Math.floorMod(worldY, size);
    }

    /** Only the ranges passed to the GPU upload callback may enter the mirror. */
    public void radiance(DiffuseField.Band band, int offset, int atlasX, int atlasRow, int width) {
        if (!includesRow(atlasRow)) return;
        for (int i = 0; i < width; i++) {
            int source = ((offset + i) * 6 + 1) * FACE_WORDS;
            int target = (atlasRow % size * size + atlasX + i) * FACE_WORDS;
            System.arraycopy(band.texels(), source, faces, target, FACE_WORDS);
        }
    }

    /** Copies the submitted R8 validity slice; absolute reads leave the upload buffer alone. */
    public void mask(ByteBuffer fullMask) {
        fullMask.get(Math.floorMod(worldY, size) * size * size, validity);
    }

    /** A previously copied R8 slice in atlas z, x order. */
    public void maskSlice(byte[] slice) {
        if (slice.length != validity.length) throw new IllegalArgumentException("Wrong validity slice size");
        System.arraycopy(slice, 0, validity, 0, validity.length);
    }

    private int slot(int x, int z) {
        return Math.floorMod(z, size) * size + Math.floorMod(x, size);
    }

    private float channel(int at) {
        return Float.float16ToFloat(faces[at]);
    }

    private float luminance(int at) {
        return luminance(channel(at), channel(at + 1), channel(at + 2));
    }

    private static float luminance(float r, float g, float b) {
        return 0.2126f * r + 0.7152f * g + 0.0722f * b;
    }

    private float neighbor(Domain domain, int x, int z, short visibility) {
        if (domain.face(x, worldY, z, 1) < 0) return -1;
        int slot = slot(x, z);
        int at = slot * FACE_WORDS;
        if (validity[slot] != (byte) 255 || faces[at + 3] != visibility) return -1;
        float y = luminance(at);
        return y > 0 ? y : -1;
    }

    // The shader's bilinear interpolant has a constant set of eligible neighbors in each
    // quadrant, so its area mean equals the value at the quadrant midpoint.
    private float quadrant(Domain domain, int x, int z, int dx, int dz, short visibility, float center) {
        float u = neighbor(domain, x + dx, z, visibility);
        float v = neighbor(domain, x, z + dz, visibility);
        float left = v < 0 ? center : center + 0.25f * (v - center);
        if (u < 0) return left;
        float right = u;
        if (v >= 0) {
            float diagonal = neighbor(domain, x + dx, z + dz, visibility);
            if (diagonal >= 0) right += 0.25f * (diagonal - right);
        }
        return left + 0.25f * (right - left);
    }

    public Sample sample(Domain domain, int x, int z, double cameraX, double cameraY, double cameraZ) {
        if (domain == null) return Sample.empty(State.pending);
        if (domain.face(x, worldY, z, 1) < 0) return Sample.empty(State.outside);
        int slot = slot(x, z);
        if (validity[slot] == 0) return Sample.empty(State.pending);
        if (validity[slot] != (byte) 255) return Sample.empty(State.revoked);
        int at = slot * FACE_WORDS;
        float visibility = channel(at + 3);
        if (visibility < 1) return Sample.empty(State.absent);

        float r = channel(at), g = channel(at + 1), b = channel(at + 2);
        float center = luminance(r, g, b);
        float mean = center;
        if (visibility < 3 && center != 0) {
            mean = 0;
            for (int dx = -1; dx <= 1; dx += 2) {
                for (int dz = -1; dz <= 1; dz += 2) {
                    mean += 0.25f * quadrant(domain, x, z, dx, dz, faces[at + 3], center);
                }
            }
        }
        double lx = x + 0.5 - domain.x(), ly = worldY + 1.0 - domain.y(), lz = z + 0.5 - domain.z();
        double edge = Math.min(Math.min(lx, size - lx), Math.min(Math.min(ly, size - ly), Math.min(lz, size - lz)));
        double radius = Math.max(Math.max(Math.abs(x + 0.5 - cameraX), Math.abs(worldY + 1.0 - cameraY)),
            Math.abs(z + 0.5 - cameraZ));
        return new Sample(State.valid, r, g, b, center, mean, luminance(at + 8), luminance(at + 12),
            FarOptics.coverage(size, edge, radius));
    }
}
