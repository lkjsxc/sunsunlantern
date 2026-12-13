package io.github.lkjsxc.sunsunlantern.shadow;

import com.seibel.distanthorizons.api.interfaces.block.IDhApiBlockStateWrapper;
import com.seibel.distanthorizons.api.objects.data.DhApiTerrainDataPoint;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/** Opt-in pinned-adapter checks. No DH runtime is needed by the regular test suite. */
public final class ArchiveChecks {
    private static final int ROUNDS = 64;

    private static DhApiTerrainDataPoint[][][] column(int level, Block material) {
        var state = material.defaultBlockState();
        var type = IDhApiBlockStateWrapper.class;
        var wrapper = (IDhApiBlockStateWrapper) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
            (proxy, method, args) -> switch (method.getName()) {
                case "getWrappedMcObject" -> state;
                case "isAir" -> state.isAir();
                default -> throw new IllegalStateException(method.getName());
            });
        var span = DhApiTerrainDataPoint.create((byte) level, 0, 15, 0, 16 << level, wrapper, null);
        var data = new DhApiTerrainDataPoint[16][16][];
        for (var row : data) Arrays.fill(row, new DhApiTerrainDataPoint[]{span});
        return data;
    }

    private static int[][] decode(int level, CyclicBarrier start) throws Exception {
        var materials = List.of(Blocks.STONE, Blocks.DIRT);
        var input = materials.stream().map(block -> column(level, block)).toList();
        var images = new int[2][];
        for (int i = 0; i < ROUNDS; i++) {
            int index = (i + (i / 2 % 2) * level) % 2;
            int expected = ShadowVolume.archivedTransportMaterial(materials.get(index).defaultBlockState(),
                new IdentityHashMap<>());
            start.await(10, TimeUnit.SECONDS);
            var result = DhCoarseArchive.decode(input.get(index), new DhCoarseArchive.Position(0, 0),
                0, 1, level, List.of());
            var cells = result.sections().getFirst().data().cells();
            if (images[index] == null) images[index] = cells;
            if (images[index] != cells || cells.length != 4096) throw new AssertionError("uniform reuse");
            for (int cell : cells) if (cell != expected) throw new AssertionError("mutated uniform");
        }
        return images;
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        StoredChecks.run();
        Bootstrap.realStdoutPrintln("storedChecks initial-refusal unrelated torch retained empty moved malformed heights passed");
        System.setProperty("sunsunlantern.dhArchive", "false");
        var disabled = new DhTerrainProvider();
        if (disabled.blocks() != null || disabled.cells(1) != null || !disabled.residentReceivers())
            throw new AssertionError("DH archive switch");

        int[][] images;
        var start = new CyclicBarrier(2);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var blocks = workers.submit(() -> decode(0, start));
            var merged = workers.submit(() -> decode(1, start));
            images = blocks.get();
            var other = merged.get();
            if (images[0] != other[0] || images[1] != other[1] || images[0][0] == images[1][0])
                throw new AssertionError("cross-worker material identity");
        }

        // Exercise the production cap without exposing the intern pool to callers in the mod.
        var intern = DhCoarseArchive.class.getDeclaredMethod("uniform", int[].class);
        intern.setAccessible(true);
        var pool = DhCoarseArchive.class.getDeclaredField("UNIFORM");
        pool.setAccessible(true);
        for (int i = 1; i <= 80; i++) {
            var cells = new int[4096];
            Arrays.fill(cells, i);
            intern.invoke(null, cells);
        }
        if (((Map<?, ?>) pool.get(null)).size() != 64) throw new AssertionError("unbounded uniform cache");
        for (var cells : images) if (intern.invoke(null, cells.clone()) != cells) throw new AssertionError("lost image");
        Bootstrap.realStdoutPrintln("archiveChecks workers=2 decodes=" + 2 * ROUNDS + " retainedUniforms=64 passed");
    }
}
