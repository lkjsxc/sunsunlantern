package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Spill;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Support;
import io.github.lkjsxc.sunsunlantern.core.FarShadowField;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import io.github.lkjsxc.sunsunlantern.shadow.TerrainTrace.Kind;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/** Scripted strip, three chunks across with all 384 vertical blocks. No invented data beyond it. */
final class Corridor {
    static final int START = -72, END = 72;
    private static final int STONE = VoxelTransport.DIFFUSE | 0x999999;
    private static final int[] ROCK = new int[4096], EMPTY = new int[4096];
    private static final byte[] SOLID = new byte[4096];
    private static final CoarseScene.Image AIR;
    static {
        Arrays.fill(ROCK, STONE);
        Arrays.fill(SOLID, (byte) 16);
        int[] sky = new int[256];
        Arrays.fill(sky, Integer.MIN_VALUE);
        AIR = CoarseScene.airSection(1, sky).asArchived();
    }

    private final TerrainTrace out;
    private long time = 1_000_000_000;
    private final int radius;
    private Corridor(Path path, int radius) throws IOException {
        this.radius = radius;
        out = new TerrainTrace(path, () -> time += 4000);
    }

    static void record(Path path, int radius) throws IOException {
        var c = new Corridor(path, radius);
        try (var trace = c.out) {
            trace.mark(Kind.RESET, 0, 0, 0, 0);
            c.move(START);
            for (int x = START - radius; x <= START + radius; x++) c.enter(START, x);
            for (int x = START + 1; x <= END; x++) {
                c.move(x);
                c.enter(x, x + radius);
                if (x == -1) c.changes();
            }
            for (int x = END - 1; x >= START; x--) {
                c.move(x);
                c.enter(x, x - radius);
            }
            trace.mark(Kind.RESET, 0, 0, 0, 0);
            c.move(-1);
            c.enter(-1, -1);
            trace.mark(Kind.RESET, 0, 0, 0, 0);
        }
    }

    private void move(int x) {
        out.mark(Kind.MOVE, 0, x - radius, -4, -1, 2 * radius + 1, 24, 3, 0, 0, 4);
    }

    private void enter(int eye, int x) {
        time += 20_000_000;
        out.frame(0, eye * 16, 64, 0, time + 1_500_000);
        for (int z = -1; z <= 1; z++) {
            int[] tops = new int[256];
            int[] cells = new int[4096];
            byte[] flags = new byte[4096];
            for (int c = 0; c < 256; c++) {
                int h = Math.floorMod(17 * x + 3 * z + (c >> 4) + (c & 15), 11);
                tops[c] = Math.max(3, h);
                for (int y = 0; y <= tops[c]; y++) {
                    int i = c + y * 256;
                    if (h > 5 && y == 2) continue; // covered gap
                    boolean water = y > h;
                    cells[i] = water ? VoxelTransport.BLOCKER : y == h && (c & 7) == 1
                        ? VoxelTransport.INSET_TOP : STONE;
                    flags[i] = (byte) (16 | (water ? 8 : 0));
                }
            }
            var stone = new CoarseScene.Image(new ShadowVolume.TransportSection(ROCK, tops, List.of()), true, true);
            out.remember(stone.data(), SOLID);
            var surface = new CoarseScene.Image(ShadowVolume.TransportSection.pack(cells, tops, List.of()), true, true);
            out.remember(surface.data(), flags);
            for (int sy = -4; sy < 20; sy++) {
                out.write(Kind.CAPTURED, 0, x, sy, z, 0, sy < 0 ? stone : sy == 0 ? surface : AIR, null);
            }
        }
        out.mark(Kind.PUBLISH, 0, 0, 0, 0);
    }

    private void changes() {
        out.mark(Kind.REFUSED, 0, -1, 0, -1);
        out.mark(Kind.ACKNOWLEDGED, 0, -1, 0, -1);
        var lamp = new Source(-1, 17, -3, 107, 168, 93, 14, 1, true, Support.DOWN, false, Spill.POINT);
        int[] tops = new int[256];
        Arrays.fill(tops, 19);
        tops[9] = Integer.MAX_VALUE;
        int[] cells = EMPTY.clone();
        cells[9] = VoxelTransport.UNKNOWN;
        var dark = new ShadowVolume.TransportSection(cells, tops, List.of());
        var lit = dark.with(tops, List.of(lamp));
        out.write(Kind.CAPTURED, 0, -1, 1, -1, time, new CoarseScene.Image(lit, false), null);
        out.mark(Kind.UNLOAD, 0, -1, -4, -1);
        out.mark(Kind.REFUSED, 0, -1, 1, -1);
        out.mark(Kind.LOAD, 0, -1, -4, -1);
        out.write(Kind.CAPTURED, 0, -1, 1, -1, time, new CoarseScene.Image(dark, false), null);
        out.mark(Kind.REVOKED, 0, -1, 1, -1);
        out.write(Kind.CAPTURED, 0, -1, 1, -1, time, AIR, null);
        out.mark(Kind.WITHDRAWN, 0, -1, 1, -1);
        out.write(Kind.CAPTURED, 0, -1, 1, -1, 0, AIR, null);
        out.mark(Kind.PUBLISH, 0, 0, 0, 0);
        out.mark(Kind.MOVE, 1, -1, 0, -1, 1, 1, 1, 0, 0, 0);
        out.frame(1, -16, 64, 0, time + 1_500_000);
        var merged = new CoarseScene.Image(new ShadowVolume.TransportSection(EMPTY, tops,
            List.of(TerrainSection.atLevel(lamp, 1))), false, true);
        out.write(Kind.CAPTURED, 1, -1, 0, -1, time, merged, null);
        out.mark(Kind.PUBLISH, 1, 0, 0, 0);
        out.mark(Kind.CLEAR, 1, 0, 0, 0);
        out.mark(Kind.HEIGHT_WINDOW, 1, -4, -64, -4, 8);
        float[] heights = new float[4096];
        Arrays.fill(heights, FarShadowField.NONE);
        heights[7] = 85.625f;
        out.write(Kind.HEIGHT, 1, -1, -64, -1, 0, null, new TerrainProvider.HeightTile(heights, 384));
        out.mark(Kind.HEIGHT_PENDING, 1, -1, -64, -1);
        out.mark(Kind.HEIGHT_WINDOW, 1, -3, -64, -4, 8);
    }
}
