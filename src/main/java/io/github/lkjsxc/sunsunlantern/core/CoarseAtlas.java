package io.github.lkjsxc.sunsunlantern.core;

import java.nio.ByteBuffer;
import java.util.Iterator;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Immutable sparse world-face atlas. Exact addresses keep thin-wall sides separate. */
public final class CoarseAtlas {
    public static final int WIDTH = 512, LAYERS = 5, MAX_PROBES = 32;
    public static final int ROW_BYTES = WIDTH * (16 + LAYERS * 8);
    // Matches coarse_diffuse.glsl. An empty slot still has a zero fourth component.
    private static final int FACE_MASK = 7, EMISSIVE = 8, DETAIL_SHIFT = 4;
    /** @param sunDetail the Sun on a 3 by 3 grid across the face (SunDetail's mask), or zero for one value */
    public record Face(int x, int y, int z, int normal, float[] primary,
                       float[] first, float[] higher, float sky, boolean sunlit,
                       int emission, boolean inset, float[] celestial, int sunDetail,
                       float[] beamLight, float[] skyLight, boolean colouredSun) {
        public Face(int x, int y, int z, int normal, float[] primary, float[] first, float[] higher,
                    float sky, boolean sunlit, int emission, boolean inset, float[] celestial, int sunDetail,
                    float[] beamLight, float[] skyLight) {
            this(x, y, z, normal, primary, first, higher, sky, sunlit, emission, inset, celestial, sunDetail,
                beamLight, skyLight, false);
        }
        /** With no sources told apart: everything that is not a lamp's counts as light from a sky of strength one. */
        public Face(int x, int y, int z, int normal, float[] primary, float[] first, float[] higher,
                    float sky, boolean sunlit, int emission, boolean inset, float[] celestial, int sunDetail) {
            this(x, y, z, normal, primary, first, higher, sky, sunlit, emission, inset, celestial, sunDetail,
                new float[3], celestial);
        }
        public Face(int x, int y, int z, int normal, float[] primary, float[] first, float[] higher,
                    float sky, boolean sunlit, int emission, boolean inset, float[] celestial) {
            this(x, y, z, normal, primary, first, higher, sky, sunlit, emission, inset, celestial, 0);
        }
        public Face(int x, int y, int z, int normal, float[] primary, float[] first, float[] higher,
                    float sky, boolean sunlit, int emission, boolean inset) {
            this(x, y, z, normal, primary, first, higher, sky, sunlit, emission, inset, new float[3]);
        }
    }
    private final int[][] keys;
    private final short[][] light;
    private final int mask, faces, probes;
    private final float celestialPeak, lightPeak;
    private final int darkFaces, dimFaces;

    public CoarseAtlas(List<Face> entries) { this(finish(new Builder(entries))); }
    private CoarseAtlas(CoarseAtlas source) {
        keys = source.keys; light = source.light; mask = source.mask;
        faces = source.faces; probes = source.probes; celestialPeak = source.celestialPeak; lightPeak = source.lightPeak; darkFaces = source.darkFaces; dimFaces = source.dimFaces;
    }
    private CoarseAtlas(Builder source) {
        keys = source.keys; light = source.light; mask = source.capacity - 1;
        faces = source.faces; probes = source.maximum; celestialPeak = source.celestialPeak; lightPeak = source.lightPeak; darkFaces = source.darkFaces; dimFaces = source.dimFaces;
    }
    private static CoarseAtlas finish(Builder builder) {
        while (!builder.complete()) builder.advance(Long.MAX_VALUE);
        return builder.result();
    }

