package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.nio.ByteBuffer;
import java.nio.ShortBuffer;
import java.util.Arrays;
import java.util.Objects;

/** The upward face of one world-space plane in the submitted radiance and validity textures. */
public final class GiTracePlane {
    public enum State { valid, revoked, pending, absent, outside }

    /** Center/mean are the presented GI contribution before the existing camera and domain taper. */
    public record Sample(State state, float red, float green, float blue, float centerY, float meanY,
                         float bounce1Y, float bounce2Y, double coverage, float targetCenterY, float targetMeanY,
                         float localCenterY, float localMeanY, float transitionCoverage, float transitionWeight,
                         float displayedTargetIndirectY) {
        private static Sample empty(State state) {
            float value = state == State.revoked ? 0 : Float.NaN;
            return new Sample(state, value, value, value, value, value, value, value, state == State.revoked ? 1 : 0,
                value, value, value, value, 0, 0, value);
        }
    }

    private record DetailArea(int x, int z, SunDetail.Area area) {}

    private record Neighbor(float y, float weight) {
        static final Neighbor NONE = new Neighbor(0, 0);
    }

    private static final int HISTORY = 4 * DiffuseField.LAYERS;
    private static final int FACE_WORDS = GiDisplayHistory.LAYERS * 4;
    private final float[] sunTags = new float[GiDisplayHistory.SUN_GROUPS], sunWeights = sunTags.clone();
    private final int size, worldY;
    private FarOptics.CollarFrame collar;

    /** The exact immutable collar snapshot uploaded for this draw. */
    public void collar(FarOptics.CollarFrame frame) { collar = frame; }
    private final Sun[] detailSuns = new Sun[SunDetail.KEYS];
    private final SunDetail.Region[] detailRegions = new SunDetail.Region[SunDetail.KEYS];
    private final DetailArea[][] detailAreas;

    public void detailSuns(Sun[] suns) { System.arraycopy(suns, 0, detailSuns, 0, detailSuns.length); }
    public void detailRegions(SunDetail.Region[] regions) {
        for (int key = 0; key < detailRegions.length; key++) {
            if (!Objects.equals(detailRegions[key], regions[key])) Arrays.fill(detailAreas[key], null);
            detailRegions[key] = regions[key];
        }
    }

    public void sunRelease(float[] tags, float[] weights) {
        System.arraycopy(tags, 0, sunTags, 0, sunTags.length);
        System.arraycopy(weights, 0, sunWeights, 0, sunWeights.length);
    }

    private float weight(int at, int code, float phase) {
        if (code == 2) {
            float tag = channel(at + HISTORY + 3);
            if (tag < 0 || tag > 1) for (int g = 0; g < sunTags.length; g++) {
                if (tag == sunTags[g]) return sunWeights[g];
            }
        }
        return GiDisplayHistory.weight(code, phase);
    }
    private final byte[] validity;
    private final short[] faces;

    public GiTracePlane(int size, int worldY) {
        this.size = size;
        this.worldY = worldY;
        validity = new byte[size * size];
        faces = new short[size * size * FACE_WORDS];
        detailAreas = new DetailArea[SunDetail.KEYS][size * size];
    }

    public boolean includesRow(int atlasRow) {
        return atlasRow / size == Math.floorMod(worldY, size);
    }

    /** Take just the upward faces from the real staging span before that buffer is reused. */
    public short[] capture(ShortBuffer packed, int atlasRow, int width) {
        if (!includesRow(atlasRow)) return null;
        short[] upward = new short[width * FACE_WORDS];
        for (int i = 0; i < width; i++) {
            int source = packed.position() + (6 * i + 1) * FACE_WORDS;
            packed.get(source, upward, i * FACE_WORDS, FACE_WORDS);
        }
        return upward;
    }

    public void radiance(short[] upward, int atlasX, int atlasRow) {
        int offset = (atlasRow % size * size + atlasX) * FACE_WORDS;
        System.arraycopy(upward, 0, faces, offset, upward.length);
    }

    /** Two-texel retirement patch, submitted before replacing a retained Sun uniform. */
    public void detailPatch(int face, short[] layers) {
        if (face % 6 != 1) return;
        int slot = face / 6, row = slot / size;
        if (includesRow(row)) System.arraycopy(layers, 0, faces, (row % size * size + slot % size) * FACE_WORDS + 8, 8);
    }

