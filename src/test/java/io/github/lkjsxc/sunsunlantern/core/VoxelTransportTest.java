package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.VoxelReference.Face;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.HeldLight;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Scene;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

final class VoxelTransportTest {
    private static final Sun SUN = new Sun(Math.sin(Math.PI / 8), Math.cos(Math.PI / 8), 0, 1);
    private static final Sun DARK = new Sun(0, 1, 0, 0);
    private static final List<Face> RECEIVERS =
        List.of(new Face(9, 5, 6, 1), new Face(9, 5, 7, 1), new Face(9, 5, 8, 1),
            new Face(10, 5, 6, 1), new Face(10, 5, 7, 1), new Face(10, 5, 8, 1),
            new Face(11, 5, 6, 1), new Face(11, 5, 7, 1), new Face(11, 5, 8, 1));
    private static final List<Face> CORNER = List.of(new Face(11, 5, 6, 1), new Face(11, 5, 7, 1),
        new Face(12, 5, 6, 1), new Face(12, 5, 7, 1));
    private static final List<Face> WITNESS = List.of(new Face(18, 5, 7, 1), new Face(18, 5, 8, 1));
    private static final Domain DOMAIN = new Domain(0, 0, 0, 24);

    @Test void coloredMultiBounceFollowsIndependentReference() throws Exception {
        var room = new Rooms();
        var reference = new VoxelReference(room, SUN).converge(RECEIVERS, 65_536);
        assertTrue(reference.relativeChange() < 0.02);
        assertTrue(reference.incident()[3] > reference.incident()[4]);
        assertTrue(reference.incident()[6] > 0);
        var field = solve(room, SUN);
        var measured = mean(field, RECEIVERS);
        assertTrue(measured[3] > measured[4]);
        assertTrue(measured[6] > 0);
        assertTrue(vectorError(measured, reference.incident()) < 0.50);
        room.fill(5, 6, 5, 5, 8, 10, VoxelTransport.DIFFUSE | 0x565656);
        var neutral = mean(solve(room, SUN), RECEIVERS);
        assertTrue(measured[3] - measured[4] > neutral[3] - neutral[4]);
    }

    @Test void isolatedRoomAndClosedShutterReceiveNoTransport() throws Exception {
        var room = new Rooms();
        var open = solve(room, SUN);
        assertArrayEquals(new double[9], mean(open, WITNESS));
        room.shutter(VoxelTransport.DIFFUSE | 0x707070);
        var closed = solve(room, SUN);
        assertArrayEquals(new double[9], mean(closed, WITNESS));
        assertArrayEquals(new double[9], mean(closed, RECEIVERS));
        room.shutter(VoxelTransport.AIR);
        assertArrayEquals(mean(open, RECEIVERS), mean(solve(room, SUN), RECEIVERS));
    }

    @Test void lampTransportInDarkRoomClearsOnEdit() throws Exception {
        var room = new Rooms();
        room.fill(6, 10, 5, 7, 10, 10, VoxelTransport.DIFFUSE | 0x707070);
        room.lights = List.of(torch(false));
        var reference = new VoxelReference(room, DARK).converge(RECEIVERS, 65_536);
        assertTrue(reference.relativeChange() < 0.02);
        var field = solve(room, DARK);
        var lamp = mean(field, RECEIVERS);
        assertTrue(lamp[0] > lamp[1] && lamp[3] > lamp[4] && lamp[6] > lamp[7]);
        room.shutter(VoxelTransport.DIFFUSE | 0x707070);
        field.restart(room, DARK, false);
        while (!field.complete()) field.advance(1_500_000);
        assertArrayEquals(new double[9], mean(field, RECEIVERS));
        room.shutter(VoxelTransport.AIR);
        field.restart(room, DARK, false);
        while (!field.complete()) field.advance(1_500_000);
        assertArrayEquals(lamp, mean(field, RECEIVERS));
        room.lights = List.of();
        field.restart(room, DARK, true);
        while (!field.complete()) field.advance(1_500_000);
        assertArrayEquals(new double[9], mean(field, RECEIVERS));
    }