    /** Allocates one row or encodes one face between deadline checks; rehashing
     * also yields, so completion encoding cannot monopolize the near worker. */
    public static final class Builder {
        private final Supplier<Iterator<Face>> source;
        private final int faces;
        private int[][] keys;
        private short[][] light;
        private int capacity, row, maximum;
        private float celestialPeak, lightPeak;
        private int darkFaces, dimFaces;
        private Iterator<Face> iterator;
        private CoarseAtlas result;
        public Builder(List<Face> entries) { this(entries.size(), entries::iterator); }
        private Builder(int faces, Supplier<Iterator<Face>> source) {
            this.source = source; this.faces = faces;
            int capacity = WIDTH;
            while (capacity < (long) faces * 2) capacity = Math.multiplyExact(capacity, 2);
            reset(capacity);
        }
        public Builder(CoarseField.Snapshot snapshot, VoxelTransport.Scene scene, int faces) {
            this(faces, () -> faces(snapshot, scene, null));
        }
        /** Only the faces inside {@code only}: a tile solves a collar that it does not publish. */
        public Builder(CoarseField.Snapshot snapshot, VoxelTransport.Scene scene, CoarseField.Bounds only) {
            this(count(snapshot, only), () -> faces(snapshot, scene, only));
        }
        private static int count(CoarseField.Snapshot snapshot, CoarseField.Bounds only) {
            int count = 0;
            for (var sample : snapshot.samples()) for (var m : sample.members())
                if (only.contains(m.x(), m.y(), m.z())) count++;
            return count;
        }
        private static Iterator<Face> faces(CoarseField.Snapshot snapshot, VoxelTransport.Scene scene,
                                            CoarseField.Bounds only) {
            return new Iterator<>() {
                private final Iterator<CoarseField.Sample> samples = snapshot.samples().iterator();
                private Iterator<CoarseField.Member> members = List.<CoarseField.Member>of().iterator();
                private CoarseField.Sample sample;
                private CoarseField.Member member;
                private float[] first, higher;
                @Override public boolean hasNext() {
                    while (member == null) {
                        if (members.hasNext()) {
                            var m = members.next();
                            if (only == null || only.contains(m.x(), m.y(), m.z())) member = m;
                        } else if (samples.hasNext()) {
                            sample = samples.next(); members = sample.members().iterator();
                            first = rgb(sample.firstBounce()); higher = rgb(sample.higherBounce());
                        } else return false;
                    }
                    return true;
                }
                @Override public Face next() {
                    if (!hasNext()) throw new java.util.NoSuchElementException();
                    var m = member;
                    member = null;
                    int material = scene.cell(m.x(), m.y(), m.z());
                    // A block that is not a cube shows its glow on its top alone; see DiffuseField.encodeFace.
                    boolean side = !VoxelTransport.diffuse(material) && m.normal() != 1;
                    // The beam's light and the sky's, each as a source of strength one would give it.
                    var sun = snapshot.sun();
                    float[] celestial = celestial(m.celestialPrimary(), sample.celestialFirst(), sample.celestialHigher());
                    float[] beam = celestial(m.solarPrimary(), sample.solarFirst(), sample.solarHigher());
                    float[] sky = new float[3];
                    for (int c = 0; c < 3; c++) {
                        float solar = Math.min(beam[c], celestial[c]);
                        beam[c] = VoxelTransport.unit(solar, sun.power() * (c == 0 ? sun.red() : c == 1 ? sun.green() : sun.blue()));
                        sky[c] = VoxelTransport.unit(celestial[c] - solar,
                            sun.skyPower() * (c == 0 ? sun.skyRed() : c == 1 ? sun.skyGreen() : sun.skyBlue()));
                    }
                    return new Face(m.x(), m.y(), m.z(), m.normal(), rgb(m.primary()), first, higher,
                        m.skyClass(), m.sunlit(), side ? 0 : m.emission(),
                        m.normal() == 1 && material == VoxelTransport.INSET_TOP,
                        celestial, m.sunDetail(), beam, sky, m.sunlit() && VoxelTransport.colouredBeam(
                            m.solarPrimary().r(), m.solarPrimary().g(), m.solarPrimary().b(), sun));
                }
            };
        }
        private static float[] rgb(VoxelTransport.Spectrum c) { return new float[]{c.r(), c.g(), c.b()}; }
        private static float[] celestial(VoxelTransport.Spectrum primary, VoxelTransport.Spectrum first,
                                         VoxelTransport.Spectrum higher) {
            return new float[]{primary.r() + first.r() + higher.r(), primary.g() + first.g() + higher.g(),
                primary.b() + first.b() + higher.b()};
        }
        private void reset(int capacity) {
            this.capacity = capacity; row = maximum = 0; celestialPeak = lightPeak = 0; darkFaces = dimFaces = 0;
            keys = new int[capacity / WIDTH][]; light = new short[capacity / WIDTH][];
            iterator = source.get();
        }
        public void advance(long budgetNs) { advance(budgetNs, System::nanoTime); }
        void advance(long budgetNs, LongSupplier clock) {
            if (budgetNs < 0) throw new IllegalArgumentException("negative atlas budget");
            long start = clock.getAsLong();
            while (result == null) {
                if (row < keys.length) {
                    keys[row] = new int[WIDTH * 4]; light[row] = new short[WIDTH * LAYERS * 4]; row++;
                } else if (iterator.hasNext()) {
                    Face face = iterator.next();
                    if (face.normal < 0 || face.normal >= 6) throw new IllegalArgumentException("face normal");
                    int slot = hash(face.x, face.y, face.z, face.normal) & (capacity - 1), probes = 1;
                    while (key(slot, 3) != 0) {
                        if (key(slot, 0) == face.x && key(slot, 1) == face.y && key(slot, 2) == face.z
                            && (key(slot, 3) & FACE_MASK) == face.normal + 1)
                            throw new IllegalArgumentException("duplicate world face");
                        if (++probes > MAX_PROBES) break;
                        slot = (slot + 1) & (capacity - 1);
                    }
                    if (probes > MAX_PROBES) reset(Math.multiplyExact(capacity, 2));
                    else { encode(slot, face); maximum = Math.max(maximum, probes); }
                } else result = new CoarseAtlas(this);
                if (clock.getAsLong() - start >= budgetNs) return;
            }
        }
        private int key(int slot, int channel) { return keys[slot / WIDTH][slot % WIDTH * 4 + channel]; }
        private void encode(int slot, Face face) {
            int[] key = keys[slot / WIDTH]; int at = slot % WIDTH * 4;
            key[at] = face.x; key[at + 1] = face.y; key[at + 2] = face.z; key[at + 3] = face.normal + 1;
            if ((face.emission & 15) != 0) key[at + 3] |= EMISSIVE;
            if ((face.sunDetail & ~SunDetail.MASK) != 0) throw new IllegalArgumentException("sun detail");
            key[at + 3] |= face.sunDetail << DETAIL_SHIFT;
            short[] values = light[slot / WIDTH]; int to = slot % WIDTH * LAYERS * 4;
            float most = face.emission & 15;
            for (int c = 0; c < 3; c++) {
                float direct = face.primary[c], first = face.first[c], higher = face.higher[c];
                float total = direct + first + higher;
                most = Math.max(most, total);
                values[to + c] = Float.floatToFloat16(total);
                // The same light by its source: the Sun's beam, the sky, lamps. See DiffuseField.encodeFace.
                values[to + 4 + c] = Float.floatToFloat16(face.beamLight[c]);
                values[to + 8 + c] = Float.floatToFloat16(face.skyLight[c]);
                celestialPeak = Math.max(celestialPeak, Math.max(face.beamLight[c], face.skyLight[c]));
                lightPeak = Math.max(lightPeak, Math.max(total, face.emission & 15));
                values[to + 12 + c] = Float.floatToFloat16(Math.max(0, total - face.celestial[c]));
                values[to + 16 + c] = Float.floatToFloat16((face.emission & 15) / 15.0f
                    * VoxelTransport.emitterTint(face.emission >>> 4, c));
            }
            if (most == 0) darkFaces++;
            if (most < 5e-4f) dimFaces++;
            // As in DiffuseField.encodeFace: [5, 6] for a face the beam reached through coloured glass.
            values[to + 3] = Float.floatToFloat16((face.sunlit ? face.colouredSun ? 5 : 3 : 1) + face.sky);
            // The three diagnostic alpha channels hold the source-independent sum.
            for (int c = 0; c < 3; c++) values[to + 7 + 4 * c] = Float.floatToFloat16(face.celestial[c]);
            if (face.inset) values[to + 19] = Float.floatToFloat16(1);
        }
        public boolean complete() { return result != null; }
        public CoarseAtlas result() {
            if (result == null) throw new IllegalStateException("atlas still encoding");
            return result;
        }
    }

