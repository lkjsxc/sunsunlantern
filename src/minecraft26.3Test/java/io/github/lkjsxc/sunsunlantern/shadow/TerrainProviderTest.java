package io.github.lkjsxc.sunsunlantern.shadow;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Spill;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Support;
import io.github.lkjsxc.sunsunlantern.core.CoarseAtlas;
import io.github.lkjsxc.sunsunlantern.core.CoarseField;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.FarShadowField;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import io.github.lkjsxc.sunsunlantern.shadow.TerrainProvider.Chunk;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

class TerrainProviderTest {
    private static final int STONE = VoxelTransport.DIFFUSE | 0x999999;
    private static final Source TORCH = new Source(-3, 1, 5, 128, 168, 128, 14, 1, true, Support.DOWN, false, Spill.POINT);
    private static final CoarseScene.Bounds BOUNDS = new CoarseScene.Bounds(-1, 0, 0, 1, 1, 1, 0, 1);

    private static final class Synthetic implements TerrainProvider, TerrainProvider.Blocks {
        final ArrayDeque<Chunk> ready = new ArrayDeque<>();
        Window window;
        boolean enabled = true;
        boolean blocks = true, merged = true, resident;
        int reach = 384, requests, clears;
        Heights heights;

        @Override public boolean enabled() { return enabled; }
        @Override public boolean residentReceivers() { return resident; }
        @Override public Blocks blocks() { return blocks ? this : null; }
        @Override public Level cells(int level) {
            if (!merged) return null;
            return new Level() {
                @Override public int reach() { return reach; }
                @Override public int nearest() { return 64; }
                @Override public void request(ClientLevel client, CoarseScene.Bounds bounds) { requests++; }
                @Override public void clear() { clears++; ready.clear(); }
                @Override public Chunk poll() { return ready.poll(); }
            };
        }
        @Override public Heights heights(ClientLevel client) { return heights; }
        @Override public int rings(int renderDistance) { return 1; }
        @Override public boolean request(ClientLevel client, CoarseScene.Bounds bounds) {
            if (window != null && window.bounds().equals(bounds)) return false;
            window = new Window(bounds);
            return true;
        }
        @Override public boolean clear() { ready.clear(); window = null; return true; }
        @Override public Chunk poll() { return ready.poll(); }
        @Override public Window window() { return window; }
        @Override public String counts() { return ""; }

        CoarseScene scene() {
            var scene = new CoarseScene(0, this);
            scene.move(BOUNDS, 0);
            return scene;
        }

        CoarseScene.Snapshot publish(CoarseScene scene, Chunk... chunks) {
            ready.addAll(List.of(chunks));
            scene.readArchive(null, Long.MAX_VALUE);
            return scene.publish();
        }
    }

    private static CoarseScene.Image floor(List<Source> sources) {
        int[] cells = new int[4096];
        Arrays.fill(cells, 0, 256, STONE);
        return new CoarseScene.Image(ShadowVolume.TransportSection.pack(cells, new int[256], sources), true);
    }

    private static Chunk column(CoarseScene.Image image, long editTime) {
        return new Chunk(0, -1, 0, 0, 1, editTime, List.of(image));
    }

    @Test void optionalReadersAndResidentPolicyAreIndependent() throws Exception {
        var p = new Synthetic();
        p.blocks = false;
        p.heights = wall(new AtomicInteger());
        var blocks = new CoarseScene(0, p);
        var bounds = blocks.blockBounds(BlockPos.ZERO, 5, -4, 19, false);
        assertEquals(new CoarseScene.Bounds(-6, -4, -6, 13, 24, 13, 1), bounds);
        assertEquals(bounds, new CoarseScene(0, null).blockBounds(BlockPos.ZERO, 5, -4, 19, false));
        blocks.move(bounds, 0);
        var inner = blocks.publish();
        assertEquals(0, inner.archiveReach());
        var merged = new CoarseScene(1, p);
        var active = merged.updateLevel(null, BlockPos.ZERO, inner);
        assertTrue(active.archiveReach() > 0);
        assertEquals(-2, active.sectionY());
        assertEquals(12, active.sectionHeight());
        assertEquals(1, p.requests);
        try {
            assertNotNull(awaitShadow(p, EAST).far());
        } finally {
            FarShadows.clear();
        }
        p.reach = 0;
        assertNull(merged.updateLevel(null, BlockPos.ZERO, inner));
        assertNull(merged.snapshot());
        p.reach = 384;
        assertNotNull(merged.updateLevel(null, BlockPos.ZERO, inner));
        p.enabled = false;
        assertNull(merged.updateLevel(null, BlockPos.ZERO, inner));
        assertEquals(2, p.clears);
        p.enabled = true;
        p.merged = false;
        assertNull(new CoarseScene(1, p).updateLevel(null, BlockPos.ZERO, inner));
        assertEquals(bounds, new CoarseScene(0, p).blockBounds(BlockPos.ZERO, 5, -4, 19, false));
        p.blocks = true;
        p.heights = null;
        assertNull(new CoarseScene(1, p).updateLevel(null, BlockPos.ZERO, inner));
        assertEquals(2, p.requests);
        p.resident = p.merged = true;
        var dh = new CoarseScene(0, p);
        assertEquals(new CoarseScene.Bounds(-7, -4, -7, 15, 24, 15, 0, 1),
            dh.blockBounds(BlockPos.ZERO, 5, -4, 19, true));
        assertEquals(0, dh.blockBounds(BlockPos.ZERO, 5, -4, 19, false).support());
    }

