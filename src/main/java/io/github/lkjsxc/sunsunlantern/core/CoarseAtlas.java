package io.github.lkjsxc.sunsunlantern.core;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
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
    /**
     * In a table held at lower detail (see {@link Builder#Builder(CoarseField, VoxelTransport.Scene,
     * CoarseField.Bounds, int)}): GROUP marks an entry that stands for every face of one direction in a cube of
     * cells, its key the cube's position; MIXED, that a face of the cube that glows has its own entry besides.
     */
    public static final int GROUP = 1 << 13, MIXED = 1 << 14;
    /**
     * A table also says where it holds nothing. What is drawn at a cell reads the faces of cells beside it,
     * one above and up to five below, and at a cell that none of the table's faces lies within that reach of
     * there is nothing for it to find. The cells are taken in cubes of {@code 1 << CUBE_SHIFT}: a cube with a
     * cell in reach of a face has an entry of its own, its key the cube's position and its direction MARKER,
     * one past the six of a face, and from bit LAYER_SHIFT up one bit for each of the cube's layers of cells,
     * from the lowest, that holds such a cell. A fragment in a cube without an entry, or in a layer without
     * its bit, stops there. The cube may lie in the tile beside the face's: the entry is in the face's table.
     * Without them every pixel of a seabed, whose faces under water are never solved, asked for ten faces in
     * turn and found none: most of what the tiles cost a frame over an ocean at a long render distance. As
     * lanternCoarseNone.
     */
    public static final int MARKER = 6, CUBE_SHIFT = 3, LAYER_SHIFT = 16;
    /** @param sunDetail the Sun on a 3 by 3 grid across the face (SunDetail's mask), or zero for one value */
    public record Face(int x, int y, int z, int normal, float[] primary,
                       float[] first, float[] higher, float sky, boolean sunlit,
                       int emission, boolean inset, float[] celestial, int sunDetail,
                       float[] beamLight, float[] skyLight, boolean colouredSun, int group, int shadowReach) {
        public Face(int x, int y, int z, int normal, float[] primary, float[] first, float[] higher,
                    float sky, boolean sunlit, int emission, boolean inset, float[] celestial, int sunDetail,
                    float[] beamLight, float[] skyLight, boolean colouredSun, int group) {
            // A grouped entry has no per-face trace to justify lifting its shade.
            this(x, y, z, normal, primary, first, higher, sky, sunlit, emission, inset, celestial, sunDetail,
                beamLight, skyLight, colouredSun, group, group == 0 ? 0 : VoxelTransport.Ray.KEEP_SHADE);
        }
        public Face(int x, int y, int z, int normal, float[] primary, float[] first, float[] higher,
                    float sky, boolean sunlit, int emission, boolean inset, float[] celestial, int sunDetail,
                    float[] beamLight, float[] skyLight, boolean colouredSun) {
            this(x, y, z, normal, primary, first, higher, sky, sunlit, emission, inset, celestial, sunDetail,
                beamLight, skyLight, colouredSun, 0);
        }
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
    private final float celestialPeak;
    private final boolean grouped;

    public CoarseAtlas(List<Face> entries) { this(entries, null); }
    CoarseAtlas(List<Face> entries, VoxelTransport.Sun sun) { this(finish(new Builder(entries, sun))); }
    private CoarseAtlas(CoarseAtlas source) {
        keys = source.keys; light = source.light; mask = source.mask;
        faces = source.faces; probes = source.probes; celestialPeak = source.celestialPeak;
        grouped = source.grouped;
    }
    private CoarseAtlas(Builder source) {
        keys = source.keys; light = source.light; mask = source.capacity - 1;
        faces = source.faces; probes = source.maximum; celestialPeak = source.celestialPeak;
        grouped = source.grouped;
    }
    /** The faces at lower detail, as {@link Builder#Builder(CoarseField, VoxelTransport.Scene,
     * CoarseField.Bounds, int)} makes them. */
    public static CoarseAtlas grouped(List<Face> entries, int shift) {
        return grouped(entries, shift, null);
    }
    static CoarseAtlas grouped(List<Face> entries, int shift, VoxelTransport.Sun sun) {
        return finish(new Builder(Builder.group(Builder.listed(entries), shift), sun));
    }
    private static CoarseAtlas finish(Builder builder) {
        while (!builder.complete()) builder.advance(Long.MAX_VALUE);
        return builder.result();
    }

    /** Allocates one row or encodes one face between deadline checks; rehashing
     * also yields, so completion encoding cannot monopolize the near worker. */
    public static final class Builder {
        /** One entry's values while it is placed and encoded. A source fills the same one for every face. */
        private static final class Entry {
            int x, y, z, normal, emission, sunDetail, group, shadowReach;
            float sky;
            boolean sunlit, inset, colouredSun;
            float[] primary, first, higher, celestial, beamLight, skyLight;
            void set(Face face) {
                x = face.x; y = face.y; z = face.z; normal = face.normal; emission = face.emission;
                sunDetail = face.sunDetail; group = face.group; sky = face.sky; sunlit = face.sunlit;
                shadowReach = face.shadowReach;
                inset = face.inset; colouredSun = face.colouredSun; primary = face.primary; first = face.first;
                higher = face.higher; celestial = face.celestial; beamLight = face.beamLight; skyLight = face.skyLight;
            }
            /** A face of its own: the source writes the next entry over these arrays. */
            Face face() {
                return new Face(x, y, z, normal, primary.clone(), first.clone(), higher.clone(), sky, sunlit, emission,
                    inset, celestial.clone(), sunDetail, beamLight.clone(), skyLight.clone(), colouredSun, group, shadowReach);
            }
        }
        /** Faces in turn: fills the entry and answers true, or answers false when there is none left. */
        private interface Source { boolean next(Entry into); }

        private final Supplier<Source> source;
        private final int faces;
        private int[][] keys;
        private short[][] light;
        private int capacity, row, maximum;
        private float celestialPeak, basePeak;
        private boolean grouped;
        private int shift;
        private Source entries;
        // Every face is in the table, and what remains is the cubes' markers.
        private boolean drained;
        private final Entry entry = new Entry();
        // The cubes in reach of a face and their layers' bits (zero: no cube), in an open table of their own:
        // a boxed map here was megabytes a second for the collector.
        private long[] cubes = new long[64];
        private int[] cubeLayers = new int[64];
        private int cubeCount, marker;
        private CoarseAtlas result;
        private final int direction;
        public Builder(List<Face> entries) { this(entries, null); }
        private Builder(List<Face> entries, VoxelTransport.Sun sun) { this(entries.size(), () -> listed(entries), sun); }
        private Builder(int faces, Supplier<Source> source, VoxelTransport.Sun sun) {
            direction = GiSunDirection.encode(sun);
            this.source = source; this.faces = faces;
            int capacity = WIDTH;
            while (capacity < (long) faces * 2) capacity = Math.multiplyExact(capacity, 2);
            reset(capacity);
        }
        /** Every face of a field whose snapshot is prepared; it must stay so until the table is complete. */
        public Builder(CoarseField field, VoxelTransport.Scene scene) {
            this(field.faceCount(), () -> faces(field, scene, null), field.sun());
        }
        /** Only the faces inside {@code only}: a tile solves a collar that it does not publish. */
        public Builder(CoarseField field, VoxelTransport.Scene scene, CoarseField.Bounds only) {
            this(count(field, only), () -> faces(field, scene, only), field.sun());
        }
        /**
         * The same faces at lower detail, for a tile far from the camera that neither the beam nor the sky
         * reaches: the faces of one direction in a cube of {@code 1 << shift} blocks share one entry that holds
         * their mean light, so no face is left out and none is darker than its cube. A face that glows keeps
         * its own entry, and its light stays out of the mean of the faces around it. The peak is that of the
         * single faces.
         */
        public Builder(CoarseField field, VoxelTransport.Scene scene, CoarseField.Bounds only, int shift) {
            this(group(faces(field, scene, only), shift), field.sun());
        }
        private Builder(Grouped grouped, VoxelTransport.Sun sun) {
            this(grouped.faces, sun);
            basePeak = celestialPeak = grouped.peak; this.grouped = true; shift = grouped.shift;
        }
        private record Grouped(List<Face> faces, float peak, int shift) {}
        private static final class Group {
            final int x, y, z, normal;
            // Sums over the faces that do not glow, and over every face: primary, first, higher, celestial,
            // beam, sky (three each), the sky class, the faces in the beam.
            final float[] plain = new float[20], all = new float[20];
            int plainCount, count;
            Group(int x, int y, int z, int normal) { this.x = x; this.y = y; this.z = z; this.normal = normal; }
            static void add(float[] sums, Entry face) {
                for (int c = 0; c < 3; c++) {
                    sums[c] += face.primary[c]; sums[3 + c] += face.first[c]; sums[6 + c] += face.higher[c];
                    sums[9 + c] += face.celestial[c]; sums[12 + c] += face.beamLight[c]; sums[15 + c] += face.skyLight[c];
                }
                sums[18] += face.sky;
                if (face.sunlit) sums[19]++;
            }
            Face face() {
                float[] sums = plainCount > 0 ? plain : all;
                int n = plainCount > 0 ? plainCount : count;
                float[][] parts = new float[6][3];
                for (int part = 0; part < 6; part++) for (int c = 0; c < 3; c++) parts[part][c] = sums[3 * part + c] / n;
                return new Face(x, y, z, normal, parts[0], parts[1], parts[2], sums[18] / n, sums[19] == n, 0, false,
                    parts[3], 0, parts[4], parts[5], false, plainCount < count ? GROUP | MIXED : GROUP);
            }
        }
        private static Grouped group(Source faces, int shift) {
            float peak = 0;
            if (shift < 1 || shift > 4) throw new IllegalArgumentException("group shift");
            var groups = new HashMap<Long, Group>();
            var entries = new ArrayList<Face>();
            var face = new Entry();
            while (faces.next(face)) {
                for (int c = 0; c < 3; c++) peak = Math.max(peak, Math.max(face.beamLight[c], face.skyLight[c]));
                int x = face.x >> shift, y = face.y >> shift, z = face.z >> shift, normal = face.normal;
                // Halved at the least: 25 bits hold a world's width and 11 its height.
                long key = ((x & 0x1ffffffL) << 39) | ((z & 0x1ffffffL) << 14) | ((y & 0x7ffL) << 3) | normal;
                Group group = groups.computeIfAbsent(key, k -> new Group(x, y, z, normal));
                Group.add(group.all, face); group.count++;
                if ((face.emission & 15) != 0) entries.add(face.face());
                else { Group.add(group.plain, face); group.plainCount++; }
            }
            for (Group group : groups.values()) entries.add(group.face());
            return new Grouped(entries, peak, shift);
        }
        private static int count(CoarseField field, CoarseField.Bounds only) {
            int count = 0;
            for (var faces = field.faces(); faces.next(); ) if (only.contains(faces.x(), faces.y(), faces.z())) count++;
            return count;
        }
        private static Source listed(List<Face> faces) {
            Iterator<Face> iterator = faces.iterator();
            return entry -> {
                if (!iterator.hasNext()) return false;
                entry.set(iterator.next());
                return true;
            };
        }
        /** The field's frozen faces, read where the solve keeps them: no object is made for a face. */
        private static Source faces(CoarseField field, VoxelTransport.Scene scene, CoarseField.Bounds only) {
            var faces = field.faces();
            var sun = field.sun();
            float[] primary = new float[3], first = new float[3], higher = new float[3];
            float[] celestial = new float[3], beam = new float[3], sky = new float[3];
            return entry -> {
                do {
                    if (!faces.next()) return false;
                } while (only != null && !only.contains(faces.x(), faces.y(), faces.z()));
                int x = faces.x(), y = faces.y(), z = faces.z(), normal = faces.normal();
                int material = scene.cell(x, y, z);
                // A block that is not a cube shows its glow on its top alone; see DiffuseField.encodeFace.
                boolean side = !VoxelTransport.diffuse(material) && normal != 1;
                faces.primary(primary); faces.first(first); faces.higher(higher);
                // The beam's light and the sky's, each as a source of strength one would give it.
                faces.celestial(celestial); faces.solar(beam);
                for (int c = 0; c < 3; c++) {
                    float solar = Math.min(beam[c], celestial[c]);
                    beam[c] = VoxelTransport.unit(solar, sun.power() * (c == 0 ? sun.red() : c == 1 ? sun.green() : sun.blue()));
                    sky[c] = VoxelTransport.unit(celestial[c] - solar,
                        sun.skyPower() * (c == 0 ? sun.skyRed() : c == 1 ? sun.skyGreen() : sun.skyBlue()));
                }
                entry.x = x; entry.y = y; entry.z = z; entry.normal = normal;
                entry.primary = primary; entry.first = first; entry.higher = higher;
                entry.sky = faces.skyClass(); entry.sunlit = faces.sunlit();
                entry.emission = side ? 0 : faces.emission();
                entry.inset = normal == 1 && material == VoxelTransport.INSET_TOP;
                entry.celestial = celestial; entry.sunDetail = faces.sunDetail();
                entry.beamLight = beam; entry.skyLight = sky;
                entry.colouredSun = entry.sunlit
                    && VoxelTransport.colouredBeam(faces.beam(0), faces.beam(1), faces.beam(2), sun);
                entry.group = 0;
                entry.shadowReach = faces.shadowReach();
                return true;
            };
        }
        private void reset(int capacity) {
            this.capacity = capacity; row = maximum = 0; celestialPeak = basePeak; drained = false;
            keys = new int[capacity / WIDTH][]; light = new short[capacity / WIDTH][];
            entries = source.get();
            java.util.Arrays.fill(cubeLayers, 0); cubeCount = marker = 0;
        }
        public void advance(long budgetNs) { advance(budgetNs, System::nanoTime); }
        void advance(long budgetNs, LongSupplier clock) {
            if (budgetNs < 0) throw new IllegalArgumentException("negative atlas budget");
            long start = clock.getAsLong();
            while (result == null) {
                if (row < keys.length) {
                    keys[row] = new int[WIDTH * 4]; light[row] = new short[WIDTH * LAYERS * 4]; row++;
                } else if (!drained && entries.next(entry)) {
                    Entry face = entry;
                    if (face.normal < 0 || face.normal >= 6) throw new IllegalArgumentException("face normal");
                    int slot = free(face.x, face.y, face.z, face.normal, face.group & GROUP);
                    if (slot < 0) reset(Math.multiplyExact(capacity, 2));
                    else { encode(slot, face); reach(face); }
                } else if (marker < cubes.length) {
                    drained = true;
                    int layers = cubeLayers[marker];
                    long cube = cubes[marker++];
                    if (layers == 0) continue;
                    int x = (int) (cube >> 38), z = (int) (cube << 26 >> 38), y = (int) (cube << 52 >> 52);
                    int slot = free(x, y, z, MARKER, 0);
                    if (slot < 0) reset(Math.multiplyExact(capacity, 2));
                    else {
                        int[] key = keys[slot / WIDTH]; int at = slot % WIDTH * 4;
                        key[at] = x; key[at + 1] = y; key[at + 2] = z; key[at + 3] = MARKER + 1 | layers << LAYER_SHIFT;
                    }
                } else result = new CoarseAtlas(this);
                if (clock.getAsLong() - start >= budgetNs) return;
            }
        }
        /** The empty slot for a new entry, or -1 when the table is too full for it. */
        private int free(int x, int y, int z, int normal, int group) {
            int probes = 1, slot = place(x, y, z, normal, 0, capacity);
            while (key(slot, 3) != 0) {
                if (key(slot, 0) == x && key(slot, 1) == y && key(slot, 2) == z
                    && (key(slot, 3) & (FACE_MASK | GROUP)) == (normal + 1 | group))
                    throw new IllegalArgumentException("duplicate world face");
                if (++probes > MAX_PROBES) return -1;
                slot = place(x, y, z, normal, probes - 1, capacity);
            }
            maximum = Math.max(maximum, probes);
            return slot;
        }
        /** Notes the cubes with a cell in reach of the entry: one to each side, one below and five above the
         * cells it stands for, whose faces a fragment there may read. */
        private void reach(Entry face) {
            int cells = (face.group & GROUP) != 0 ? shift : 0, last = (1 << cells) - 1;
            int x = face.x << cells, y = face.y << cells, z = face.z << cells;
            int side = 1 << CUBE_SHIFT, low = y - 1, high = y + last + 5;
            for (int cy = low >> CUBE_SHIFT; cy <= high >> CUBE_SHIFT; cy++) {
                // The layers of this cube between the lowest and the highest in reach.
                int from = Math.max(low - cy * side, 0), to = Math.min(high - cy * side, side - 1);
                int layers = (1 << to + 1) - (1 << from);
                for (int cz = z - 1 >> CUBE_SHIFT; cz <= z + last + 1 >> CUBE_SHIFT; cz++)
                    for (int cx = x - 1 >> CUBE_SHIFT; cx <= x + last + 1 >> CUBE_SHIFT; cx++)
                        mark((long) cx << 38 | (cz & 0x3ffffffL) << 12 | cy & 0xfffL, layers);
            }
        }
        private void mark(long cube, int layers) {
            if (2 * (cubeCount + 1) > cubes.length) {
                long[] oldCubes = cubes; int[] oldLayers = cubeLayers;
                cubes = new long[2 * oldCubes.length]; cubeLayers = new int[2 * oldCubes.length]; cubeCount = 0;
                for (int i = 0; i < oldCubes.length; i++) if (oldLayers[i] != 0) mark(oldCubes[i], oldLayers[i]);
            }
            long mixed = cube * 0x9E3779B97F4A7C15L;
            int at = (int) (mixed >>> 40) & cubes.length - 1;
            while (cubeLayers[at] != 0 && cubes[at] != cube) at = at + 1 & cubes.length - 1;
            if (cubeLayers[at] == 0) { cubes[at] = cube; cubeCount++; }
            cubeLayers[at] |= layers;
        }
        private int key(int slot, int channel) { return keys[slot / WIDTH][slot % WIDTH * 4 + channel]; }
        private void encode(int slot, Entry face) {
            int[] key = keys[slot / WIDTH]; int at = slot % WIDTH * 4;
            key[at] = face.x; key[at + 1] = face.y; key[at + 2] = face.z; key[at + 3] = face.normal + 1;
            if ((face.emission & 15) != 0) key[at + 3] |= EMISSIVE;
            if ((face.sunDetail & ~SunDetail.MASK) != 0) throw new IllegalArgumentException("sun detail");
            if ((face.group & ~(GROUP | MIXED)) != 0) throw new IllegalArgumentException("face group");
            if ((face.shadowReach & ~31) != 0) throw new IllegalArgumentException("shadow reach");
            // Bits 15..19 on faces. Layer markers have their own direction and layout.
            key[at + 3] |= face.sunDetail << DETAIL_SHIFT | face.group | face.shadowReach << 15;
            short[] values = light[slot / WIDTH]; int to = slot % WIDTH * LAYERS * 4;
            for (int c = 0; c < 3; c++) {
                float direct = face.primary[c], first = face.first[c], higher = face.higher[c];
                float total = direct + first + higher;
                values[to + c] = Float.floatToFloat16(total);
                // The same light by its source: the Sun's beam, the sky, lamps. See DiffuseField.encodeFace.
                values[to + 4 + c] = Float.floatToFloat16(face.beamLight[c]);
                values[to + 8 + c] = Float.floatToFloat16(face.skyLight[c]);
                celestialPeak = Math.max(celestialPeak, Math.max(face.beamLight[c], face.skyLight[c]));
                values[to + 12 + c] = Float.floatToFloat16(Math.max(0, total - face.celestial[c]));
                values[to + 16 + c] = Float.floatToFloat16((face.emission & 15) / 15.0f
                    * VoxelTransport.emitterTint(face.emission >>> 4, c));
            }
            // As in DiffuseField.encodeFace: [5, 6] for a face the beam reached through coloured glass.
            values[to + 3] = Float.floatToFloat16((face.sunlit ? face.colouredSun ? 5 : 3 : 1) + face.sky);
            // Beam and sky RGB are sampled together. Their spare channels pin
            // the table's direction even on shaded faces with no mixed mask.
            values[to + 7] = (short) direction;
            values[to + 11] = (short) (direction >>> 16);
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
    /**
     * The slot a face's entry is looked for at its {@code probe}-th try, in a table of {@code capacity} slots.
     * Faces of one direction that lie side by side in their plane share a block of sixteen slots, four by four
     * as they lie: the hash is of the block, and a later try moves the whole block elsewhere. In a table of
     * four rows or more the block is four texels square in the texture, else sixteen in a row. A fragment's
     * neighbours on the screen then read texels beside its own. With one hash for every face the faces of
     * one hillside lay scattered over the whole table, and at a long render distance, where a face is a
     * pixel wide, every pixel read memory no other pixel had: most of the frame's time on a small GPU.
     * Must match lanternCoarseSlot in coarse_diffuse.glsl.
     */
    public static int place(int x, int y, int z, int normal, int probe, int capacity) {
        int u, v, h;
        if (normal < 2) { u = x; v = z; h = hash(x >> 2, y, z >> 2, normal); }
        else if (normal < 4) { u = x; v = y; h = hash(x >> 2, y >> 2, z, normal); }
        else { u = z; v = y; h = hash(x, y >> 2, z >> 2, normal); }
        int block = h + probe * (h >>> 11 << 1 | 1) & (capacity >> 4) - 1;
        u &= 3; v &= 3;
        return capacity >= 4 * WIDTH ? (((block >>> 7) * 4 + v) * WIDTH) + (block & 127) * 4 + u
            : block * 16 + 4 * v + u;
    }
    /** Whether a fragment at the cell may find a face of this table: its cube has a marker with its layer's bit. */
    public boolean reached(int x, int y, int z) {
        int slot = slot(x >> CUBE_SHIFT, y >> CUBE_SHIFT, z >> CUBE_SHIFT, MARKER);
        return slot >= 0 && (keys[slot / WIDTH][slot % WIDTH * 4 + 3] >> LAYER_SHIFT + (y & (1 << CUBE_SHIFT) - 1) & 1) != 0;
    }
    public int slot(int x, int y, int z, int normal) { return slot(x, y, z, normal, false); }
    /** @param group the entry of a cube of cells at that position (GROUP), not a single face's */
    public int slot(int x, int y, int z, int normal, boolean group) {
        for (int probe = 0; probe < MAX_PROBES; probe++) {
            int slot = place(x, y, z, normal, probe, mask + 1);
            int[] row = keys[slot / WIDTH]; int at = slot % WIDTH * 4;
            if (row[at + 3] == 0) return -1;
            if (row[at] == x && row[at + 1] == y && row[at + 2] == z
                && (row[at + 3] & (FACE_MASK | GROUP)) == (normal + 1 | (group ? GROUP : 0))) return slot;
        }
        return -1;
    }
    public float component(int slot, int layer, int channel) {
        return Float.float16ToFloat(light[slot / WIDTH][(slot % WIDTH * LAYERS + layer) * 4 + channel]);
    }
    /** The face's 3 by 3 Sun mask, or zero. */
    /** Whether a GROUP entry's cube holds a glowing face with an entry of its own. */
    public boolean mixed(int slot) { return (keys[slot / WIDTH][slot % WIDTH * 4 + 3] & MIXED) != 0; }
    public int sunDetail(int slot) { return keys[slot / WIDTH][slot % WIDTH * 4 + 3] >>> DETAIL_SHIFT & SunDetail.MASK; }
    /** Whether this is a table at lower detail: cubes of cells share entries (GROUP). */
    public boolean grouped() { return grouped; }
    public int mask() { return mask; }
    public int height() { return keys.length; }
    public int faces() { return faces; }
    public int maximumProbes() { return probes; }
    /** The most light any face holds from a beam or a sky of strength one, in any channel: zero where neither
     * reaches, directly or bounced. */
    public float celestialPeak() { return celestialPeak; }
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
