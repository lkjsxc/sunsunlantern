package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

/** Offline, single-threaded replay of section capture. No level, client or renderer. */
public final class CaptureReplay {
    // The startup agent only supplies the running VM's shallow object sizes.
    private static Instrumentation sizes;
    public static void premain(String options, Instrumentation instrumentation) { sizes = instrumentation; }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        String control = new CaptureReplay(null).run();
        var measured = new Meter();
        String observed = new CaptureReplay(measured).run();
        check(control.equals(observed), "geometry changed with counting enabled");
        Bootstrap.realStdoutPrintln("capture\tcontrol_sha256\t" + control);
        Bootstrap.realStdoutPrintln("capture\tmeasured_sha256\t" + observed);
    }

    // Keep access to the private capture path here so no benchmark hooks ship in the mod.
    private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private final CoarseScene scene = new CoarseScene();
    private final Field active = field(CoarseScene.class, "capture");
    private final Constructor<?> construct = active.getType().getDeclaredConstructor(
        int.class, int.class, int.class, int.class, LevelChunkSection.class, int[].class, IdentityHashMap.class);
    private final Method advance = active.getType().getDeclaredMethod("advance", ClientLevel.class, long.class);
    private final Method finish = active.getType().getDeclaredMethod("finish", Map.class);
    private final Map<?, ?> shared = (Map<?, ?>) field(CoarseScene.class, "uniformCells").get(scene);
    private final IdentityHashMap<BlockState, Integer> materials = new IdentityHashMap<>();
    private final MessageDigest geometry = MessageDigest.getInstance("SHA-256");
    // One section coordinate, then a receiver flag and nine bytes per voxel for each column.
    private final ByteBuffer data = ByteBuffer.allocate(4 + 6 * (1 + 4096 * 9));
    private final Meter meter;
    private CoarseScene.Snapshot held;
    private CoarseScene.Witness witness;
    private int left;

    // Predecode synthetic materials. Section reads, source extraction, packing and publication are real.
    private final LevelChunkSection uniform = section(Blocks.STONE.defaultBlockState());
    private final LevelChunkSection mixed = section(Blocks.AIR.defaultBlockState());
    private final LevelChunkSection raw = section(Blocks.STONE.defaultBlockState());

    private static LevelChunkSection section(BlockState fill) {
        return new LevelChunkSection(new PalettedContainer<>(fill, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)), null);
    }

    private CaptureReplay(Meter meter) throws Exception {
        this.meter = meter;
        construct.setAccessible(true);
        advance.setAccessible(true);
        finish.setAccessible(true);
        materials.put(Blocks.STONE.defaultBlockState(), VoxelTransport.DIFFUSE | 0x888888);
        materials.put(Blocks.AIR.defaultBlockState(), VoxelTransport.AIR);
        materials.put(Blocks.TORCH.defaultBlockState(), VoxelTransport.AIR);
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++)
            mixed.setBlockState(x, 0, z, Blocks.STONE.defaultBlockState());
        mixed.setBlockState(7, 1, 4, Blocks.TORCH.defaultBlockState());
        // 256 additional materials plus stone force the unpacked fallback.
        int n = 0;
        for (var state : Block.BLOCK_STATE_REGISTRY) {
            if (state.isAir() || state.getLightEmission() != 0 || materials.containsKey(state)) continue;
            materials.put(state, VoxelTransport.DIFFUSE | n);
            raw.setBlockState(n & 15, 0, n >> 4, state);
            if (++n == 256) break;
        }
        check(n == 256, "insufficient fixture states");
    }

    private void move(int x) {
        left = x;
        scene.move(new CoarseScene.Bounds(x, 0, 0, 6, 1, 1), 0);
    }

    private void read(int column, boolean interrupt) throws Exception {
        int x = left + column, kind = x % 6;
        int[] tops = new int[256];
        if (kind == 5) {
            Arrays.fill(tops, -1);
            scene.set(column, 0, CoarseScene.airSection(0, tops));
            return;
        }
        LevelChunkSection input = kind < 2 ? raw : kind < 4 ? uniform : mixed;
        if (input != mixed) Arrays.fill(tops, 15);
        check(active.get(scene) == null, "an earlier capture is still active");
        Object capture = construct.newInstance(column, x, 0, 0, input, tops, materials);
        active.set(scene, capture);
        if (meter != null) meter.created(capture);
        // A fixed expired deadline leaves an in-flight array for move() to abandon.
        boolean complete = (boolean) advance.invoke(capture, null, interrupt ? Long.MIN_VALUE : Long.MAX_VALUE);
        check(complete != interrupt, "unexpected capture progress");
        if (interrupt) return;
        var image = (CoarseScene.Image) finish.invoke(capture, shared);
        check(image.data().packed() == (input == mixed), "unexpected packing");
        scene.set(column, 0, image);
        active.set(scene, null);
    }

    private void publish(int firstColumn) throws Exception {
        for (int i = firstColumn; i < 6; i++) read(i, false);
        var snapshot = scene.publish();
        check(snapshot.sectionX() == left && snapshot.receiverSections() == 5, "published bounds or receiver count");
        geometry.update(encode(snapshot));
    }

    private ByteBuffer encode(CoarseScene.Snapshot snapshot) {
        int start = snapshot.sectionX();
        check(snapshot.emission((start + Math.floorMod(4 - start, 6)) * 16 + 7, 1, 4) > 0, "lost torch");
        // Hash every bounded cell, height test, source emission and section receiver flag in order.
        data.clear().putInt(start);
        for (int sx = start; sx < start + 6; sx++) {
            data.put((byte) (snapshot.hasReceivers(sx, 0, 0, sx, 0, 0) ? 1 : 0));
            for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = sx * 16; x < sx * 16 + 16; x++) {
                data.putInt(snapshot.cell(x, y, z)).putInt(snapshot.emission(x, y, z));
                data.put((byte) (snapshot.openSky(x, y, z) ? 1 : 0));
            }
        }
        return data.flip();
    }

    private String run() throws Exception {
        move(0);
        publish(0);
        held = scene.snapshot();
        byte[] original = data.array().clone();
        witness = held.witness(0, 0, 0, 0);
        sample("capture", 5, 3);
        publish(0);
        check(scene.snapshot() == held, "unchanged recapture replaced geometry");
        sample("recapture", 5, 3);
        read(0, true);
        sample("pending", 1, 4);
        move(2);
        publish(4);
        check(Arrays.equals(original, encode(held).array()), "moving changed the held snapshot");
        sample("move", 2, 5);
        held = null;
        sample("drop_snapshot", 0, 4);
        witness = null;
        sample("drop_witness", 0, 3);
        for (int i = 0; i < 96; i++) {
            move(left + 2);
            publish(4);
        }
        sample("slide", 160, 3);
        move(left + 6);
        scene.publish();
        sample("cache_only", 0, 1);
        scene.clear();
        sample("clear", 0, 0);
        return HexFormat.of().formatHex(geometry.digest());
    }

    private void sample(String phase, int expectedNew, int expectedOwned) throws Exception {
        if (meter == null) return;
        meter.sample(phase, expectedNew, expectedOwned, scene, active.get(scene), shared, held, witness);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static final class Meter {
        // Arrays use identity equality. Weak keys keep the meter from extending an array's lifetime.
        private final Map<int[], Long> allocated = new WeakHashMap<>();
        private long count, bytes, lastCount, lastBytes;

        Meter() {
            Bootstrap.realStdoutPrintln("capture\tphase\tnew_arrays\tnew_bytes\ttotal_arrays\ttotal_bytes\towned_arrays\towned_bytes");
        }

        void created(Object capture) throws Exception {
            int[] cells = (int[]) field(capture.getClass(), "cells").get(capture);
            check(cells.length == 4096, "unexpected section size");
            long size = sizes.getObjectSize(cells);
            if (allocated.putIfAbsent(cells, size) == null) {
                count++;
                bytes += size;
            }
        }

        void sample(String phase, int expectedNew, int expectedOwned, CoarseScene scene, Object active,
                    Map<?, ?> shared, CoarseScene.Snapshot held, CoarseScene.Witness witness) throws Exception {
            var owned = new IdentityHashMap<int[], Long>();
            if (active != null) add(owned, field(active.getClass(), "cells").get(active));
            for (var array : shared.values()) add(owned, array);
            for (Object owner : new Object[] {scene, scene.snapshot(), held, witness}) {
                if (owner == null) continue;
                Object[] columns = (Object[]) field(owner.getClass(), "columns").get(owner);
                if (columns == null) continue;
                for (var column : columns) {
                    if (column == null) continue;
                    var images = (CoarseScene.Image[]) field(column.getClass(), "images").get(column);
                    for (var image : images) if (image != null) add(owned, image.data().cells());
                }
            }
            long ownedBytes = owned.values().stream().mapToLong(Long::longValue).sum();
            Bootstrap.realStdoutPrintln("capture\t%s\t%d\t%d\t%d\t%d\t%d\t%d".formatted(
                phase, count - lastCount, bytes - lastBytes, count, bytes, owned.size(), ownedBytes));
            check(count - lastCount == expectedNew && owned.size() == expectedOwned, "accounting at " + phase);
            lastCount = count;
            lastBytes = bytes;
        }

        private void add(IdentityHashMap<int[], Long> owned, Object candidate) {
            if (candidate instanceof int[] cells) {
                Long size = allocated.get(cells);
                if (size != null) owned.put(cells, size);
            }
        }
    }
}