    @Test void rangeApplicationIsLimitedToResidentSectionsBeforeAcknowledgement() {
        var provider = new Synthetic();
        var scene = provider.scene();
        var first = floor(List.of(TORCH));
        var second = floor(List.of());
        assertThrows(IllegalArgumentException.class, () -> new Chunk(1, -1, 0, 1, -1, 0, List.of()));
        assertThrows(IllegalArgumentException.class, () ->
            new Chunk(1, -1, 0, Integer.MIN_VALUE, Integer.MAX_VALUE, 0, List.of(first)));
        provider.publish(scene, new Chunk(1, -1, 0, -2, -1, 0, List.of(second)),
            new Chunk(1, -1, 0, 1, Integer.MAX_VALUE, 0, List.of()));
        assertFalse(scene.capturedAround(-1, 0, 0, -1, 0, 0));
        var partial = provider.publish(scene, new Chunk(1, -1, 0, -1, 1, 0, List.of(second, first)));
        assertEquals(List.of(TORCH), partial.terrain(-1, 0, 0).sources());
        var wide = new Chunk(1, -1, 0, Integer.MIN_VALUE, Integer.MAX_VALUE, 0, List.of());
        assertEquals(BOUNDS.height(), wide.endIn(BOUNDS) - wide.firstIn(BOUNDS));
        assertNull(provider.publish(scene, wide).terrain(-1, 0, 0));
        assertEquals(List.of(TORCH), partial.terrain(-1, 0, 0).sources());
    }

    @Test void unansweredMissingAirAndWithdrawnTerrainRemainDistinct() {
        var provider = new Synthetic();
        var scene = provider.scene();
        var pending = provider.publish(scene);
        assertFalse(scene.capturedAround(-1, 0, 0, -1, 0, 0));
        assertNull(pending.terrain(-1, 0, 0));
        var missing = provider.publish(scene, new Chunk(0, -1, 0, 0, 0, 0, List.of()));
        assertTrue(scene.capturedAround(-1, 0, 0, -1, 0, 0));
        assertSame(pending, missing);
        assertEquals(VoxelTransport.UNKNOWN, missing.cell(-1, 0, 0));
        assertFalse(missing.openSky(-1, 0, 0));

        int[] tops = new int[256];
        Arrays.fill(tops, Integer.MIN_VALUE);
        var air = provider.publish(scene, column(CoarseScene.airSection(0, tops), 0));
        assertEquals(VoxelTransport.AIR, air.cell(-1, 0, 0));
        assertTrue(air.openSky(-1, 0, 0));
        assertFalse(air.terrain(-1, 0, 0).receivers());
        assertSame(air, provider.publish(scene));
        assertSame(air, provider.publish(scene, new Chunk(0, -1, 0, 0, 0, 0, List.of())));
        var withdrawn = provider.publish(scene, new Chunk(0, -1, 0, 0, 1, 0, List.of()));
        assertNull(withdrawn.terrain(-1, 0, 0));
        assertTrue(air.openSky(-1, 0, 0));
    }