    public int detailWord(int x, int z, boolean previous) {
        return (int) channel(slot(x, z) * FACE_WORDS + (previous ? 15 : 11));
    }

    /** Diagnostic face-average lookup weight; it does not scale the binary correction. */
    public float detailFade(int x, int z, boolean previous) {
        int word = detailWord(x, z, previous);
        return word == 0 ? 0 : SunDetail.fadeMean(SunDetail.region(word, detailRegions[SunDetail.key(word)]), x, worldY, z, 1);
    }

    public float detailMeanDifference(int x, int z, boolean previous) {
        int word = detailWord(x, z, previous);
        return detailDifference(word, x, z);
    }

    private float detailDifference(int word, int x, int z) {
        if (word == 0) return 0;
        int key = SunDetail.key(word), slot = slot(x, z);
        if (SunDetail.unbounded(word)) return SunDetail.area(null, x, worldY, z, 1).difference(word);
        var cached = detailAreas[key][slot];
        if (cached == null || cached.x() != x || cached.z() != z) {
            cached = new DetailArea(x, z, SunDetail.area(detailRegions[key], x, worldY, z, 1));
            detailAreas[key][slot] = cached;
        }
        return cached.area().difference(word);
    }

    private float detailMean(int at, int center, int x, int z) {
        int word = (int) channel(at);
        if (word == 0) return 0;
        Sun source = detailSuns[SunDetail.key(word)];
        float r = SunDetail.beam(source, 1, 0), g = SunDetail.beam(source, 1, 1), b = SunDetail.beam(source, 1, 2);
        if (SunDetail.center(word) != 0) {
            // Lit-center faces are unfiltered. A snapped mask on reconstructed RGB
            // may request more beam than remains; floor each dark subcell per channel.
            r = Math.min(r, channel(center));
            g = Math.min(g, channel(center + 1));
            b = Math.min(b, channel(center + 2));
        }
        return detailDifference(word, x, z) * luminance(r, g, b);
    }

    public void mask(ByteBuffer fullMask) {
        fullMask.get(Math.floorMod(worldY, size) * size * size, validity);
    }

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

    private float priorCoverage(int at) {
        float encoded = channel(at + HISTORY + 3);
        return encoded < 0 || encoded > 1 ? 1 : encoded;
    }

    private float luminance(int at) {
        return luminance(channel(at), channel(at + 1), channel(at + 2));
    }

    private static float luminance(float r, float g, float b) {
        return 0.2126f * r + 0.7152f * g + 0.0722f * b;
    }

    private static float mix(float a, float b, float w) {
        return a + w * (b - a);
    }

    /** The shader's lanternGiMatches: faces in the beam share fully, shaded faces by how alike their sky classes are. */
    private static float matches(short candidate, short owner) {
        float c = Float.float16ToFloat(candidate), o = Float.float16ToFloat(owner);
        if (c < 1 || (c >= 3) != (o >= 3)) return 0;
        if (c >= 5 || o >= 5) return 0;
        if (o >= 3) return 1;
        float t = Math.clamp((Math.abs(c - o) - 1 / 12f) / (0.25f - 1 / 12f), 0f, 1f);
        return 1 - t * t * (3 - 2 * t);
    }

    private Neighbor neighbor(Domain domain, int x, int z, short visibility, float phase, boolean target) {
        if (domain.face(x, worldY, z, 1) < 0) return Neighbor.NONE;
        int slot = slot(x, z);
        int at = slot * FACE_WORDS;
        int code = Byte.toUnsignedInt(validity[slot]);
        if (code < 2) return Neighbor.NONE;
        float targetY = luminance(at);
        float acceptsTarget = matches(faces[at + 3], visibility);
        if (target) return acceptsTarget > 0 ? new Neighbor(targetY, acceptsTarget) : Neighbor.NONE;

        float w = weight(at, code, phase);
        float priorY = luminance(at + HISTORY);
        float a = matches(faces[at + 7], visibility) * (1 - w) * priorCoverage(at);
        float b = acceptsTarget * w;
        float eligible = a + b;
        return eligible > 0 ? new Neighbor((a * priorY + b * targetY) / eligible, eligible) : Neighbor.NONE;
    }

