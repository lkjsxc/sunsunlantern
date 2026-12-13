package io.github.lkjsxc.sunsunlantern.core;

import java.util.List;

/** Diffuse voxel transport in linear RGB. Irradiance is divided by pi so Lambertian
 * outgoing radiance is simply incident light times the face's diffuse reflectance. */
public final class VoxelTransport {
    public static final int UNKNOWN = -1;
    public static final int AIR = 0;
    public static final int BLOCKER = 1;
    /** Absorbs incoming rays like BLOCKER; the faces of its cube sample lighting for display.
     * Its upward face is a dry full-footprint top below the cube's own. */
    public static final int INSET_TOP = 2;
    /** A block that is not a full cube (stairs, a fence, a wall, an upper slab). Absorbs incoming rays like
     * BLOCKER; the faces of its cube sample lighting for display. */
    public static final int SHAPED = 3;
    /** From here up to DIFFUSE: a SHAPED block whose boxes are known. A ray is stopped by the boxes alone,
     * so a fence post shades a post's width and the floor under it sees the sky. See {@link #shape}. */
    public static final int SHAPE_BASE = 1 << 16;
    private static final int MAX_SHAPES = 1 << 16;
    private static final java.util.concurrent.ConcurrentHashMap<String, Integer> SHAPE_IDS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final float[][] SHAPES = new float[MAX_SHAPES][];
    private static int shapeCount;

    /**
     * The material of a block made of the given boxes, six numbers each (least x, y, z, greatest x, y, z)
     * within the unit cube. The same boxes give the same material for as long as the game runs.
     */
    public static int shape(float[] boxes) { return shape(boxes, true); }

    /** In a shaped material: its cube faces are not solved for display. The block only stops rays: iron
     * bars, a chain, a door. It is drawn with the light of the air it stands in. */
    private static final int CAST_ONLY = 1 << 22;

    /** As {@link #shape(float[])}; {@code receives} false for a block that only casts shade. */
    public static int shape(float[] boxes, boolean receives) {
        if (boxes.length == 0 || boxes.length % 6 != 0) throw new IllegalArgumentException("boxes");
        Integer id = SHAPE_IDS.computeIfAbsent(java.util.Arrays.toString(boxes), key -> {
            synchronized (SHAPES) {
                if (shapeCount >= MAX_SHAPES) return -1;
                SHAPES[shapeCount] = boxes.clone();
                return shapeCount++;
            }
        });
        if (id < 0) return receives ? SHAPED : AIR;
        return SHAPE_BASE + id + (receives ? 0 : CAST_ONLY);
    }

    static boolean shaped(int material) { return material >= SHAPE_BASE && material < DIFFUSE; }

    /** How many shapes {@link #shape} has numbered so far. A shape keeps its number. */
    public static int shapeCount() { synchronized (SHAPES) { return shapeCount; } }

    /** The boxes of the shape of this number, as given to {@link #shape}. */
    public static float[] shapeBoxes(int number) { synchronized (SHAPES) { return SHAPES[number]; } }

    /** The number of a shaped material's shape, or -1 for a material that has none. */
    public static int shapeNumber(int material) { return shaped(material) ? (material & ~CAST_ONLY) - SHAPE_BASE : -1; }

    /** Whether light can enter the cell: air, or a shaped block, which fills only part of it. */
    public static boolean open(int material) { return material == AIR || shaped(material); }

    /** A rod (a box under this width on two axes: a fence post, a chain, an iron bar) is this wide to the Sun's
     * ray on those axes, within its cell. The thirds of a face ask one ray each, a third of a block apart, and
     * a narrower rod fell between them: its shadow was a few squares with lit ground between. */
    static final double ROD_WIDTH = 1 / 3.0 + 1e-3;