    @Test void lampReachesReceiverWithoutDirectVisibilityAroundCorner() throws Exception {
        var room = new Rooms();
        corner(room);
        room.lights = List.of(torch(false));
        var warmReference = new VoxelReference(room, DARK).converge(CORNER, 65_536);
        var warm = mean(solve(room, DARK), CORNER);
        assertArrayEquals(new double[3], Arrays.copyOf(warm, 3));
        assertTrue(warmReference.relativeChange() < 0.02);
        assertTrue(warmReference.incident()[6] > 0 && warm[6] > 0);
        room.lights = List.of(torch(true));
        var neutral = mean(solve(room, DARK), CORNER);
        assertTrue(warm[3] + warm[6] - warm[4] - warm[7] > neutral[3] + neutral[6] - neutral[4] - neutral[7]);
    }

    private static void corner(Rooms room) {
        room.fill(6, 10, 5, 7, 10, 10, VoxelTransport.DIFFUSE | 0x707070);
        room.fill(10, 6, 5, 10, 9, 8, VoxelTransport.DIFFUSE | 0x707070);
    }

    private static Emitter torch(boolean neutral) {
        float power = 2.2f * 14 / 15;
        if (neutral) {
            float luma = power * (0.2126f + 0.53f * 0.7152f + 0.20f * 0.0722f);
            return new Emitter(6.5, 6.65625, 7.5, luma, luma, luma);
        }
        return new Emitter(6.5, 6.65625, 7.5, power, power * 0.53f, power * 0.2f);
    }

    @Test void sunlightAndTorchAddInTheSameCacheAtBothQualityTiers() throws Exception {
        for (var quality : Quality.values()) {
            var room = new Rooms();
            double[] sunlight = mean(solve(room, SUN, quality), RECEIVERS);
            room.lights = List.of(torch(false));
            double[] torchlight = mean(solve(room, DARK, quality), RECEIVERS);
            var mixed = solve(room, SUN, quality);
            double[] together = mean(mixed, RECEIVERS);
            for (int channel = 0; channel < together.length; channel++) {
                assertEquals(sunlight[channel] + torchlight[channel], together[channel], 3e-8);
            }
            assertArrayEquals(new double[9], mean(mixed, WITNESS));
            room.shutter(VoxelTransport.DIFFUSE | 0x707070);
            mixed.restart(room, SUN, false);
            while (!mixed.complete()) mixed.advance(quality.sliceNs);
            assertArrayEquals(new double[9], mean(mixed, RECEIVERS));
            assertArrayEquals(new double[9], mean(mixed, WITNESS));
        }
    }

    @Test void sunlightPlacedAndTwoHeldSourcesAddAtBothTiersAndRespectShutter() throws Exception {
        for (var quality : Quality.values()) {
            var room = new Rooms();
            double[] sun = mean(solve(room, SUN, quality), RECEIVERS);
            room.lights = List.of(torch(false));
            double[] placed = mean(solve(room, DARK, quality), RECEIVERS);
            room.lights = List.of();
            room.held = List.of(new HeldLight(6.5, 6.65625, 7.5, 0.75f, 0.4f, 0.15f, 12),
                new HeldLight(7.0, 6.5, 8.5, 0.18f, 0.4f, 0.65f, 8));
            var heldField = solve(room, DARK, quality);
            double[] held = mean(heldField, RECEIVERS);
            assertTrue(held[0] > 0 && held[3] > 0 && held[6] > 0);
            if (quality == Quality.FULL) {
                var reference = new VoxelReference(room, DARK).converge(RECEIVERS, 65_536);
                assertTrue(reference.relativeChange() < 0.02);
                assertTrue(vectorError(held, reference.incident()) < 0.5);
            }
            long links = heldField.visibilityRebuilds(), rays = heldField.visibilityRays();
            room.lights = List.of(torch(false));
            heldField.restart(room, SUN, true);
            while (!heldField.complete()) heldField.advance(quality.sliceNs);
            double[] mixed = mean(heldField, RECEIVERS);
            double maxError = 0;
            for (int c = 0; c < mixed.length; c++) {
                double sum = sun[c] + placed[c] + held[c];
                maxError = Math.max(maxError, Math.abs(sum - mixed[c]));
                assertEquals(sum, mixed[c], 3e-8);
            }
            System.out.printf(Locale.ROOT, "%s held+placed+sun maximum patch additivity residual %.12g%n", quality, maxError);
            assertEquals(links, heldField.visibilityRebuilds());
            assertEquals(rays, heldField.visibilityRays());
            assertArrayEquals(new double[9], mean(heldField, WITNESS));
            room.shutter(VoxelTransport.DIFFUSE | 0x707070);
            heldField.restart(room, SUN, new DirtyRegions().blockColumn(8, 7));
            while (!heldField.complete()) heldField.advance(quality.sliceNs);
            assertArrayEquals(new double[9], mean(heldField, RECEIVERS));
            assertArrayEquals(new double[9], mean(heldField, WITNESS));
            System.out.printf("%s mixed closed shutter and sealed witness %s / %s%n",
                quality, Arrays.toString(mean(heldField, RECEIVERS)), Arrays.toString(mean(heldField, WITNESS)));
        }
    }

