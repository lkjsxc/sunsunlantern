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
        check(control.equals("52b7a83ab24522b71e4b9e46277130dd07b6c077406f2e20c23c9852548066bc"),
            "geometry differs from the original replay at 5e6c5d7");
        new CaptureReplay(null).checkCacheAndClear();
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
    private final Field scratch = field(CoarseScene.class, "captureScratch");
    private final Field cells = field(active.getType(), "cells");
    private final Constructor<?> construct = active.getType().getDeclaredConstructor(
        CoarseScene.class, int.class, int.class, int.class, int.class, LevelChunkSection.class, int[].class);
    private final Method advance = active.getType().getDeclaredMethod("advance", ClientLevel.class, long.class);
    private final Method finish = active.getType().getDeclaredMethod("finish");
    private final Map<?, ?> shared = (Map<?, ?>) field(CoarseScene.class, "uniformCells").get(scene);
    @SuppressWarnings("unchecked")
    private final Map<BlockState, Integer> materials =
        (Map<BlockState, Integer>) field(CoarseScene.class, "materials").get(scene);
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
        Object capture = construct.newInstance(scene, column, x, 0, 0, input, tops);
        active.set(scene, capture);
        int[] writing = (int[]) cells.get(capture);
        check(!shared.containsValue(writing), "writing into the uniform cache");
        if (meter != null) meter.created(writing);
        // A fixed expired deadline leaves an in-flight array for move() to abandon.
        boolean complete = (boolean) advance.invoke(capture, null, interrupt ? Long.MIN_VALUE : Long.MAX_VALUE);
        check(complete != interrupt, "unexpected capture progress");
        if (interrupt) return;
        var image = (CoarseScene.Image) finish.invoke(capture);
        check(image.data().packed() == (input == mixed), "unexpected packing");
        if (image.data().cells() == writing) check(scratch.get(scene) != writing, "recycled an escaped array");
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
        sample("capture", 4, 4);
        publish(0);
        check(scene.snapshot() == held, "unchanged recapture replaced geometry");
        check(held.unchangedSince(witness, 0, 0, 0, 0, 0, 0), "unchanged recapture invalidated witness");
        sample("recapture", 2, 4);
        read(0, true);
        sample("pending", 0, 4);
        move(2);
        publish(4);
        check(Arrays.equals(original, encode(held).array()), "moving changed the held snapshot");
        sample("move", 1, 5);
        held = null;
        sample("drop_snapshot", 0, 4);
        witness = null;
        sample("drop_witness", 0, 3);
        for (int i = 0; i < 96; i++) {
            move(left + 2);
            publish(4);
        }
        sample("slide", 64, 3);
        move(left + 6);
        scene.publish();
        sample("cache_only", 0, 1);
        scene.clear();
        sample("clear", 0, 0);
        return HexFormat.of().formatHex(geometry.digest());
    }

    // Outside the allocation comparison, fill the cache and cross its limit.
    // The measured run ends on a raw section, so also clear with a spare and mid-read.
    private void checkCacheAndClear() throws Exception {
        move(0);
        var stone = Blocks.STONE.defaultBlockState();
        for (int i = 0; i <= 64; i++) {
            int material = VoxelTransport.DIFFUSE | i;
            materials.put(stone, material);
            read(2, false);
            check(shared.containsKey(material) == (i < 64), "unexpected uniform cache entry");
            check(scratch.get(scene) == null, "kept a new uniform section as scratch");
        }
        check(shared.size() == 64, "uniform cache limit changed");
        materials.put(stone, VoxelTransport.AIR);
        read(2, false);
        check(scratch.get(scene) != null, "lost scratch on uniform air");
        scene.clear();
        check(shared.isEmpty() && scratch.get(scene) == null, "clear retained cache or spare");

        move(0);
        read(4, true);
        scene.clear();
        check(scratch.get(scene) == null && active.get(scene) == null, "clear retained unfinished capture");
    }

    private void sample(String phase, int expectedNew, int expectedOwned) throws Exception {
        if (meter != null) meter.sample(phase, expectedNew, expectedOwned, this);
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

        void created(int[] cells) {
            check(cells.length == 4096, "unexpected section size");
            long size = sizes.getObjectSize(cells);
            if (allocated.putIfAbsent(cells, size) == null) {
                count++;
                bytes += size;
            }
        }

        void sample(String phase, int expectedNew, int expectedOwned, CaptureReplay replay) throws Exception {
            var owned = new IdentityHashMap<int[], Long>();
            var scene = replay.scene;
            Object capture = replay.active.get(scene);
            if (capture != null) add(owned, replay.cells.get(capture));
            add(owned, replay.scratch.get(scene));
            for (var array : replay.shared.values()) add(owned, array);
            for (Object owner : new Object[] {scene, scene.snapshot(), replay.held, replay.witness}) {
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
