package io.github.lkjsxc.sunsunlantern.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.HeldLight;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Scene;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;

/** Standalone, single-threaded workload; timing is descriptive, not a CI threshold. */
public final class VoxelTransportPacing {
    static final Domain START = new Domain(0, 0, 0, 32);
    static final Domain SHIFT = new Domain(8, 0, 0, 32);
    static final Sun SUN = new Sun(0, 1, 0, 1);
    static final Sun TILTED = new Sun(0.6, 0.8, 0, 1);
    static final int WALL = VoxelTransport.DIFFUSE | 0xa0a0a0;

    static final class Rooms implements Scene {
        private static final int SIZE = 48, OFFSET = 8;
        private final int[] cells = new int[SIZE * SIZE * SIZE];
        private final int[] tops = new int[SIZE * SIZE];
        private List<Emitter> lights = List.of();
        private List<HeldLight> held = List.of();

        Rooms() {
            room(3, 3, 3, 12, 12, 12);
            room(22, 3, 20, 29, 10, 27);
            shutter(false);
        }

        private void room(int x0, int y0, int z0, int x1, int y1, int z1) {
            for (int y = y0; y <= y1; y++) for (int z = z0; z <= z1; z++) for (int x = x0; x <= x1; x++) {
                if (x == x0 || x == x1 || y == y0 || y == y1 || z == z0 || z == z1) set(x, y, z, WALL);
            }
        }

        void shutter(boolean closed) { set(7, 12, 7, closed ? WALL : VoxelTransport.AIR); }

        void lights(List<Emitter> lights) { this.lights = List.copyOf(lights); }
        void held(List<HeldLight> lights) { held = lights; }

        void lamp(boolean on) {
            lights = on ? List.of(new Emitter(7.5, 5.5, 7.5, 1.4f, 0.7f, 0.25f)) : List.of();
        }

        void set(int x, int y, int z, int material) {
            int column = x + OFFSET + SIZE * (z + OFFSET);
            cells[column + SIZE * SIZE * (y + OFFSET)] = material;
            int top = SIZE - OFFSET - 1;
            while (top >= -OFFSET && cell(x, top, z) == VoxelTransport.AIR) top--;
            tops[column] = top;
        }

        @Override public int cell(int x, int y, int z) {
            x += OFFSET; y += OFFSET; z += OFFSET;
            return x < 0 || y < 0 || z < 0 || x >= SIZE || y >= SIZE || z >= SIZE
                ? VoxelTransport.AIR : cells[x + SIZE * (z + SIZE * y)];
        }

        @Override public boolean openSky(int x, int y, int z) {
            x += OFFSET; z += OFFSET;
            return x < 0 || z < 0 || x >= SIZE || z >= SIZE || y > tops[x + SIZE * z];
        }

        @Override public List<Emitter> emitters(int x, int y, int z) { return lights; }
        @Override public List<HeldLight> heldLights() { return held; }
    }

    private record Sample(long ns, long faces, long links, long primary) {}

    private static void solve(DiffuseField field, Quality quality, List<Sample> samples) {
        while (!field.complete()) {
            long faces = field.visibilityRebuilds(), links = field.visibilityRays(), primary = field.primaryRays();
            long start = System.nanoTime();
            field.advance(quality.sliceNs);
            long elapsed = System.nanoTime() - start;
            samples.add(new Sample(elapsed, field.visibilityRebuilds() - faces,
                field.visibilityRays() - links, field.primaryRays() - primary));
        }
    }

    private static void record(String name, Quality quality, DiffuseField field, List<Sample> samples, boolean print) {
        solve(field, quality, samples);
        if (!print) return;
        long[] ns = samples.stream().mapToLong(Sample::ns).sorted().toArray();
        long faces = samples.stream().mapToLong(Sample::faces).sum();
        long links = samples.stream().mapToLong(Sample::links).sum();
        long primary = samples.stream().mapToLong(Sample::primary).sum();
        System.out.printf("%s\t%s\t%d\t%.6f\t%.6f\t%.6f\t%d\t%d\t%d\t%d%n",
            quality, name, ns.length, ns[(ns.length - 1) / 2] / 1e6,
            ns[(int) Math.ceil(ns.length * 0.95) - 1] / 1e6, ns[ns.length - 1] / 1e6,
            faces, links, primary, field.bufferBytes());
    }

    private static void workload(Quality quality, boolean print) {
        var rooms = new Rooms();
        var field = new DiffuseField(rooms, START, SUN, quality);
        record("cold", quality, field, new ArrayList<>(), print);
        rooms.shutter(true);
        field.restart(rooms, SUN, new DirtyRegions().blockColumn(7, 7));
        record("close", quality, field, new ArrayList<>(), print);
        rooms.shutter(false);
        field.restart(rooms, SUN, new DirtyRegions().blockColumn(7, 7));
        record("reopen", quality, field, new ArrayList<>(), print);
        field.restart(rooms, TILTED, true);
        record("sun", quality, field, new ArrayList<>(), print);
        rooms.lamp(true);
        field.restart(rooms, TILTED, true);
        record("lamp", quality, field, new ArrayList<>(), print);
        field.recenter(rooms, SHIFT, TILTED, new DirtyRegions());
        record("recenter", quality, field, new ArrayList<>(), print);
    }

    public static void main(String[] args) {
        Locale.setDefault(Locale.ROOT);
        System.out.println("tier\tstage\tslices\tp50_ms\tp95_ms\tmax_ms\tdirty_faces\tvisibility_rays\tprimary_rays\tcore_bytes");
        for (var quality : Quality.values()) {
            workload(quality, false);
            for (int repeat = 0; repeat < 3; repeat++) workload(quality, true);
        }
    }
}
