package io.github.lkjsxc.sunsunlantern.core;

import java.lang.reflect.Method;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/** Loader-independent matched worker probe. Hashes every encoded channel except the new +11 word.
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

    private static Method detail, detailRays;

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.ROOT);
        boolean enable = args.length == 1 && args[0].equals("detail");
        try {
            detail = DiffuseField.class.getMethod("sunDetail", int.class, int.class, int.class, int.class);
            detailRays = DiffuseField.class.getMethod("sunDetailRays");
        } catch (NoSuchMethodException absentOnBaseline) {
            if (enable) throw absentOnBaseline;
        }
        System.out.println("mode,tier,take,key,ticks,worker_ns,encoded_rows,encoded_bytes,primary_rays,detail_rays,mixed_faces,core_bytes,edge6_lit_subcells,edge12_lit_subcells,transport_sha256");
        for (var quality : DiffuseField.Quality.values()) {
            for (int take = -2; take < 2; take++) run(enable, quality, take);
        }
    }

    private static void run(boolean enable, DiffuseField.Quality quality, int take) throws Exception {
        var celestial = new CelestialGiKey();
        DiffuseField field = null;
        short[] image = new short[32 * 32 * 32 * WORDS];
        byte[] normalized = take < 0 ? null : new byte[image.length * 2];
        var digest = MessageDigest.getInstance("SHA-256");
        for (int key = 0; key <= KEYS; key++) {
            int ticks = 4800 + key * 120;
            celestial.update(CelestialModel.evaluate(ticks, 0, 0, 0));
            long primaryBefore = field == null ? 0 : field.primaryRays();
            long detailBefore = field == null || !enable ? 0 : (long) detailRays.invoke(field);
            long start = System.nanoTime();
            if (field == null) field = new DiffuseField(MEADOW, DOMAIN, celestial.transport(), quality);
            else field.restart(MEADOW, celestial.transport(), DirtyRegions.empty());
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
                for (int c = 0; c < 20; c++) {
                    int word = c == 11 ? 0 : Short.toUnsignedInt(image[face + c]);
                    normalized[(face + c) * 2] = (byte) word;
                    normalized[(face + c) * 2 + 1] = (byte) (word >>> 8);
                }
            }
            String hash = HexFormat.of().formatHex(digest.digest(normalized));
            long rays = enable ? (long) detailRays.invoke(field) - detailBefore : 0;
            System.out.printf("%s,%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%s%n",
                enable ? "detail" : "center", quality, take, key, ticks, ns, rows, bytes,
                field.primaryRays() - primaryBefore, rays, mixed, field.bufferBytes(), count(image, 6), count(image, 12), hash);
        }
    }

    private static int count(short[] image, int x) {
        int at = DOMAIN.face(x, 160, 7, 1) * 20;
        int word = (int) Float.float16ToFloat(image[at + 11]);
        return word == 0 ? (Float.float16ToFloat(image[at + 3]) >= 3 ? 9 : 0) : Integer.bitCount(word & 511);
    }
}
