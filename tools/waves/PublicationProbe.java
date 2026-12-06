package io.github.lkjsxc.sunsunlantern.core;

import java.util.Arrays;
import java.util.List;

/**
 * Replays the production solver and accepted publication spans without Minecraft.
 * One observation is one worker advance. The deterministic clock counts work,
 * not nanoseconds; no result from this program is a frame or latency measurement.
 */
public final class PublicationProbe {
    private static final int SIDE = 16;
    private static final int STONE = VoxelTransport.DIFFUSE | 0x707070;
    private static final int GRASS = VoxelTransport.DIFFUSE | 0x7fb238;
    private static final int CONCRETE = VoxelTransport.DIFFUSE | 0xffffff;
    private static final VoxelTransport.Domain DOMAIN = new VoxelTransport.Domain(-4, 150, -4, 32);

    private static final class Meadow implements VoxelTransport.Scene {
        @Override public int cell(int x, int y, int z) {
            if (z < -4 || z > 19 || x < -4 || x > 19) return VoxelTransport.AIR;
            if (y == 160) return z < 8 ? GRASS : CONCRETE;
            return y == 167 && x < 8 ? STONE : VoxelTransport.AIR;
        }

        @Override public boolean openSky(int x, int y, int z) {
            return z < -4 || z > 19 || x < -4 || x > 19 || y > (x < 8 ? 167 : 160);
        }

        @Override public List<VoxelTransport.Emitter> emitters(int x, int y, int z) {
            return List.of();
        }
    }

    private static final class Grid {
        final double[] light = new double[SIDE * SIDE];
        final double[] largest = new double[light.length];
        final double[] initial = new double[light.length];
        final int[] first = new int[light.length];
        int maxBytes;

        void begin() {
            System.arraycopy(light, 0, initial, 0, light.length);
            Arrays.fill(first, -1);
            Arrays.fill(largest, 0);
            maxBytes = 0;
        }

        void accept(int x, int z, int advance, short[] texels, int offset) {
            if (x < 0 || x >= SIDE || z < 0 || z >= SIDE) return;
            int i = z * SIDE + x;
            int base = (offset * 6 + 1) * DiffuseField.LAYERS * 4;
            double next = 0.2126 * Float.float16ToFloat(texels[base])
                        + 0.7152 * Float.float16ToFloat(texels[base + 1])
                        + 0.0722 * Float.float16ToFloat(texels[base + 2]);
            if (next == light[i]) return;
            if (first[i] < 0) first[i] = advance;
            largest[i] = Math.max(largest[i], Math.abs(next - light[i]));
            light[i] = next;
        }
    }

    public static void main(String[] args) {
        var scene = new Meadow();
        var key = new CelestialGiKey();
        key.update(CelestialModel.evaluate(4800, 0, 0, 0));
        var oldSun = key.transport();
        key.update(CelestialModel.evaluate(4920, 0, 0, 0));
        var newSun = key.transport();
        System.out.println("tier,event,x,y,z,initial,final,first_advance,largest_delta,advances,max_bytes");
        for (var quality : DiffuseField.Quality.values()) {
            var publication = new GiPublication(DOMAIN.size());
            publication.domain(DOMAIN);
            var field = new DiffuseField(scene, DOMAIN, oldSun, quality);
            var grid = new Grid();
            observe("join", quality, field, publication, grid);
            publication.sourceChanged(1L);
            field.restart(scene, newSun, true);
            observe("sun_step", quality, field, publication, grid);
        }
    }

    private static void observe(String event, DiffuseField.Quality quality, DiffuseField field,
                                GiPublication publication, Grid grid) {
        var ticket = publication.solve(true);
        grid.begin();
        int advance = 0;
        int[] clock = {0};
        while (!field.complete()) {
            final int n = ++advance;
            int cells = 0;
            // Work counts make runs reproducible even on a loaded host.
            for (var band : field.advance(quality == DiffuseField.Quality.FAST ? 2000 : 4000, () -> ++clock[0])) {
                int z = DOMAIN.z() + band.z(), y = DOMAIN.y() + band.y();
                cells += publication.publish(ticket, band.y(), band.z(), band.sweep(), 1L, band::lit,
                    (start, atlasX, atlasY, width) -> {
                        if (y != 160) return;
                        for (int dx = 0; dx < width; dx++) {
                            grid.accept(DOMAIN.x() + start + dx, z, n, band.texels(), start + dx);
                        }
                    });
            }
            grid.maxBytes = Math.max(grid.maxBytes, cells * 6 * DiffuseField.LAYERS * 8);
        }
        for (int i = 0; i < grid.light.length; i++) {
            System.out.println(quality + "," + event + "," + i % SIDE + ",160," + i / SIDE + ","
                + grid.initial[i] + "," + grid.light[i] + "," + grid.first[i] + ","
                + grid.largest[i] + "," + advance + "," + grid.maxBytes);
        }
    }
}