    /**
     * Whether a ray is stopped inside a shaped cell between {@code from} and {@code to} along it. A box
     * the ray starts inside is passed over: a face whose centre a post covers is lit as the rest of it is.
     *
     * @param rod the least width of a rod on its two narrow axes (see {@link #ROD_WIDTH}), or zero
     */
    static boolean hitsShape(int material, int cx, int cy, int cz, double ox, double oy, double oz,
                             double dx, double dy, double dz, double from, double to, double rod) {
        float[] boxes = SHAPES[(material & ~CAST_ONLY) - SHAPE_BASE];
        // No arrays here: this runs for every ray that enters a shaped cell.
        ox -= cx; oy -= cy; oz -= cz;
        for (int b = 0; b < boxes.length; b += 6) {
            double near = from, far = to;
            boolean inside = from <= 0;
            boolean widen = false;
            if (rod > 0) {
                int narrow = 0;
                for (int a = 0; a < 3; a++) if (boxes[b + 3 + a] - boxes[b + a] < rod) narrow++;
                widen = narrow >= 2;
            }
            for (int a = 0; a < 3 && near <= far; a++) {
                double lo = boxes[b + a], hi = boxes[b + 3 + a];
                double oa = a == 0 ? ox : a == 1 ? oy : oz, da = a == 0 ? dx : a == 1 ? dy : dz;
                if (oa < lo || oa > hi) inside = false;
                if (widen && hi - lo < rod) {
                    double middle = Math.clamp((lo + hi) / 2, rod / 2, 1 - rod / 2);
                    lo = middle - rod / 2; hi = middle + rod / 2;
                }
                if (da == 0) { if (oa < lo || oa > hi) near = Double.POSITIVE_INFINITY; continue; }
                double t0 = (lo - oa) / da, t1 = (hi - oa) / da;
                near = Math.max(near, Math.min(t0, t1)); far = Math.min(far, Math.max(t0, t1));
            }
            if (near <= far && !inside) return true;
        }
        return false;
    }
    /** Leaves: a cube of foliage with gaps. Each ray finds its own way through: whether it passes depends
     * on where it enters the cell and how far it runs inside, so a canopy throws broken shade and lets sky
     * light through. Everything else treats it as BLOCKER. The other {@link #partial} blocks work alike. */
    public static final int LEAVES = 4;
    /** See-through full blocks the Sun partly passes, each by its own share, as leaves do and without
     * colour: ice, honey, slime and stained glass of no known colour. */
    public static final int ICE = 5, HONEY = 6, SLIME = 7, STAINED_GLASS = 8;
    /** From here up to {@link #GLASS_END}: stained glass of one colour, see {@link #stainedGlass}. */
    private static final int COLOURED_GLASS = 9;
    private static final int MAX_GLASS_COLOURS = 16;
    static final int GLASS_END = COLOURED_GLASS + MAX_GLASS_COLOURS;
    private static final java.util.concurrent.ConcurrentHashMap<Integer, Integer> GLASS_IDS = new java.util.concurrent.ConcurrentHashMap<>();
    // Per colour, the share of each of red, green and blue a ray that gets through keeps.
    private static final float[] GLASS_COLOURS = new float[3 * MAX_GLASS_COLOURS];
    private static int glassCount;
    /** The share of rays that pass one block of leaves. */
    static final double LEAF_PASS = 0.55;
    /** The share of the Sun on a block of leaves that its sides turned from the Sun give back as scattered light. */
    static final float LEAF_GLOW = 0.35f;

    /**
     * Stained glass of the given colour (0xRRGGBB): a filter, not a block with gaps. Every ray passes it and
     * keeps of each channel the colour's share per block crossed, so the Sun behind red glass is evenly red
     * and darker behind two blocks of it. The same colour gives the same material for as long as the game runs; past sixteen
     * colours the glass is {@link #STAINED_GLASS}, without colour.
     */
    public static int stainedGlass(int rgb) {
        Integer id = GLASS_IDS.computeIfAbsent(rgb & 0xFFFFFF, key -> {
            synchronized (GLASS_COLOURS) {
                if (glassCount >= MAX_GLASS_COLOURS) return -1;
                double most = Math.max(1, Math.max(key >>> 16 & 255, Math.max(key >>> 8 & 255, key & 255))) / 255.0;
                for (int c = 0; c < 3; c++) {
                    // The brightest channel keeps most (0.9 of it for white glass, less for dark glass); the others
                    // by the square of their share of it, so one block of red passes little green or blue.
                    double share = ((key >>> (16 - 8 * c)) & 255) / 255.0 / most;
                    GLASS_COLOURS[3 * glassCount + c] = (float) (0.9 * Math.sqrt(most) * share * share);
                }
                return glassCount++;
            }
        });
        return id < 0 ? STAINED_GLASS : COLOURED_GLASS + id;
    }

    /** The share of one channel (0 red, 1 green, 2 blue) a ray keeps through one block of the material. */
    static float transmittance(int material, int channel) {
        return material >= COLOURED_GLASS && material < GLASS_END ? GLASS_COLOURS[3 * (material - COLOURED_GLASS) + channel] : 1;
    }

