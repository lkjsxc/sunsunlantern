package io.github.lkjsxc.sunsunlantern.core;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/** Loader-independent matched worker probe. Hashes transport and packed masks separately.
 * The process runs two warmups and two measured takes per tier. Times are local worker CPU evidence,
 * not frame times, game release latency, GPU upload counts, or hardware qualification. */
public final class SunDetailProbe {
    private static final VoxelTransport.Domain DOMAIN = new VoxelTransport.Domain(-4, 150, -4, 32);
    private static final int WORDS = 6 * DiffuseField.LAYERS * 4;
    private static final int KEYS = 36;
    private static final VoxelTransport.Scene MEADOW = new VoxelTransport.Scene() {
        public int cell(int x, int y, int z) {
            if (z < -4 || z > 19 || x < -4 || x > 19) return VoxelTransport.AIR;
            if (y == 160) return VoxelTransport.DIFFUSE | (z < 8 ? 0x7fb238 : 0xffffff);
            return y == 167 && x < 8 ? VoxelTransport.DIFFUSE | 0x707070 : VoxelTransport.AIR;
        }
        public boolean openSky(int x, int y, int z) {
            return z < -4 || z > 19 || x < -4 || x > 19 || y > (x < 8 ? 167 : 160);
        }
        public List<VoxelTransport.Emitter> emitters(int x, int y, int z) { return List.of(); }
    };

