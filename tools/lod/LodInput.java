package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

/** One 32x32 block footprint, in top-down half-open runs. No DH types or calls. */
final class LodInput {
    static final int MIN = -64, MAX = 320;
    record Run(int bottom, int top, BlockState state) {}
    record Capture(int first, List<CoarseScene.Image> sections) {}

    record Pos(int x, int z) {}
    static final class Patch {
        final Run[][] blocks = new Run[1024][], merged = new Run[256][];
        int mergedColumns;
    }

    private record Material(int cell, boolean stops) {}
    private final IdentityHashMap<BlockState, Material> palette = new IdentityHashMap<>();
    private final IdentityHashMap<BlockState, Boolean> insets = new IdentityHashMap<>();

    private Material classify(BlockState state) {
        return new Material(state.isAir() ? VoxelTransport.AIR : ShadowVolume.archivedTransportMaterial(state, insets),
            Heightmap.Types.MOTION_BLOCKING.isOpaque().test(state));
    }

    // No implicit air, even above a surface. Reject a gap, double coverage or missing child.
    static boolean complete(Run[][] blocks) {
        if (blocks.length != 1024) return false;
        for (Run[] column : blocks) {
            if (column == null) return false;
            int top = MAX;
            for (Run run : column) {
                if (run == null || run.state == null || run.top <= run.bottom) return false;
                if (run.bottom >= MAX && top == MAX || run.top <= MIN && top == MIN) continue;
                if (Math.min(MAX, run.top) != top) return false;
                top = Math.max(MIN, run.bottom);
            }
            if (top != MIN) return false;
        }
        return true;
    }

    // This part is common to both inputs. Keep each block light at its own subcell position,
    // including sources whose material loses the 2x2 vote. See DhCoarseArchive.levelSources.
    static List<Source> lights(int sx, int sz, Run[][] blocks) {
        var result = new ArrayList<Source>();
        for (int x = 0; x < 32; x++) for (int z = 0; z < 32; z++) {
            var column = blocks[x + 32 * z];
            if (column == null) continue;
            for (var run : column) {
                int power = run.state.getLightEmission();
                if (power == 0) continue;
                int px = sx * 32 + x, pz = sz * 32 + z;
                for (int y = Math.max(MIN, run.bottom); y < Math.min(MAX, run.top); y++) {
                    var light = TorchSources.from(run.state, px, y, pz, power);
                    result.add(new Source(px >> 1, y >> 1, pz >> 1,
                        ((px & 1) * 256 + light.offsetX()) >> 1, ((y & 1) * 256 + light.offsetY()) >> 1,
                        ((pz & 1) * 256 + light.offsetZ()) >> 1, power, light.palette(), light.flame(),
                        light.support(), light.surface(), light.spill()));
                }
            }
        }
        return result;
    }

    // The most frequent native state, breaking ties by the first column in x,z order.
    private static BlockState vote(BlockState a, BlockState b, BlockState c, BlockState d) {
        if (a == b || a == c || a == d) return a;
        if (b == c || b == d) return b;
        return c == d ? c : a;
    }

    Capture capture(int sx, int sz, Run[][] blocks) {
        if (!complete(blocks)) return null;
        int[] tops = new int[256];
        Arrays.fill(tops, Integer.MIN_VALUE);
        int[][] cells = new int[(MAX - MIN) >> 5][];
        int lowest = Integer.MAX_VALUE;
        for (int i = 0; i < 256; i++) {
            int at = (i & 15) * 2 + (i >> 4) * 64;
            var a = blocks[at];
            var b = blocks[at + 32];
            var c = blocks[at + 1];
            var d = blocks[at + 33];
            int ia = 0, ib = 0, ic = 0, id = 0;
            // Advance directly to the next run boundary. Never construct a dense block volume.
            for (int top = MAX; top > MIN; ) {
                while (a[ia].bottom >= top) ia++;
                while (b[ib].bottom >= top) ib++;
                while (c[ic].bottom >= top) ic++;
                while (d[id].bottom >= top) id++;
                int bottom = Math.max(MIN, Math.max(Math.max(a[ia].bottom, b[ib].bottom), Math.max(c[ic].bottom, d[id].bottom)));
                var state = vote(a[ia].state, b[ib].state, c[ic].state, d[id].state);
                Material m = palette.get(state);
                if (m == null) {
                    m = classify(state);
                    palette.put(state, m);
                }
                int high = (top - 1) >> 1;
                if (m.stops && tops[i] == Integer.MIN_VALUE) {
                    tops[i] = high;
                    lowest = Math.min(lowest, high);
                }
                // Match the solver's vertical projection. Non-air wins, then the lower material.
                if (m.cell != VoxelTransport.AIR) {
                    for (int y = bottom >> 1; y <= high; y++) {
                        int section = (y >> 4) - (MIN >> 5);
                        if (cells[section] == null) cells[section] = new int[4096];
                        cells[section][i + (y & 15) * 256] = m.cell;
                    }
                }
                top = bottom;
            }
        }
        int first = lowest == Integer.MAX_VALUE ? MIN >> 5 : Math.max(MIN >> 5, (lowest >> 4) - 2);
        var lights = lights(sx, sz, blocks);
        var images = new ArrayList<CoarseScene.Image>();
        for (int y = first; y < MAX >> 5; y++) {
            int[] own = cells[y - (MIN >> 5)];
            var sources = new ArrayList<Source>();
            for (Source s : lights) if (s.y() >> 4 == y) sources.add(s);
            if (own == null && sources.isEmpty()) {
                images.add(CoarseScene.airSection(y, tops));
                continue;
            }
            sources.sort(Comparator.comparingInt(s -> (s.z() & 15) * 256 + (s.x() & 15) * 16 + (s.y() & 15)));
            var data = ShadowVolume.TransportSection.pack(own == null ? new int[4096] : own, tops, List.copyOf(sources));
            images.add(new CoarseScene.Image(data, data.anyCell(CoarseScene::receiver)));
        }
        return new Capture(first, List.copyOf(images));
    }
}