    /** A block a ray may pass, by {@link #passRate}. */
    public static boolean partial(int material) {
        return material >= LEAVES && material < GLASS_END;
    }

    /** The share of rays that pass one block of a {@link #partial} material. */
    static double passRate(int material) {
        return switch (material) {
            case LEAVES -> LEAF_PASS;
            case ICE -> 0.75;
            case HONEY -> 0.4;
            case SLIME -> 0.6;
            case STAINED_GLASS -> 0.6;
            // Stained glass of a known colour filters every ray: see stainedGlass.
            default -> material >= COLOURED_GLASS && material < GLASS_END ? 1 : 0;
        };
    }
    public static final int DIFFUSE = 1 << 24;
    public static final int[] DX = {0, 0, 0, 0, -1, 1};
    public static final int[] DY = {-1, 1, 0, 0, 0, 0};
    public static final int[] DZ = {0, 0, -1, 1, 0, 0};
    static final int SKY = -2;
    static final int OCCLUDED = -1;
    public static final int MAX_HELD_LIGHTS = 2;
    public static final double MAX_HELD_REACH = 12;

    private static final float[] LINEAR = new float[256];

    static {
        for (int i = 0; i < LINEAR.length; i++) {
            double s = i / 255.0;
            // Cap diffuse reflectance below one to account for absorption, even at white.
            LINEAR[i] = (float) (0.9 * (s <= 0.04045 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4)));
        }
    }

    public interface Scene {
        int cell(int x, int y, int z);
        boolean openSky(int x, int y, int z);
        /** Evidence at the last captured voxel when a rising ray reaches the domain edge. */
        default boolean openSkyEdge(int x, int y, int z, int nextX, int nextZ) { return false; }
        List<Emitter> emitters(int x, int y, int z);
        /** World-space held sources, independent of captured geometry and placed-source bins.
         * Return a stable snapshot; the solver copies this list once per generation. */
        default List<HeldLight> heldLights() { return List.of(); }
        default int emission(int x, int y, int z) { return 0; }
    }

    public record Emitter(double x, double y, double z, float red, float green, float blue,
                          int blockX, int blockY, int blockZ) {
        public Emitter(double x, double y, double z, float red, float green, float blue) {
            this(x, y, z, red, green, blue, (int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
        }
    }

    /** At most the two local held items. Reach is in blocks, radiance is linear RGB. */
    public record HeldLight(double x, double y, double z, float red, float green, float blue, double reach) {
        public HeldLight {
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || !Float.isFinite(red) || !Float.isFinite(green) || !Float.isFinite(blue)
                || red < 0 || green < 0 || blue < 0
                || !(reach > 0 && reach <= MAX_HELD_REACH)) {
                throw new IllegalArgumentException("invalid held-light source");
            }
        }
    }

    static List<HeldLight> snapshotHeldLights(Scene scene) {
        var lights = scene.heldLights();
        if (lights.size() > MAX_HELD_LIGHTS) throw new IllegalArgumentException("too many held-light sources");
        return List.copyOf(lights);
    }

    public record Spectrum(float r, float g, float b) {}

    /** Light a source of this strength gave, as a source of strength one would have given it; none from no source. */
    public static float unit(float light, float strength) { return strength > 1e-6f ? light / strength : 0; }

    /** Directional caster and independent diffuse sky irradiance, in linear RGB.
     * The legacy constructors retain the original power-scaled sky exactly. */
    public record Sun(double x, double y, double z, float power, float red, float green, float blue,
                      float skyPower, float skyRed, float skyGreen, float skyBlue, FarSun far) {
        public static final Spectrum BEAM = new Spectrum(1, 0.96f, 0.87f);
        public static final Spectrum SKY = new Spectrum(0.65f, 0.81f, 1);
        public static final float SKY_FILL = 0.11f;

        public static double sampleAngle(float angle) {
            return Math.rint(angle * 96 / Math.PI) * Math.PI / 96;
        }

        public static float samplePower(double sunY, float weatherBrightness) {
            float brightness = Math.clamp((float) sunY / 0.18f, 0, 1) * weatherBrightness;
            return Math.round(brightness * 8) / 8.0f;
        }

        public Sun(double x, double y, double z, float power, float red, float green, float blue,
                   float skyPower, float skyRed, float skyGreen, float skyBlue) {
            this(x, y, z, power, red, green, blue, skyPower, skyRed, skyGreen, skyBlue, null);
        }

        /**
         * This Sun over other far terrain, or over none. The far terrain is part of what the Sun is:
         * a solve for one is not a solve for the other, so a change is admitted as a new Sun is.
         */
        public Sun withFar(FarSun far) {
            return far == this.far ? this : new Sun(x, y, z, power, red, green, blue, skyPower, skyRed, skyGreen, skyBlue, far);
        }

        public boolean sameDirection(Sun other) { return x == other.x && y == other.y && z == other.z; }

        public Sun(double x, double y, double z, float power, float red, float green, float blue) {
            this(x, y, z, power, red, green, blue, SKY_FILL * power, SKY.r, SKY.g, SKY.b);
        }

        public Sun(double x, double y, double z, float power) {
            this(x, y, z, power, BEAM.r, BEAM.g, BEAM.b);
        }
    }

    public record Domain(int x, int y, int z, int size) {
        public int face(int px, int py, int pz, int normal) {
            int lx = px - x, ly = py - y, lz = pz - z;
            return lx < 0 || ly < 0 || lz < 0 || lx >= size || ly >= size || lz >= size
                ? OCCLUDED : ((ly * size + lz) * size + lx) * 6 + normal;
        }
    }

    private static final float[][] EMITTER_TINT = {
        {1, 0.53f, 0.20f}, {0.30f, 0.75f, 1}, {1, 0.06f, 0.03f}, {1, 0.72f, 0.40f},
        {0.30f, 0.75f, 1}, {1, 0.25f, 0.07f}, {1, 0.72f, 0.40f}
    };

    private VoxelTransport() {}

    /** The light a full-strength lamp gives, on the scale where the noon Sun's beam is 2.45. */
    public static final float LAMP_POWER = Float.parseFloat(System.getProperty("sunsunlantern.lampPower", "8.8"));

    public static float emitterTint(int palette, int channel) {
        return EMITTER_TINT[palette][channel];
    }

    public static float albedo(int material, int channel) {
        return LINEAR[(material >>> (16 - 8 * channel)) & 255];
    }

    static boolean diffuse(int material) {
        return material >= DIFFUSE;
    }

    /** Whether the cell's exposed cube faces are solved for display. */
    public static boolean receives(int material) {
        return material >= DIFFUSE || material == LEAVES || material == INSET_TOP || material == SHAPED
            || shaped(material) && (material & CAST_ONLY) == 0;
    }

    static boolean exposed(Scene scene, int x, int y, int z, int normal) {
        // A face against a fence or a stair is seen past it.
        int beside = scene.cell(x + DX[normal], y + DY[normal], z + DZ[normal]);
        return open(beside);
    }

    static double point(int block, int normal) {
        return block + 0.5 + normal * 0.5001;
    }

    /** The ray may leave the capture only through air verified open to the sky. Unknown
     * geometry, partial blocks and media are absorbing. Edge/corner contacts are blocked. */
    static final class Ray {
        // The live trace sees whole shadows out to 35 blocks. A distance in pairs of blocks
        // rounded up covers the blocker. Zero means no blocker, 31 means keep solved shade
        // (far terrain, unknown, unsupported material or outside that range).
        static final int KEEP_SHADE = 31;
        private double blockerAt;

        int shadowReach() {
            if (blockerAt > 34 || coloured()) return KEEP_SHADE;
            return Math.max(1, (int) Math.ceil(blockerAt * 0.5));
        }

        int x, y, z, normal;
        long casts;
        // Classification only: the transport return values and DDA hit order stay unchanged.
        boolean fullCubeHit;
        /** The last ray met leaves or another {@link #partial} block, whether it got through them or not. */
        boolean crossedPartial;
        /** Of each of red, green and blue, the share the last ray kept through the coloured glass it passed. */
        float keptRed = 1, keptGreen = 1, keptBlue = 1;

        /** The last ray that got through kept less of some channel than of another: it passed coloured glass. */
        boolean coloured() { return keptRed != 1 || keptGreen != 1 || keptBlue != 1; }
        /** Blocks to a side of one of the scene's cells: the path through a merged cell of leaves is longer. */
        double cellBlocks = 1;
        SectionDependencies.Recorder dependencies;
        final Primary primary = new Primary();
        // How far along the last ray that reached the sky it left the captured cells, or ended.
        private double skyAt;
        // The last Sun ray passed every captured cell: the far terrain alone decided.
        private boolean pastCells;
        // While the Sun's ray is cast among whole blocks: ROD_WIDTH. Other rays take a rod as it is.
        private double rod;

        boolean sunPastCells() { return pastCells; }
        double sunSkyAt() { return skyAt; }

        /**
         * The Sun's ray: followed through the scene's cells to {@code end}, and from where it leaves them
         * over the heights of the far terrain (see {@link FarSun}). Without far terrain this is
         * {@link #cast} toward the Sun.
         *
         * @param cellBlocks blocks to a side of one of the scene's cells
         */
        int castSun(Scene scene, Sun sun, double ox, double oy, double oz, double end, double cellBlocks) {
            blockerAt = Double.POSITIVE_INFINITY;
            rod = cellBlocks == 1 ? ROD_WIDTH : 0;
            int hit;
            try {
                hit = cast(scene, ox, oy, oz, sun.x, sun.y, sun.z, end, true);
            } finally {
                rod = 0;
            }
            pastCells = hit == SKY;
            if (hit != SKY || sun.far == null) return hit;
            if (sun.far.lit((ox + sun.x * skyAt) * cellBlocks, (oy + sun.y * skyAt) * cellBlocks,
                (oz + sun.z * skyAt) * cellBlocks)) return SKY;
            // Terrain is whole blocks.
            fullCubeHit = true;
            return OCCLUDED;
        }

        private int cell(Scene scene, int x, int y, int z) {
            if (dependencies != null) dependencies.visit(x, y, z);
            return scene.cell(x, y, z);
        }

        private boolean openSky(Scene scene, int x, int y, int z) {
            if (dependencies != null) dependencies.visit(x, y, z);
            return scene.openSky(x, y, z);
        }

        int cast(Scene scene, double ox, double oy, double oz,
                 double dx, double dy, double dz, double end, boolean sky) {
            casts++;
            fullCubeHit = false;
            crossedPartial = false;
            keptRed = keptGreen = keptBlue = 1;
            int cx = (int) Math.floor(ox), cy = (int) Math.floor(oy), cz = (int) Math.floor(oz);
            int sx = dx < 0 ? -1 : 1, sy = dy < 0 ? -1 : 1, sz = dz < 0 ? -1 : 1;
            double tx = dx == 0 ? Double.POSITIVE_INFINITY : (cx + (sx > 0 ? 1 : 0) - ox) / dx;
            double ty = dy == 0 ? Double.POSITIVE_INFINITY : (cy + (sy > 0 ? 1 : 0) - oy) / dy;
            double tz = dz == 0 ? Double.POSITIVE_INFINITY : (cz + (sz > 0 ? 1 : 0) - oz) / dz;
            double ix = 1 / Math.abs(dx), iy = 1 / Math.abs(dy), iz = 1 / Math.abs(dz);
            int material = cell(scene, cx, cy, cz);
            if (shaped(material)) {
                if (hitsShape(material, cx, cy, cz, ox, oy, oz, dx, dy, dz, 0, Math.min(end, Math.min(tx, Math.min(ty, tz))), rod)) {
                    fullCubeHit = true;
                    blockerAt = 0;
                    return OCCLUDED;
                }
            } else if (material != AIR) {
                fullCubeHit = diffuse(material);
                return OCCLUDED;
            }
            while (true) {
                double t = Math.min(tx, Math.min(ty, tz));
                if (t >= end) {
                    skyAt = end;
                    return sky ? (dy > 0 && openSky(scene, cx, cy, cz) ? SKY : OCCLUDED) : AIR;
                }
                boolean crossX = tx <= t + 1e-10, crossY = ty <= t + 1e-10, crossZ = tz <= t + 1e-10;
                int mask = (crossX ? 1 : 0) | (crossY ? 2 : 0) | (crossZ ? 4 : 0);
                for (int side = (mask - 1) & mask; side > 0; side = (side - 1) & mask) {
                    int contact = cell(scene, cx + ((side & 1) != 0 ? sx : 0),
                        cy + ((side & 2) != 0 ? sy : 0), cz + ((side & 4) != 0 ? sz : 0));
                    // A ray along the edge of leaves (or of another partial block) passes between them.
                    if (partial(contact)) crossedPartial = true;
                    else if (contact != AIR && !shaped(contact)) {
                        fullCubeHit = diffuse(contact);
                        if (fullCubeHit) blockerAt = t;
                        return OCCLUDED;
                    }
                }
                int previousX = cx, previousY = cy, previousZ = cz;
                if (crossX) { cx += sx; tx += ix; }
                if (crossY) { cy += sy; ty += iy; }
                if (crossZ) { cz += sz; tz += iz; }
                material = cell(scene, cx, cy, cz);
                if (material == AIR) continue;
                if (shaped(material)) {
                    double exit = Math.min(tx, Math.min(ty, tz));
                    if (!hitsShape(material, cx, cy, cz, ox, oy, oz, dx, dy, dz, t, Math.min(exit, end), rod)) continue;
                    x = cx;
                    y = cy;
                    z = cz;
                    normal = crossX ? (sx > 0 ? 4 : 5) : crossY ? (sy > 0 ? 0 : 1) : (sz > 0 ? 2 : 3);
                    blockerAt = t;
                    // Stopped by a box: the ray's own answer stands, not its face centre's.
                    fullCubeHit = true;
                    return OCCLUDED;
                }
                if (partial(material)) {
                    crossedPartial = true;
                    double exit = Math.min(tx, Math.min(ty, tz));
                    double blocks = (Math.min(exit, end) - t) * cellBlocks;
                    if (passes(material, cx, cy, cz, ox + dx * t, oy + dy * t, oz + dz * t, blocks)) {
                        if (material >= COLOURED_GLASS) {
                            // Kept per block of glass, as the share of rays passed is.
                            double path = Math.max(blocks, 0);
                            keptRed *= (float) Math.pow(transmittance(material, 0), path);
                            keptGreen *= (float) Math.pow(transmittance(material, 1), path);
                            keptBlue *= (float) Math.pow(transmittance(material, 2), path);
                        }
                        continue;
                    }
                    x = cx;
                    y = cy;
                    z = cz;
                    normal = crossX ? (sx > 0 ? 4 : 5) : crossY ? (sy > 0 ? 0 : 1) : (sz > 0 ? 2 : 3);
                    if (material == LEAVES) blockerAt = t;
                    // Stopped by a whole cube: the ray's own answer stands, not its face centre's.
                    fullCubeHit = true;
                    return OCCLUDED;
                }
                if (material == UNKNOWN && sky && dy > 0
                    && (crossY && openSky(scene, previousX, previousY, previousZ)
                        || !crossY && scene.openSkyEdge(previousX, previousY, previousZ, cx, cz))) {
                    skyAt = t;
                    return SKY;
                }
                x = cx;
                y = cy;
                z = cz;
                normal = crossX ? (sx > 0 ? 4 : 5) : crossY ? (sy > 0 ? 0 : 1) : (sz > 0 ? 2 : 3);
                fullCubeHit = diffuse(material);
                if (fullCubeHit) blockerAt = t;
                return fullCubeHit ? material : OCCLUDED;
            }
        }
    }

    /**
     * Whether a ray entering a cell of leaves at the given point gets through a path of {@code blocks}.
     * The answer is fixed by the cell and the entry point to a quarter of a cell, so it is the same on
     * every solve, and rays a third of a face apart find different gaps.
     */
    static boolean passesLeaves(int cx, int cy, int cz, double ex, double ey, double ez, double blocks) {
        return passes(LEAVES, cx, cy, cz, ex, ey, ez, blocks);
    }

    /** {@link #passesLeaves} for any {@link #partial} material, by its own {@link #passRate}. */
    static boolean passes(int material, int cx, int cy, int cz, double ex, double ey, double ez, double blocks) {
        long h = cx * 0x9E3779B97F4A7C15L ^ cy * 0xC2B2AE3D27D4EB4FL ^ cz * 0x165667B19E3779F9L;
        h ^= (long) Math.floor(ex * 4) * 0x27D4EB2F165667C5L ^ (long) Math.floor(ey * 4) * 0x94D049BB133111EBL
            ^ (long) Math.floor(ez * 4) * 0xBF58476D1CE4E5B9L;
        h = (h ^ (h >>> 31)) * 0xBF58476D1CE4E5B9L;
        h = (h ^ (h >>> 29)) * 0x94D049BB133111EBL;
        h ^= h >>> 32;
        double unit = (h >>> 11) * 0x1.0p-53;
        return unit < Math.pow(passRate(material), Math.max(blocks, 0));
    }

    /**
     * Whether one lane of a face's 3 by 3 Sun detail is lit, from the lane's ray just cast and the face's centre.
     * The detail word gives or takes away the beam without colour, so where the Sun came through coloured glass
     * the centre's answer stands: a face lit through it takes no dark lanes (they would take away more beam than
     * it has), and a lane lit through it does not light a face in shade (it would be white). Under coloured
     * glass the light falls by whole faces.
     */
    static boolean laneLit(Ray ray, int hit, boolean centreLit, boolean centreColoured) {
        if (centreLit && centreColoured) return true;
        if (hit == SKY) return centreLit || !ray.coloured();
        // Past a blocker that is not a cube the centre's answer stands.
        return !ray.fullCubeHit && centreLit;
    }

    /**
     * Whether a face's own beam, as {@link Primary#writeSources} gave it, is not in the Sun's colour: it came
     * through coloured glass. The shares of red, green and blue the glass kept differ by more than rounding.
     */
    public static boolean colouredBeam(float red, float green, float blue, Sun sun) {
        if (!(red > 0 || green > 0 || blue > 0)) return false;
        float r = red / sun.red, g = green / sun.green, b = blue / sun.blue;
        float most = Math.max(r, Math.max(g, b)), least = Math.min(r, Math.min(g, b));
        return most - least > 1e-3f * most;
    }

    /** Resumable primary injection: one directional ray, then at most one point
     * source per step. Reference and runtime use identical arithmetic and ordering. */
    /** Blocks the Sun's ray is followed before the sky above its end decides. */
    static final int SUN_REACH = 56;

    static final class Primary {
        private double px, py, pz;
        private int nx, ny, nz;
        private float red, green, blue;
        // The beam's and the sky's share of the sum above; the rest came from lamps.
        private float solarRed, solarGreen, solarBlue, skyRed, skyGreen, skyBlue;
        private boolean sunlit, colouredSun;
        private int shadowReach;
        private List<Emitter> lights;
        private List<HeldLight> held;
        private int emitter, heldEmitter;
        // Blocks to a side of one of the scene's cells.
        private double cellBlocks = 1;

        void begin(Scene scene, Sun sun, Ray ray, double px, double py, double pz,
                   int normal, float skyVisibility, List<HeldLight> held) {
            begin(scene, sun, ray, px, py, pz, normal, skyVisibility, held, SUN_REACH, 1);
        }

        /**
         * @param sunReach how far the Sun's ray is followed, in cells
         * @param cellBlocks blocks to a side of a cell: positions are in cells, and a point light falls
         *     off and ends by blocks, so a face is lit the same whatever the size of the cells
         */
        void begin(Scene scene, Sun sun, Ray ray, double px, double py, double pz,
                   int normal, float skyVisibility, List<HeldLight> held, double sunReach, double cellBlocks) {
            this.cellBlocks = cellBlocks;
            this.px = px;
            this.py = py;
            this.pz = pz;
            nx = DX[normal];
            ny = DY[normal];
            nz = DZ[normal];
            double cosine = nx * sun.x + ny * sun.y + nz * sun.z;
            sunlit = sun.power > 0 && cosine > 0
                && ray.castSun(scene, sun, px, py, pz, sunReach, cellBlocks) == SKY;
            colouredSun = sunlit && ray.coloured();
            shadowReach = sunlit || sun.power <= 0 || cosine <= 0 ? 0
                : cellBlocks == 1 ? ray.shadowReach() : Ray.KEEP_SHADE;
            float solar = sunlit ? (float) cosine * sun.power : 0;
            if (cosine <= 0 && sun.power > 0) solar = leafGlow(scene, sun, ray, sunReach, cellBlocks);
            float sky = sun.skyPower * skyVisibility;
            // Through stained glass the beam keeps its colour: the whole face takes what its centre's ray kept.
            solarRed = solar * sun.red * (sunlit ? ray.keptRed : 1);
            solarGreen = solar * sun.green * (sunlit ? ray.keptGreen : 1);
            solarBlue = solar * sun.blue * (sunlit ? ray.keptBlue : 1);
            skyRed = sky * sun.skyRed; skyGreen = sky * sun.skyGreen; skyBlue = sky * sun.skyBlue;
            red = solarRed + skyRed;
            green = solarGreen + skyGreen;
            blue = solarBlue + skyBlue;
            lights = scene.emitters((int) Math.floor(px), (int) Math.floor(py), (int) Math.floor(pz));
            this.held = held;
            emitter = heldEmitter = 0;
        }

        /**
         * A leaf lets part of the Sun through as scattered light, so the side of a block of leaves turned
         * from the Sun is lit by what falls on the side turned to it: the underside of a canopy glows
         * green and is not as dark as the underside of stone. The face stays a face in shade.
         */
        private float leafGlow(Scene scene, Sun sun, Ray ray, double sunReach, double cellBlocks) {
            int bx = (int) Math.floor(px - 0.5 * nx), by = (int) Math.floor(py - 0.5 * ny), bz = (int) Math.floor(pz - 0.5 * nz);
            if (scene.cell(bx, by, bz) != LEAVES) return 0;
            double ax = Math.abs(sun.x), ay = Math.abs(sun.y), az = Math.abs(sun.z);
            int fx = ax >= ay && ax >= az ? (sun.x > 0 ? 1 : -1) : 0;
            int fy = fx == 0 && ay >= az ? (sun.y > 0 ? 1 : -1) : 0;
            int fz = fx == 0 && fy == 0 ? (sun.z > 0 ? 1 : -1) : 0;
            if (ray.castSun(scene, sun, point(bx, fx), point(by, fy), point(bz, fz), sunReach, cellBlocks) != SKY) return 0;
            return LEAF_GLOW * (float) Math.max(ax, Math.max(ay, az)) * sun.power;
        }

        boolean complete() { return emitter == lights.size() && heldEmitter == held.size(); }

        boolean sunlit() { return sunlit; }
        int shadowReach() { return shadowReach; }

        /** The beam reached the face through coloured glass, see {@link #laneLit}. */
        boolean colouredSun() { return colouredSun; }

        void step(Scene scene, Ray ray) {
            if (emitter < lights.size()) {
                Emitter light = lights.get(emitter++);
                inject(scene, ray, light.x, light.y, light.z, light.red, light.green, light.blue, 144);
            } else {
                HeldLight light = held.get(heldEmitter++);
                inject(scene, ray, light.x, light.y, light.z, light.red, light.green, light.blue,
                    light.reach * light.reach);
            }
        }

        /** Both point-source types use exactly the same occlusion and falloff. */
        private void inject(Scene scene, Ray ray, double x, double y, double z,
                            float r, float g, float b, double reachSquared) {
            double dx = x - px, dy = y - py, dz = z - pz;
            double lengthSquared = dx * dx + dy * dy + dz * dz;
            double blocksSquared = lengthSquared * cellBlocks * cellBlocks;
            if (lengthSquared <= 0.0001 || blocksSquared >= reachSquared) return;
            double length = Math.sqrt(lengthSquared);
            double cosine = (nx * dx + ny * dy + nz * dz) / length;
            if (cosine <= 0) return;
            if (ray.cast(scene, px, py, pz, dx / length, dy / length, dz / length, length - 0.0001, false) != AIR) {
                return;
            }
            double range = 1 - blocksSquared / reachSquared;
            float contribution = (float) (cosine * range * range / (blocksSquared + 0.35));
            red += r * contribution;
            green += g * contribution;
            blue += b * contribution;
        }

        boolean write(float[] result, int offset) {
            boolean changed = result[offset] != red || result[offset + 1] != green || result[offset + 2] != blue;
            result[offset] = red;
            result[offset + 1] = green;
            result[offset + 2] = blue;
            return changed;
        }

        /** The beam's light, then the sky's, of what {@link #write} gave: six values. */
        void writeSources(float[] result, int offset) {
            result[offset] = solarRed; result[offset + 1] = solarGreen; result[offset + 2] = solarBlue;
            result[offset + 3] = skyRed; result[offset + 4] = skyGreen; result[offset + 5] = skyBlue;
        }
    }

    static void direct(Scene scene, Sun sun, Ray ray, double px, double py, double pz,
                       int normal, float skyVisibility, float[] result, int offset) {
        direct(scene, sun, ray, px, py, pz, normal, skyVisibility, result, offset, snapshotHeldLights(scene));
    }

    static void direct(Scene scene, Sun sun, Ray ray, double px, double py, double pz,
                       int normal, float skyVisibility, float[] result, int offset, List<HeldLight> held) {
        Primary primary = ray.primary;
        primary.begin(scene, sun, ray, px, py, pz, normal, skyVisibility, held);
        while (!primary.complete()) primary.step(scene, ray);
        primary.write(result, offset);
    }

    /** Project cosine-weighted local hemisphere coordinates onto one of the six faces. */
    static int gather(Scene scene, Ray ray, double x, double y, double z, int face,
                      double u, double v, double w, double reach) {
        if (DX[face] != 0) return ray.cast(scene, x, y, z, DX[face] * w, u, v, reach, true);
        if (DY[face] != 0) return ray.cast(scene, x, y, z, u, DY[face] * w, v, reach, true);
        return ray.cast(scene, x, y, z, u, v, DZ[face] * w, reach, true);
    }
}