    /** Must match the shader's unsigned wrap and logical shift. */
    public static int hash(int x, int y, int z, int normal) {
        int h = x * 73856093 ^ y * 19349663 ^ z * 83492791 ^ (normal + 1) * 1640531513;
        return h ^ h >>> 16;
    }
    public int slot(int x, int y, int z, int normal) {
        int slot = hash(x, y, z, normal) & mask;
        for (int probe = 0; probe < MAX_PROBES; probe++) {
            int[] row = keys[slot / WIDTH]; int at = slot % WIDTH * 4;
            if (row[at + 3] == 0) return -1;
            if (row[at] == x && row[at + 1] == y && row[at + 2] == z
                && (row[at + 3] & FACE_MASK) == normal + 1) return slot;
            slot = (slot + 1) & mask;
        }
        return -1;
    }
    public float component(int slot, int layer, int channel) {
        return Float.float16ToFloat(light[slot / WIDTH][(slot % WIDTH * LAYERS + layer) * 4 + channel]);
    }
    /** The face's 3 by 3 Sun mask, or zero. */
    public int sunDetail(int slot) { return keys[slot / WIDTH][slot % WIDTH * 4 + 3] >>> DETAIL_SHIFT & SunDetail.MASK; }
    public int mask() { return mask; }
    public int height() { return keys.length; }
    public int faces() { return faces; }
    public int maximumProbes() { return probes; }
    /** The most light any face holds from a beam or a sky of strength one, in any channel: zero where neither
     * reaches, directly or bounced. */
    public float celestialPeak() { return celestialPeak; }
    /** The most light any face holds or gives off, from any source: zero for a table that is black throughout. */
    public float lightPeak() { return lightPeak; }
    /** Faces that hold and give off no light at all, and those under 0.0005 (a measure, not used for drawing). */
    public int darkFaces() { return darkFaces; }
    public int dimFaces() { return dimFaces; }
    public long bufferBytes() { return (long) keys.length * ROW_BYTES; }
    public void keys(ByteBuffer target, int row, int rows) {
        var integers = target.asIntBuffer();
        for (int i = row; i < row + rows; i++) integers.put(keys[i]);
        target.limit(rows * WIDTH * 16);
    }
    public void light(ByteBuffer target, int row, int rows) {
        var shorts = target.asShortBuffer();
        for (int i = row; i < row + rows; i++) shorts.put(light[i]);
        target.limit(rows * WIDTH * LAYERS * 8);
    }
}
