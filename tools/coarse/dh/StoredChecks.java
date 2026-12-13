package io.github.lkjsxc.sunsunlantern.shadow;

import com.seibel.distanthorizons.core.dataObjects.fullData.sources.FullDataSourceV2;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
import com.seibel.distanthorizons.core.util.FullDataPointUtil;
import com.seibel.distanthorizons.core.wrapperInterfaces.block.IBlockStateWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IBiomeWrapper;
import io.github.lkjsxc.sunsunlantern.core.FarShadowField;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.lang.reflect.Proxy;
import java.util.function.LongFunction;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/** Pinned stored rows at a negative floor. The only fake IO is the repository lookup. */
final class StoredChecks implements LongFunction<FullDataSourceV2> {
    private static final long PARENT = DhSectionPos.encode((byte) 7, 0, 0);
    private static final long FIRST = DhSectionPos.encode((byte) 6, 0, 0);
    private static final long LAST = DhSectionPos.encode((byte) 6, 1, 1);
    private enum Child { LAST_REFUSED, FIRST_REFUSED, TORCH, EMPTY, MOVED, MALFORMED }
    private Child child = Child.LAST_REFUSED;

    private static <T> T wrapper(Class<T> type, Block block) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
            (proxy, method, args) -> switch (method.getName()) {
                case "getWrappedMcObject" -> block.defaultBlockState();
                case "isAir" -> block == Blocks.AIR;
                case "equals" -> proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                case "getSerialString", "toString" -> block.toString();
                default -> throw new IllegalStateException(method.getName());
            }));
    }

    private static int id(FullDataSourceV2 section, Block block) {
        return section.mapping.addIfNotPresentAndGetId(wrapper(IBiomeWrapper.class, Blocks.STONE),
            wrapper(IBlockStateWrapper.class, block));
    }

    private static long span(int id, int bottom, int length) {
        try {
            return FullDataPointUtil.encode(id, length, bottom, (byte) 15, (byte) 0);
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    private static void put(FullDataSourceV2 section, int x, int z, long... spans) {
        section.isEmpty = false;
        section.dataPoints[FullDataSourceV2.relativePosToIndex(x, z)] = LongArrayList.wrap(spans);
    }

    @Override public FullDataSourceV2 apply(long position) {
        // Refuse the final child after a real torch has already been accumulated from the first.
        if (position == LAST && child == Child.LAST_REFUSED || position == FIRST && child == Child.FIRST_REFUSED)
            return null;
        var source = FullDataSourceV2.createEmpty(position);
        if (position == PARENT) {
            int air = id(source, Blocks.AIR), stone = id(source, Blocks.STONE);
            for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++)
                put(source, x, z, span(air, 8, 24), span(stone, 0, 8));
        } else if (position == FIRST && child != Child.EMPTY) {
            int air = id(source, Blocks.AIR), stone = id(source, Blocks.STONE), torch = id(source, Blocks.TORCH);
            int ceiling = child == Child.MOVED ? 64 : 33;
            put(source, child == Child.MOVED ? 7 : 3, 3, span(child == Child.MALFORMED ? 99 : air, 9, ceiling - 9),
                span(torch, 8, 1), span(stone, 0, 8));
        }
        return source;
    }

    static void run() {
        var store = new StoredChecks();
        var raw = store.apply(PARENT);
        // Fluid blocks height without relying on datapack tags in this bootstrap-only fixture.
        int water = id(raw, Blocks.WATER), air = id(raw, Blocks.AIR);
        put(raw, 0, 0, span(99, 8, 24), span(water, 0, 8));
        put(raw, 1, 0, span(air, 8, 24), span(water, 0, 8));
        var tops = DhCoarseArchive.tops(raw, -32, 32);
        if (tops[0] != FarShadowField.NONE || tops[1] != 8) throw new AssertionError("raw heights");
        // Both saved ceiling-air encodings at the overworld floor. Never accept a padded
        // solid, a gap, an overlap or an arbitrary out-of-world top.
        var padded = FullDataSourceV2.createEmpty(PARENT);
        air = id(padded, Blocks.AIR);
        water = id(padded, Blocks.WATER);
        put(padded, 0, 0, span(air, 127, 258), span(water, 0, 127));
        put(padded, 1, 0, span(air, 127, 321), span(water, 0, 127));
        put(padded, 2, 0, span(water, 127, 258), span(water, 0, 127));
        put(padded, 3, 0, span(air, 127, 258), span(water, 0, 126));
        put(padded, 4, 0, span(air, 127, 321), span(water, 0, 128));
        put(padded, 5, 0, span(air, 127, 259), span(water, 0, 127));
        var sky = DhCoarseArchive.tops(padded, -64, 384);
        for (int x = 0; x < 6; x++)
            if (sky[x] != (x < 2 ? 127 : FarShadowField.NONE)) throw new AssertionError("ceiling padding " + x);
        var archive = new DhLevelArchive(1);
        var scene = new CoarseScene(1, new TerrainProvider() {
            @Override public boolean enabled() { return true; }
            @Override public Blocks blocks() { return null; }
            @Override public Level cells(int level) { return archive; }
            @Override public Heights heights(ClientLevel client) { return null; }
        });
        var bounds = new CoarseScene.Bounds(0, -1, 0, 5, 1, 1, 0, 6);
        scene.move(bounds, -1);
        var worker = archive.begin(null, bounds, (x, z, min, max) ->
            DhCoarseArchive.readLevel(store, -32, 32, 1, x, z, min, max));
        worker.backgroundDue = System.nanoTime() + 60_000_000_000L;
        worker.step();
        worker.step();
        scene.drain(Long.MAX_VALUE);
        if (worker.refused == 0 || scene.capturedAround(0, -1, 0, 0, -1, 0) ||
            !scene.capturedAround(4, -1, 0, 4, -1, 0) || scene.quiet())
            throw new AssertionError("initial refusal or independent section progress");
        store.child = Child.TORCH;
        for (int i = 0; i < 3; i++) worker.step();
        scene.drain(Long.MAX_VALUE);
        var lit = scene.publish();
        var original = lit.terrain(0, -1, 0).sources();
        if (!scene.quiet() || original.size() != 1 || original.getFirst().x() != 1)
            throw new AssertionError("missing initial minority torch");

        int refused = worker.refused;
        for (var next : new Child[]{Child.LAST_REFUSED, Child.FIRST_REFUSED, Child.EMPTY, Child.MOVED, Child.MALFORMED}) {
            store.child = next;
            worker.nextBackground = 0;
            worker.backgroundDue = System.nanoTime();
            worker.step();
            if ((next == Child.FIRST_REFUSED || next == Child.LAST_REFUSED) && archive.poll() != null)
                throw new AssertionError("published a partial parent");
            scene.drain(Long.MAX_VALUE);
            var after = scene.publish();
            var lights = after.terrain(0, -1, 0).sources();
            if (!scene.quiet() || original.getFirst().x() != 1) throw new AssertionError("lost earlier evidence");
            switch (next) {
                case FIRST_REFUSED, LAST_REFUSED -> {
                    if (worker.refused != ++refused || after != lit || lights != original)
                        throw new AssertionError("refused child erased a torch");
                }
                case EMPTY, MALFORMED -> {
                    if (!lights.isEmpty()) throw new AssertionError("invented minority light");
                }
                case MOVED -> {
                    if (lights.size() != 1 || lights.getFirst().x() != 3)
                        throw new AssertionError("updated child did not recover");
                }
                default -> throw new AssertionError();
            }
        }
        archive.clear();
    }
}