    @Test void publicationSharesImagesAndSeparatesSourceChangesFromGeometry() {
        var provider = new Synthetic();
        var scene = provider.scene();
        var sources = new ArrayList<>(List.of(TORCH));
        var original = floor(sources);
        sources.clear();
        var input = new ArrayList<>(List.of(original));
        var chunk = new Chunk(0, -1, 0, 0, 1, 0, input);
        input.clear();
        var lit = provider.publish(scene, chunk);
        var section = lit.terrain(-1, 0, 0);
        assertSame(original.data().sources(), section.sources());
        assertThrows(UnsupportedOperationException.class, () -> section.sources().clear());
        assertTrue(section.archived());
        assertEquals(STONE, section.cell(0));
        assertEquals(0, section.top(0));
        assertEquals(TORCH.emission() | TORCH.palette() << 4, lit.emission(-3, 1, 5));
        assertSame(lit, provider.publish(scene, column(floor(List.of(TORCH)), 1)));
        var dark = provider.publish(scene, column(floor(List.of()), 2));
        assertNotSame(section, dark.terrain(-1, 0, 0));
        assertSame(lit.linkToken(-1, 0, 0), dark.linkToken(-1, 0, 0));
        assertEquals(0, dark.emission(-3, 1, 5));
        assertEquals(List.of(TORCH), section.sources());
        assertThrows(IllegalArgumentException.class, () -> new Chunk(0, -1, 0, 0, 2, 0, List.of(original)));
    }

    @Test void onlyNewerEditsCanReplaceUnloadedClientTerrain() {
        var provider = new Synthetic();
        var scene = provider.scene();
        var archive = provider.publish(scene, column(floor(List.of()), 0));
        scene.set(0, 0, floor(List.of()));
        var client = scene.publish();
        assertFalse(client.terrain(-1, 0, 0).archived());
        assertTrue(archive.terrain(-1, 0, 0).archived());
        var old = column(floor(List.of(TORCH)), System.nanoTime());
        assertSame(client, provider.publish(scene, old));
        scene.chunkChanged(null, -1, 0, true);
        assertSame(client, provider.publish(scene, old, new Chunk(0, -1, 0, 0, 1, 0, List.of())));
        var edited = provider.publish(scene, column(floor(List.of(TORCH)), System.nanoTime() + 1));
        assertEquals(List.of(TORCH), edited.terrain(-1, 0, 0).sources());
        assertTrue(edited.terrain(-1, 0, 0).archived());
    }

    @Test void mergedCellsKeepMinoritySourcesInPhysicalSpace() {
        var merged = TerrainSection.atLevel(TORCH, 1);
        assertEquals(TORCH.centerX(), 2 * merged.centerX());
        assertEquals(TORCH.centerY(), 2 * merged.centerY());
        assertEquals(TORCH.centerZ(), 2 * merged.centerZ());
        assertEquals(TORCH.emission(), merged.emission());
        assertEquals(TORCH.palette(), merged.palette());
        var provider = new Synthetic();
        var scene = new CoarseScene(1, provider);
        scene.move(BOUNDS, 0);
        provider.ready.add(column(floor(List.of(merged)), 0));
        scene.drain(Long.MAX_VALUE);
        assertTrue(scene.quiet());
        var capture = scene.publish().prepare(-1, 0, 0, -1, 0, 0);
        assertEquals(0, capture.emission(merged.x(), merged.y(), merged.z()));
        assertFalse(capture.emitters(-1, 0, 0).isEmpty());
    }

    @Test void capturedGeometryCanSolveToBlackWhileAnAbsentFaceStillMisses() {
        var provider = new Synthetic();
        var scene = provider.scene();
        int[] cells = new int[4096], tops = new int[256];
        Arrays.fill(cells, 0, 256, STONE);
        for (int x = 4; x <= 10; x++) for (int z = 4; z <= 10; z++) {
            tops[x + 16 * z] = 5;
            for (int y = 1; y <= 5; y++) if (x == 4 || x == 10 || z == 4 || z == 10 || y == 5)
                cells[x + 16 * z + 256 * y] = STONE;
        }
        var room = new CoarseScene.Image(ShadowVolume.TransportSection.pack(cells, tops, List.of()), true);
        var capture = provider.publish(scene, column(room, 0)).prepare(-1, 0, 0, -1, 0, 0);
        var field = new CoarseField(capture, capture.bounds(), new Sun(0, 1, 0, 1), Quality.FULL);
        while (!field.complete()) field.advance(1_000_000);
        field.snapshot();
        var builder = new CoarseAtlas.Builder(field, capture);
        while (!builder.complete()) builder.advance(1_000_000);
        var atlas = builder.result();
        int black = atlas.slot(-9, 0, 7, 1);
        assertTrue(black >= 0);
        for (int layer = 0; layer < 3; layer++) assertEquals(0, atlas.component(black, layer, 0));
        assertTrue(atlas.component(atlas.slot(-3, 0, 5, 1), 0, 0) > 0);
        assertEquals(-1, atlas.slot(-9, 1, 7, 1));
    }