    // GiScene requests six sections from (-3,8,-3); ShadowVolume supplies
    // eight/six/eight from (-4,7,-4). Their loaded overlap ends at y=208,
    // not GiScene's nominal y=224. Unknown sections have no heightmap.
    private static final VoxelTransport.Scene CAPTURE = new VoxelTransport.Scene() {
        private boolean known(int x, int y, int z) {
            return x >= -48 && x < 48 && y >= 128 && y < 208 && z >= -48 && z < 48;
        }
        public int cell(int x, int y, int z) {
            return known(x, y, z) ? MEADOW.cell(x, y, z) : VoxelTransport.UNKNOWN;
        }
        public boolean openSky(int x, int y, int z) {
            return known(x, y, z) && MEADOW.openSky(x, y, z);
        }
        public List<VoxelTransport.Emitter> emitters(int x, int y, int z) { return List.of(); }
    };
    private static VoxelTransport.Scene scene;
    private static String sceneName;
    private static Method detail, detailRays, candidates, certified;

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.ROOT);
        if (args.length < 1 || args.length > 2
            || !List.of("center", "detail", "diagnose").contains(args[0])
            || args.length == 2 && !List.of("capture", "open").contains(args[1])) {
            throw new IllegalArgumentException("center|detail|diagnose [capture|open]");
        }
        sceneName = args.length == 2 ? args[1] : "capture";
        scene = sceneName.equals("capture") ? CAPTURE : MEADOW;
        if (args[0].equals("diagnose")) {
            diagnose();
            return;
        }
        boolean enable = args[0].equals("detail");
        try {
            detail = DiffuseField.class.getMethod("sunDetail", int.class, int.class, int.class, int.class);
            detailRays = DiffuseField.class.getMethod("sunDetailRays");
            candidates = DiffuseField.class.getMethod("sunDetailCandidates");
            certified = DiffuseField.class.getMethod("sunDetailCertified");
        } catch (NoSuchMethodException absentOnBaseline) {
            if (enable) throw absentOnBaseline;
        }
        System.out.println("mode,scene,tier,take,key,ticks,worker_ns,encoded_rows,encoded_bytes,primary_rays,detail_rays,candidate_faces,certified_faces,mixed_faces,core_bytes,edge6_lit_subcells,edge12_lit_subcells,detail_sha256,transport_sha256");
        for (var quality : DiffuseField.Quality.values()) {
            for (int take = -2; take < 2; take++) run(enable, quality, take);
        }
    }

    private static void run(boolean enable, DiffuseField.Quality quality, int take) throws Exception {
        var celestial = new CelestialGiKey();
        DiffuseField field = null;
        short[] image = new short[32 * 32 * 32 * WORDS];
        byte[] normalized = take < 0 ? null : new byte[image.length * 2];
        byte[] masks = take < 0 ? null : new byte[image.length / (DiffuseField.LAYERS * 4) * 2];
        var digest = MessageDigest.getInstance("SHA-256");
        for (int key = 0; key <= KEYS; key++) {
            int ticks = 4800 + key * 120;
            celestial.update(CelestialModel.evaluate(ticks, 0, 0, 0));
            long primaryBefore = field == null ? 0 : field.primaryRays();
            long detailBefore = field == null || !enable ? 0 : (long) detailRays.invoke(field);
            long candidatesBefore = field == null || !enable ? 0 : (long) candidates.invoke(field);
            long certifiedBefore = field == null || !enable ? 0 : (long) certified.invoke(field);
            long start = System.nanoTime();
            if (field == null) field = new DiffuseField(scene, DOMAIN, celestial.transport(), quality);
            else field.restart(scene, celestial.transport(), DirtyRegions.empty());
            if (enable) detail.invoke(field, 8, 164, 8, key % 4);
            long ns = System.nanoTime() - start;
            int rows = 0, bytes = 0;
            var passes = key == 0 ? DiffuseField.PublicationPasses.COLD : DiffuseField.PublicationPasses.WARM;
            while (!field.complete()) {
                start = System.nanoTime();
                var bands = field.advanceSparse(1_000_000_000L, passes);
                ns += System.nanoTime() - start;
                if (take < 0) continue;
                for (var band : bands) {
                    int row = (band.y() * 32 + band.z()) * 32 * WORDS;
                    System.arraycopy(band.texels(), 0, image, row, band.texels().length);
                    rows++;
                    bytes += band.texels().length * 2;
                }
            }
            if (take < 0) continue;
            int mixed = 0;
            for (int face = 0; face < image.length; face += 20) {
                if (image[face + 11] != 0) mixed++;
                int mask = Short.toUnsignedInt(image[face + 11]), maskAt = face / 20 * 2;
                masks[maskAt] = (byte) mask;
                masks[maskAt + 1] = (byte) (mask >>> 8);
                for (int c = 0; c < 20; c++) {
                    int word = c == 11 ? 0 : Short.toUnsignedInt(image[face + c]);
                    normalized[(face + c) * 2] = (byte) word;
                    normalized[(face + c) * 2 + 1] = (byte) (word >>> 8);
                }
            }
            String detailHash = HexFormat.of().formatHex(digest.digest(masks));
            String hash = HexFormat.of().formatHex(digest.digest(normalized));
            long rays = enable ? (long) detailRays.invoke(field) - detailBefore : 0;
            System.out.printf("%s,%s,%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%s,%s%n",
                enable ? "detail" : "center", sceneName, quality, take, key, ticks, ns, rows, bytes,
                field.primaryRays() - primaryBefore, rays,
                enable ? (long) candidates.invoke(field) - candidatesBefore : 0,
                enable ? (long) certified.invoke(field) - certifiedBefore : 0,
                mixed, field.bufferBytes(), count(image, 6), count(image, 12), detailHash, hash);
        }
    }

    private enum Reason { CERTIFIED, UNKNOWN_EXIT, UNKNOWN_NEIGHBOR, OCCUPANCY, SKY, RANGE_END, UNSUPPORTED }

    /** Diagnostic only: independently mirrors the certificate predicates, with
     * no counters or callbacks added to the timed production worker. Every ray
     * checks this walk's return value and certificate against SunFootprint. */
    private static final class Audit implements VoxelTransport.Scene {
        private final boolean unknownExit;
        private int axis;
        private boolean uniform;
        private Reason reason;
        Audit(boolean unknownExit) { this.unknownExit = unknownExit; }
        void begin(int normal) {
            axis = normal / 2;
            uniform = true;
            reason = Reason.CERTIFIED;
        }
        private void fail(Reason why) { uniform = false; reason = why; }
        @Override public int cell(int x, int y, int z) {
            int value = scene.cell(x, y, z);
            if (!uniform) return value;
            for (int u = -1; u <= 1; u++) for (int v = -1; v <= 1; v++) {
                if (u == 0 && v == 0) continue;
                int xx = x + (axis == 2 ? 0 : u);
                int yy = y + (axis == 0 ? 0 : axis == 1 ? v : u);
                int zz = z + (axis == 1 ? 0 : v);
                int other = scene.cell(xx, yy, zz);
                if ((value == VoxelTransport.UNKNOWN) != (other == VoxelTransport.UNKNOWN)) {
                    fail(Reason.UNKNOWN_NEIGHBOR);
                    return value;
                }
                if ((value == VoxelTransport.AIR) != (other == VoxelTransport.AIR)) {
                    fail(Reason.OCCUPANCY);
                    return value;
                }
            }
            if (value == VoxelTransport.UNKNOWN && !unknownExit) fail(Reason.UNKNOWN_EXIT);
            return value;
        }
        @Override public boolean openSky(int x, int y, int z) {
            boolean open = scene.openSky(x, y, z);
            if (uniform) for (int u = -1; u <= 1; u++) for (int v = -1; v <= 1; v++) {
                if (u == 0 && v == 0) continue;
                int xx = x + (axis == 2 ? 0 : u);
                int yy = y + (axis == 0 ? 0 : axis == 1 ? v : u);
                int zz = z + (axis == 1 ? 0 : v);
                if (scene.cell(xx, yy, zz) == VoxelTransport.UNKNOWN || scene.openSky(xx, yy, zz) != open) {
                    fail(Reason.SKY);
                    return open;
                }
            }
            return open;
        }
        @Override public List<VoxelTransport.Emitter> emitters(int x, int y, int z) { return scene.emitters(x, y, z); }
    }

    private static void diagnose() throws Exception {
        // Reflection keeps this same source compilable against f6e58ab, where
        // detail and its footprint certificate do not exist.
        var type = Class.forName("io.github.lkjsxc.sunsunlantern.core.SunFootprint");
        var constructor = type.getDeclaredConstructor();
        constructor.setAccessible(true);
        var footprint = (VoxelTransport.Scene) constructor.newInstance();
        Method begin = type.getDeclaredMethod("begin", VoxelTransport.Scene.class, int.class);
        Field uniform = type.getDeclaredField("uniform");
        Field fullCube = VoxelTransport.Ray.class.getDeclaredField("fullCubeHit");
        begin.setAccessible(true);
        uniform.setAccessible(true);
        fullCube.setAccessible(true);
        begin.invoke(footprint, CAPTURE, 1);
        footprint.cell(0, 208, 0);
        var audit = new Audit(uniform.getBoolean(footprint));
        var actualRay = new VoxelTransport.Ray();
        var auditRay = new VoxelTransport.Ray();
        System.out.println("scene,tier,key,ticks,candidate_faces,certified_faces,unknown_exit,unknown_neighbor,occupancy,sky,range_end,unsupported,expected_lane_rays");
        for (var quality : DiffuseField.Quality.values()) {
            int radius = quality == DiffuseField.Quality.FAST ? 8 : 12;
            var celestial = new CelestialGiKey();
            for (int key = 0; key <= KEYS; key++) {
                int ticks = 4800 + key * 120;
                celestial.update(CelestialModel.evaluate(ticks, 0, 0, 0));
                var sun = celestial.transport();
                long[] reasons = new long[Reason.values().length];
                for (int y = Math.max(DOMAIN.y(), 164 - radius); y <= Math.min(DOMAIN.y() + 31, 164 + radius); y++)
                    for (int z = Math.max(DOMAIN.z(), 8 - radius); z <= Math.min(DOMAIN.z() + 31, 8 + radius); z++)
                        for (int x = Math.max(DOMAIN.x(), 8 - radius); x <= Math.min(DOMAIN.x() + 31, 8 + radius); x++) {
                            if (!VoxelTransport.diffuse(scene.cell(x, y, z))) continue;
                            for (int normal = 0; normal < 6; normal++) {
                                int dx = VoxelTransport.DX[normal], dy = VoxelTransport.DY[normal], dz = VoxelTransport.DZ[normal];
                                if (!VoxelTransport.exposed(scene, x, y, z, normal)
                                    || sun.power() <= 0 || dx * sun.x() + dy * sun.y() + dz * sun.z() <= 0) continue;
                                double px = VoxelTransport.point(x, dx), py = VoxelTransport.point(y, dy), pz = VoxelTransport.point(z, dz);
                                begin.invoke(footprint, scene, normal);
                                audit.begin(normal);
                                int hit = actualRay.cast(footprint, px, py, pz, sun.x(), sun.y(), sun.z(), 56, true);
                                int audited = auditRay.cast(audit, px, py, pz, sun.x(), sun.y(), sun.z(), 56, true);
                                if (hit != audited || uniform.getBoolean(footprint) != audit.uniform) {
                                    throw new AssertionError("certificate audit disagrees at " + x + "," + y + "," + z + "/" + normal);
                                }
                                double end = dx != 0 ? px + 56 * sun.x() : dy != 0 ? py + 56 * sun.y() : pz + 56 * sun.z();
                                Reason why = hit != VoxelTransport.SKY && !fullCube.getBoolean(actualRay) ? Reason.UNSUPPORTED
                                    : Math.abs(end - Math.rint(end)) <= 1e-8 + 4 * Math.ulp(end) ? Reason.RANGE_END : audit.reason;
                                reasons[why.ordinal()]++;
                            }
                        }
                long count = java.util.Arrays.stream(reasons).sum();
                long certifiedCount = reasons[Reason.CERTIFIED.ordinal()];
                long lanes = 8 * (count - certifiedCount - reasons[Reason.UNSUPPORTED.ordinal()]);
                System.out.printf("%s,%s,%d,%d,%d", sceneName, quality, key, ticks, count);
                for (long value : reasons) System.out.print("," + value);
                System.out.println("," + lanes);
            }
        }
    }

    private static int count(short[] image, int x) {
        int at = DOMAIN.face(x, 160, 7, 1) * 20;
        int word = (int) Float.float16ToFloat(image[at + 11]);
        return word == 0 ? (Float.float16ToFloat(image[at + 3]) >= 3 ? 9 : 0) : Integer.bitCount(word & 511);
    }
}