    // Neighbor eligibility is constant within each quadrant. The bilinear area's
    // mean equals the four midpoint values, including fractional neighbor weights.
    private float mean(Domain domain, int x, int z, short visibility, float center, float phase, boolean target) {
        float total = 0;
        for (int dx = -1; dx <= 1; dx += 2) {
            for (int dz = -1; dz <= 1; dz += 2) {
                var u = neighbor(domain, x + dx, z, visibility, phase, target);
                var v = neighbor(domain, x, z + dz, visibility, phase, target);
                float left = mix(center, v.y, 0.25f * v.weight);
                float right = u.y;
                if (u.weight * v.weight > 0) {
                    var diagonal = neighbor(domain, x + dx, z + dz, visibility, phase, target);
                    right = mix(right, diagonal.y, 0.25f * v.weight * diagonal.weight);
                }
                total += 0.25f * mix(left, right, 0.25f * u.weight);
            }
        }
        return total;
    }

    public Sample sample(Domain domain, int x, int z, double cameraX, double cameraY, double cameraZ, float phase) {
        if (domain == null) return Sample.empty(State.pending);
        if (domain.face(x, worldY, z, 1) < 0) return Sample.empty(State.outside);
        int slot = slot(x, z);
        int valid = Byte.toUnsignedInt(validity[slot]);
        if (valid == 0) return Sample.empty(State.pending);
        if (valid == 1) return Sample.empty(State.revoked);
        int at = slot * FACE_WORDS;
        if (channel(at + 3) < 1) return Sample.empty(State.absent);

        float w = weight(at, valid, phase);
        float oldWeight = (1 - w) * priorCoverage(at);
        float k = oldWeight + w;
        float normalization = Math.max(0.000001f, k);
        float oldLight = channel(at + 7) > 0 ? oldWeight : 0;
        float r = (oldLight * channel(at + HISTORY) + w * channel(at)) / normalization;
        float g = (oldLight * channel(at + HISTORY + 1) + w * channel(at + 1)) / normalization;
        float b = (oldLight * channel(at + HISTORY + 2) + w * channel(at + 2)) / normalization;
        float local = luminance(r, g, b);
        float target = luminance(at), prior = luminance(at + HISTORY);
        float targetMean = mean(domain, x, z, faces[at + 3], target, phase, true);
        float localMean;
        if (w < 1 && faces[at + 3] != faces[at + 7]) {
            float before = oldLight > 0 ? mean(domain, x, z, faces[at + 7], prior, phase, false) : 0;
            float after = mean(domain, x, z, faces[at + 3], target, phase, false);
            localMean = (oldLight * before + w * after) / normalization;
        } else {
            localMean = mean(domain, x, z, faces[at + 3], local, phase, false);
        }
        // The center sample and both bounce layers remain exactly the transport values.
        // Binary lookup areas are exact inside the cube and midpoint quadrature in its band.
        float afterDetail = detailMean(at + 11, at, x, z);
        targetMean += afterDetail;
        localMean += (oldLight * detailMean(at + 15, at + HISTORY, x, z) + w * afterDetail) / normalization;
        float bounce1 = luminance(at + 8), bounce2 = luminance(at + 12);
        double lx = x + 0.5 - domain.x(), ly = worldY + 1.0 - domain.y(), lz = z + 0.5 - domain.z();
        double edge = Math.min(Math.min(lx, size - lx), Math.min(Math.min(ly, size - ly), Math.min(lz, size - lz)));
        double radius = Math.max(Math.max(Math.abs(x + 0.5 - cameraX), Math.abs(worldY + 1.0 - cameraY)),
            Math.abs(z + 0.5 - cameraZ));
        double spatialCoverage = collar == null ? FarOptics.coverage(size, edge, radius)
            : collar.coverage(x + 0.5, worldY + 1.0, z + 0.5) * FarOptics.cameraCoverage(size, radius);
        return new Sample(State.valid, k * r, k * g, k * b, k * local, k * localMean, bounce1, bounce2,
            k * spatialCoverage, target, targetMean, local, localMean, k, w,
            (float) (spatialCoverage * w * (bounce1 + bounce2)));
    }
}