    @Test void onlyCompleteMappedColumnsCanCastOrSupplyMinorityLights() {
        var column = new ArchiveColumn(128);
        column.add(0, 24, true, true);
        column.add(24, 104, true, false);
        assertEquals(24, column.standingTop());
        column.reset();
        column.add(110, 18, true, false);
        column.add(0, 110, true, true);
        assertEquals(110, column.standingTop());
        column.reset();
        column.add(90, 1, true, true);
        column.add(91, 37, true, false);
        assertFalse(column.complete());
        assertEquals(FarShadowField.NONE, column.standingTop());
        column.add(0, 24, true, true);
        column.add(24, 66, true, false);
        assertTrue(column.complete());
        assertEquals(24, column.standingTop());
        column.reset();
        column.add(0, 128, true, false);
        assertTrue(column.complete());
        assertEquals(FarShadowField.NONE, column.standingTop());
        for (int[] invalid : new int[][] {{23, 104}, {-1, 1}, {24, 105}, {128, 0}, {24, Integer.MAX_VALUE}}) {
            column.reset();
            column.add(0, 24, true, true);
            assertFalse(column.add(invalid[0], invalid[1], true, true));
            assertFalse(column.complete());
            assertEquals(FarShadowField.NONE, column.standingTop());
        }
        column.reset();
        column.add(0, 24, true, true);
        assertFalse(column.add(24, 104, false, false));
        assertEquals(FarShadowField.NONE, column.standingTop());
    }

    @Test void heightTilesRejectNonphysicalTopsAndPackNoCasterAsZero() {
        assertThrows(IllegalArgumentException.class, () -> new TerrainProvider.HeightTile(new float[64], 384));
        for (float bad : new float[]{Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 385, -1, 0}) {
            var cells = new float[4096];
            Arrays.fill(cells, FarShadowField.NONE);
            cells[4095] = bad;
            assertThrows(IllegalArgumentException.class, () -> new TerrainProvider.HeightTile(cells, 384));
        }
        var empty = new float[4096];
        Arrays.fill(empty, FarShadowField.NONE);
        assertThrows(IllegalArgumentException.class, () -> new TerrainProvider.HeightTile(empty, 4096));
        var tile = new TerrainProvider.HeightTile(empty, 384);
        assertEquals(FarShadowField.NONE, tile.top(0));
        float[] shade = new float[4096];
        FarShadowField.shadow(empty, 64, 2, 1, 0.5, 0, shade);
        assertArrayEquals(new byte[8192], FarShadows.pack(shade));
    }

    private static final Sun EAST = new Sun(2 / Math.sqrt(5), 1 / Math.sqrt(5), 0, 1);

    private static Sun awaitShadow(Synthetic provider, Sun raw) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        do {
            Sun sun = FarShadows.attach(provider, null, BlockPos.ZERO, raw, 256);
            if (sun.sameDirection(raw) && sun.far() != null && !sun.far().lit(1, 1, 1)) return sun;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        return fail("No far height field reached the Sun");
    }

    private static class Wall implements TerrainProvider.Heights {
        @Override public int floor() { return -64; }
        @Override public int radiusBlocks() { return 384; }
        @Override public TerrainProvider.HeightTile read(int shift, int x, int z) throws Exception {
            float[] cells = new float[4096];
            Arrays.fill(cells, 65);
            if (x == 0) for (int i = 0; i < 64; i++) cells[40 + 64 * i] = 164;
            return new TerrainProvider.HeightTile(cells, 384);
        }
        // Like two record wrappers around the same underlying world.
        @Override public boolean equals(Object other) { return other instanceof Wall; }
        @Override public int hashCode() { return 1; }
    }

    private static TerrainProvider.Heights wall(AtomicInteger reads) {
        return new Wall() {
            @Override public TerrainProvider.HeightTile read(int shift, int x, int z) throws Exception {
                return x == 0 && z == 0 && reads.incrementAndGet() == 1 ? null : super.read(shift, x, z);
            }
        };
    }

    @Test void aBadFirstTileCannotBlockLaterHeightsOrEraseAGoodReadOnRetry() throws Exception {
        var provider = new Synthetic();
        var refused = new CountDownLatch(1);
        var reads = new AtomicInteger();
        provider.heights = new Wall() {
            @Override public TerrainProvider.HeightTile read(int shift, int x, int z) throws Exception {
                if (x == -1 && z == -1) return null;
                if (x == 0 && z == -1 && reads.incrementAndGet() > 1) {
                    refused.countDown();
                    return null;
                }
                return super.read(shift, x, z);
            }
        };
        try {
            var first = awaitShadow(provider, EAST);
            assertFalse(first.far().lit(1, 1, -1));
            assertTrue(refused.await(10, TimeUnit.SECONDS));
            var changed = awaitShadow(provider, new Sun(3 / Math.sqrt(10), 1 / Math.sqrt(10), 0, 1));
            assertFalse(changed.far().lit(1, 1, -1));
        } finally {
            FarShadows.clear();
        }
    }