    @Test void voxelCornerAndUnknownCellsDoNotTransmit() {
        var ray = new VoxelTransport.Ray();
        Scene scene = new Scene() {
            public int cell(int x, int y, int z) {
                return x == 1 && z == 0 ? VoxelTransport.BLOCKER
                    : x > 1 ? VoxelTransport.UNKNOWN : VoxelTransport.AIR;
            }
            public boolean openSky(int x, int y, int z) { return false; }
            public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        assertEquals(VoxelTransport.OCCLUDED, ray.cast(scene, 0.5, 0.5, 0.5, 1, 0, 1, 2, false));
        assertEquals(VoxelTransport.OCCLUDED, ray.cast(scene, 0.5, 0.5, 1.5, 1, 0, 0, 4, true));
    }

    private static DiffuseField solve(Rooms room, Sun sun) {
        return solve(room, sun, Quality.FULL);
    }

    private static DiffuseField solve(Rooms room, Sun sun, Quality quality) {
        var field = new DiffuseField(room, DOMAIN, sun, quality);
        while (!field.complete()) field.advance(quality.sliceNs);
        return field;
    }

    private static double[] mean(DiffuseField field, List<Face> faces) {
        double[] mean = new double[9];
        for (Face f : faces) {
            var value = field.incident(f.x(), f.y(), f.z(), f.normal());
            for (int c = 0; c < 9; c++) mean[c] += value[c] / (double) faces.size();
        }
        return mean;
    }

    private static double vectorError(double[] got, double[] expected) {
        double error = 0, energy = 0;
        for (int c = 0; c < got.length; c++) {
            error += Math.pow(got[c] - expected[c], 2);
            energy += expected[c] * expected[c];
        }
        return Math.sqrt(error / energy);
    }

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.ROOT);
        boolean metrics = Arrays.asList(args).contains("--metrics");
        if (metrics) {
            System.out.println("condition\ttier\trepeat\tvector_error\tindirect_angle_deg\tref_samples\tslices\tp50_ms\tp95_ms\tmax_ms\tdirty_faces\themisphere_rays\tprimary_rays\tcore_bytes");
        } else System.out.println("condition\tsweep\tworker_calls\tvector_error\trelative_change\treference_samples\tdirect_RGB\tbounce1_RGB\tbounce2+_RGB\tbounce_R_G\tcore_bytes");
        for (String condition : List.of("sun_open", "sun_neutral", "sun_gray_world", "sun_shut", "sealed", "torch_open", "torch_shut", "torch_off", "torch_corner", "torch_corner_neutral")) {
            var room = new Rooms();
            if (condition.equals("sun_neutral")) room.fill(5, 6, 5, 5, 8, 10, VoxelTransport.DIFFUSE | 0x565656);
            if (condition.equals("sun_gray_world")) room.fill(5, 6, 5, 5, 8, 10, VoxelTransport.DIFFUSE | 0x4c4c4c);
            if (condition.endsWith("_shut")) room.shutter(VoxelTransport.DIFFUSE | 0x707070);
            boolean warm = condition.startsWith("torch");
            if (warm) room.fill(6, 10, 5, 7, 10, 10, VoxelTransport.DIFFUSE | 0x707070);
            boolean aroundCorner = condition.startsWith("torch_corner");
            if (aroundCorner) corner(room);
            if (warm && !condition.equals("torch_off")) {
                room.lights = List.of(torch(condition.endsWith("_neutral")));
            }
            Sun sun = warm ? DARK : SUN;
            List<Face> faces = condition.equals("sealed") ? WITNESS : aroundCorner ? CORNER : RECEIVERS;
            var reference = new VoxelReference(room, sun).converge(faces, 65_536);
            if (metrics) {
                for (var quality : Quality.values()) {
                    measureReference(condition, room, sun, faces, reference, quality, -1);
                    for (int repeat = 0; repeat < 3; repeat++) {
                        measureReference(condition, room, sun, faces, reference, quality, repeat);
                    }
                }
                continue;
            }
            print(condition, "reference", 0, reference, reference.incident(), 0);
            var field = new DiffuseField(room, DOMAIN, sun);
            int calls = 0, lastSweep = 0;
            while (!field.complete()) {
                field.advance(1_500_000);
                calls++;
                if (calls <= 32 && Integer.bitCount(calls) == 1) {
                    print(condition, "update-" + calls, calls, reference, mean(field, faces), 0);
                }
                if (lastSweep != field.completedSweeps()) {
                    lastSweep = field.completedSweeps();
                    print(condition, Integer.toString(lastSweep), calls, reference, mean(field, faces), field.bufferBytes());
                }
            }
            var fast = new DiffuseField(room, DOMAIN, sun, Quality.FAST);
            int fastCalls = 0;
            while (!fast.complete()) {
                fast.advance(Quality.FAST.sliceNs);
                fastCalls++;
            }
            print(condition, "fast-final", fastCalls, reference, mean(fast, faces), fast.bufferBytes());
            var volume = room.legacyVolume();
            byte[] legacyColor = new byte[24 * 24 * 24 * 12];
            byte[] coords = SunBounce.calculate(volume, legacyColor);
            double lift = 0, rg = 0;
            for (Face f : faces) {
                int i = DOMAIN.face(f.x(), f.y(), f.z(), f.normal());
                lift += Byte.toUnsignedInt(coords[i]) / (double) faces.size();
                rg += legacyColor[2*i] / (double) faces.size();
            }
            System.err.printf("%s\talpha24_mean_sky_coordinate_lift=%.6f\talpha24_mean_signed_rg_code=%.6f%n", condition, lift, rg);
        }
    }

    /** Standalone fixed-workload comparison. Excludes capture, field construction,
     * the independent Monte Carlo solve and per-slice statistics bookkeeping. */
    private static void measureReference(String condition, Rooms room, Sun sun, List<Face> faces,
                                         VoxelReference.Patch reference, Quality quality, int repeat) {
        var field = new DiffuseField(room, DOMAIN, sun, quality);
        var times = new java.util.ArrayList<Long>();
        while (!field.complete()) {
            long start = System.nanoTime();
            field.advance(quality.sliceNs);
            times.add(System.nanoTime() - start);
        }
        if (repeat < 0) return;
        double[] value = mean(field, faces);
        double error = vectorError(value, reference.incident());
        double angle = indirectAngle(value, reference.incident());
        long[] ns = times.stream().mapToLong(Long::longValue).sorted().toArray();
        System.out.printf(Locale.ROOT,
            "%s\t%s\t%d\t%.9f\t%.9f\t%d\t%d\t%.6f\t%.6f\t%.6f\t%d\t%d\t%d\t%d%n",
            condition, quality, repeat, Double.isNaN(error) ? 0 : error, angle, reference.samples(), ns.length,
            ns[(ns.length - 1) / 2] / 1e6, ns[(int) Math.ceil(ns.length * .95) - 1] / 1e6, ns[ns.length - 1] / 1e6,
            field.visibilityRebuilds(), field.visibilityRays(), field.primaryRays(), field.bufferBytes());
    }

    private static double indirectAngle(double[] a, double[] b) {
        double ax = a[3] + a[6], ay = a[4] + a[7], az = a[5] + a[8];
        double bx = b[3] + b[6], by = b[4] + b[7], bz = b[5] + b[8];
        if (ax == 0 && ay == 0 && az == 0 || bx == 0 && by == 0 && bz == 0) return Double.NaN;
        double cx = ay*bz - az*by, cy = az*bx - ax*bz, cz = ax*by - ay*bx;
        return Math.toDegrees(Math.atan2(Math.sqrt(cx*cx + cy*cy + cz*cz), ax*bx + ay*by + az*bz));
    }

    private static void print(String condition, String sweep, int calls, VoxelReference.Patch reference, double[] data, long bytes) {
        double error = vectorError(data, reference.incident());
        System.out.printf("%s\t%s\t%d\t%.6f\t%.6f\t%d\t%s\t%s\t%s\t%.6f\t%d%n", condition, sweep, calls,
            Double.isNaN(error) ? 0 : error, reference.relativeChange(), reference.samples(),
            Arrays.toString(Arrays.copyOfRange(data, 0, 3)), Arrays.toString(Arrays.copyOfRange(data, 3, 6)),
            Arrays.toString(Arrays.copyOfRange(data, 6, 9)), data[3] + data[6] - data[4] - data[7], bytes);
    }

    private static final class Rooms implements Scene {
        private final int[] cells = new int[24 * 24 * 24];
        private final int[] tops = new int[24 * 24];
        private List<Emitter> lights = List.of();
        private List<HeldLight> held = List.of();

        Rooms() throws Exception {
            try (var stream = VoxelTransportTest.class.getResourceAsStream("/transport/rooms.tsv");
                 var file = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                for (String line; (line = file.readLine()) != null;) {
                    if (line.startsWith("#")) continue;
                    String[] words = line.trim().split("\\s+");
                    int[] region = Arrays.stream(words, 3, 9).mapToInt(Integer::parseInt).toArray();
                    int material = words[1].equals("air") ? 0 : VoxelTransport.DIFFUSE | Integer.parseInt(words[2], 16);
                    fill(region[0], region[1], region[2], region[3], region[4], region[5], material);
                }
            }
        }

        void shutter(int material) {
            fill(8, 6, 5, 8, 9, 10, material);
        }

        void fill(int x0, int y0, int z0, int x1, int y1, int z1, int material) {
            for (int z = z0; z <= z1; z++) {
                for (int x = x0; x <= x1; x++) {
                    for (int y = y0; y <= y1; y++) cells[index(x, y, z)] = material;
                    int y = 23;
                    while (y >= 0 && cell(x, y, z) == 0) y--;
                    tops[x + 24 * z] = y;
                }
            }
        }

        private static int index(int x, int y, int z) { return x + 24 * (z + 24 * y); }

        @Override public int cell(int x, int y, int z) {
            return x < 0 || y < 0 || z < 0 || x >= 24 || y >= 24 || z >= 24 ? VoxelTransport.AIR : cells[index(x, y, z)];
        }

        @Override public boolean openSky(int x, int y, int z) {
            return x < 0 || z < 0 || x >= 24 || z >= 24 ? y > 10 : y > tops[x + 24 * z];
        }

        @Override public List<Emitter> emitters(int x, int y, int z) { return lights; }
        @Override public List<HeldLight> heldLights() { return held; }

        VoxelVolume legacyVolume() {
            var volume = new VoxelVolume(24, 24, 24, true);
            for (int z = 0; z < 24; z++) {
                for (int x = -36; x < 60; x++) {
                    volume.setHighestBlock(x, z, x < 0 || x >= 24 ? -1 : tops[x + 24 * z]);
                    if (x < 0 || x >= 24) continue;
                    for (int y = 0; y < 24; y++) {
                        int material = cell(x, y, z);
                        volume.set(x, y, z, material == 0 ? VoxelVolume.AIR : VoxelVolume.OPAQUE);
                        volume.setReflectance(x, y, z, material == 0 ? 0 : material | 0xff000000);
                    }
                }
            }
            return volume;
        }
    }
}
