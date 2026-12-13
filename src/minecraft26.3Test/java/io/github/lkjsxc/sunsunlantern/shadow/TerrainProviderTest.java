package io.github.lkjsxc.sunsunlantern.shadow;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Spill;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Support;
import io.github.lkjsxc.sunsunlantern.core.CoarseAtlas;
import io.github.lkjsxc.sunsunlantern.core.CoarseField;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import io.github.lkjsxc.sunsunlantern.shadow.TerrainProvider.Chunk;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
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
        Heights heights;

        @Override public boolean enabled() { return enabled; }
        @Override public Blocks blocks() { return this; }
        @Override public Level cells(int level) {
            return new Level() {
                @Override public int reach() { return 384; }
                @Override public int nearest() { return 64; }
                @Override public void request(ClientLevel client, CoarseScene.Bounds bounds) {}
                @Override public void clear() { ready.clear(); }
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
        var capture = provider.publish(scene, column(floor(List.of()), 0)).prepare(-1, 0, 0, -1, 0, 0);
        var field = new CoarseField(capture, capture.bounds(), new Sun(0, 1, 0, 0), Quality.FAST);
        while (!field.complete()) field.advance(1_000_000);
        field.snapshot();
        var builder = new CoarseAtlas.Builder(field, capture);
        while (!builder.complete()) builder.advance(1_000_000);
        var atlas = builder.result();
        int black = atlas.slot(-3, 0, 5, 1);
        assertTrue(black >= 0);
        assertEquals(0, atlas.component(black, 0, 0));
        assertEquals(-1, atlas.slot(-3, 1, 5, 1));
    }

    private static Sun awaitShadow(Synthetic provider, Sun raw) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        do {
            Sun sun = FarShadows.attach(provider, null, BlockPos.ZERO, raw, 256);
            if (sun.far() != null) return sun;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        return fail("No far height field reached the Sun");
    }

    private static TerrainProvider.Heights wall(AtomicInteger reads) {
        return new TerrainProvider.Heights() {
            @Override public int floor() { return -64; }
            @Override public int radiusBlocks() { return 384; }
            @Override public TerrainProvider.HeightTile read(int shift, int x, int z) {
                if (x == 0 && z == 0 && reads.incrementAndGet() == 1) return null;
                float[] cells = new float[4096];
                Arrays.fill(cells, 65);
                if (x == 0) for (int i = 0; i < 64; i++) cells[40 + 64 * i] = 164;
                return new TerrainProvider.HeightTile(cells);
            }
        };
    }

    @Test void farShadowsRetryAndAttachTheProvidersHeightsWithoutAnArchive() throws Exception {
        var provider = new Synthetic();
        var reads = new AtomicInteger();
        var raw = new Sun(2 / Math.sqrt(5), 1 / Math.sqrt(5), 0, 1);
        try {
            assertSame(raw, FarShadows.attach(provider, null, BlockPos.ZERO, raw, 256));
            provider.heights = wall(reads);
            var admitted = awaitShadow(provider, raw);
            assertTrue(reads.get() > 1);
            assertEquals(1, admitted.far().shift());
            assertEquals(-64, admitted.far().floor());
            assertFalse(admitted.far().lit(0.5, 1, 0.5));
            assertTrue(admitted.far().lit(90.5, 1, 0.5));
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