    @Test void aReadThatFinishesAfterClearCannotSupplyTheNextSession() throws Exception {
        var provider = new Synthetic();
        var started = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var old = new Wall() {
            @Override public TerrainProvider.HeightTile read(int shift, int x, int z) throws Exception {
                started.countDown();
                if (!resume.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("old reader stalled");
                return super.read(shift, x, z);
            }
        };
        provider.heights = old;
        try {
            assertSame(EAST, FarShadows.attach(provider, null, BlockPos.ZERO, EAST, 256));
            assertTrue(started.await(10, TimeUnit.SECONDS));
            FarShadows.clear();
            provider.heights = new Wall() {
                @Override public int floor() { return -48; }
            };
            assertEquals(old, provider.heights);
            assertNotSame(old, provider.heights);
            assertSame(EAST, FarShadows.attach(provider, null, BlockPos.ZERO, EAST, 256));
            resume.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            FarShadows.Result upload;
            do {
                var sun = FarShadows.attach(provider, null, BlockPos.ZERO, EAST, 256);
                if (sun.far() != null) assertEquals(-48, sun.far().floor());
                upload = FarShadows.takeReady();
                if (upload != null) {
                    assertSame(provider.heights, upload.source());
                    if (upload.far() != null) break;
                }
                Thread.sleep(10);
            } while (System.nanoTime() < deadline);
            assertNotNull(upload);
            assertEquals(-48, upload.far().floor());
            assertArrayEquals(FarShadows.pack(upload.far().shade()), upload.heights());
            assertEquals(-48, awaitShadow(provider, EAST).far().floor());
        } finally {
            resume.countDown();
            FarShadows.clear();
        }
    }

    @Test void farShadowsRetryAndAttachTheProvidersHeightsWithoutAnArchive() throws Exception {
        var provider = new Synthetic();
        provider.blocks = provider.merged = false;
        var reads = new AtomicInteger();
        var raw = EAST;
        try {
            assertSame(raw, FarShadows.attach(provider, null, BlockPos.ZERO, raw, 256));
            provider.heights = wall(reads);
            var admitted = awaitShadow(provider, raw);
            assertTrue(reads.get() > 1);
            assertEquals(1, admitted.far().shift());
            assertEquals(-64, admitted.far().floor());
            assertFalse(admitted.far().lit(0.5, 1, 0.5));
            assertTrue(admitted.far().lit(90.5, 1, 0.5));
            var far = admitted.far();
            var gpu = ByteBuffer.wrap(FarShadows.pack(far.shade()));
            int center = -far.cornerX() - far.cornerZ() * far.size();
            assertEquals(124, far.shade()[center]);
            assertEquals(124 * 16, gpu.getShort(2 * center));
            assertEquals(64 * 16, gpu.getShort(2 * (center + 45)));
            var replacement = new Synthetic();
            assertSame(raw, FarShadows.attach(replacement, null, BlockPos.ZERO, raw, 256));
            replacement.heights = wall(new AtomicInteger());
            var fresh = awaitShadow(replacement, raw);
            assertNotSame(admitted.far(), fresh.far());
            assertFalse(fresh.far().lit(0.5, 1, 0.5));
            replacement.enabled = false;
            assertSame(raw, FarShadows.attach(replacement, null, BlockPos.ZERO, raw, 256));
        } finally {
            FarShadows.clear();
        }
    }

    @Test void neutralDiscoveryAndSignaturesDoNotResolveOptionalAdapterClasses() throws Exception {
        String shadow = CoarseScene.class.getPackageName() + ".";
        URL classes = CoarseScene.class.getProtectionDomain().getCodeSource().getLocation();
        try (var loader = new URLClassLoader(new URL[]{classes}, getClass().getClassLoader()) {
            @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("com.seibel.distanthorizons.") || name.startsWith(shadow + "Dh"))
                    throw new AssertionError("Unexpected optional class " + name);
                if (!name.startsWith(shadow)) return super.loadClass(name, resolve);
                Class<?> type = findLoadedClass(name);
                if (type == null) type = findClass(name);
                if (resolve) resolveClass(type);
                return type;
            }
        }) {
            for (var name : List.of("TerrainProviders", "TerrainProvider", "CoarseScene", "FarShadows",
                    "CoarseTerrain", "GiTerrain")) {
                var type = Class.forName(shadow + name, !name.endsWith("Terrain"), loader);
                type.getDeclaredMethods();
                type.getDeclaredFields();
            }
        }
    }
}
