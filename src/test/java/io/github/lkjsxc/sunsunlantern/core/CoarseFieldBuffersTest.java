package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lkjsxc.sunsunlantern.core.CoarseField.Bounds;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Scene;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.nio.ByteBuffer;
import java.util.List;
import org.junit.jupiter.api.Test;

final class CoarseFieldBuffersTest {
    private static final long MIB = 1L << 20;
    private static final Sun SUN = new Sun(0.3, 1, 0.2, 1, 1, .9f, .8f, .5f, .7f, .8f, 1);
    private static final Sun DIM = new Sun(0, 1, 0, .125f, 1, 1, 1, .25f, 1, 1, 1);
    private static final int WHITE = VoxelTransport.DIFFUSE | 0xd0d0d0;
    private record World(int side, boolean lamps) implements Scene {
        @Override public int cell(int x, int y, int z) {
            if (x < -16 || x >= side + 16 || z < -16 || z >= side + 16 || y < -16 || y >= 32)
                return VoxelTransport.UNKNOWN;
            if (x >= 0 && x < side && z >= 0 && z < side
                && (y == 0 || y == 5 && x < side / 2 || x == 0 && y > 0 && y < 5)) return WHITE;
            return VoxelTransport.AIR;
        }

        @Override public boolean openSky(int x, int y, int z) {
            return y > 5 || y > 0 && x >= side / 2;
        }

        @Override public List<Emitter> emitters(int x, int y, int z) {
            return lamps ? List.of(new Emitter(2.5, 3.5, 2.5, 1, .6f, .2f)) : List.of();
        }

        @Override public int emission(int x, int y, int z) {
            return lamps && x == 2 && y == 0 && z == 2 ? 15 : 0;
        }

        Bounds bounds() { return new Bounds(0, 0, 0, side, 6, side); }
    }

    private static CoarseField.Snapshot finish(CoarseField field) {
        while (!field.complete()) field.advance(1_000_000);
        while (!field.prepareSnapshot(1_000_000)) { }
        return field.snapshot();
    }

    /** The table from the snapshot's records, each face worked out here as the builder once did from them. */
    private static CoarseAtlas atlas(CoarseField.Snapshot snapshot, World world, boolean grouped) {
        var faces = new java.util.ArrayList<CoarseAtlas.Face>();
        var sun = snapshot.sun();
        for (var sample : snapshot.samples()) for (var m : sample.members()) {
            float[] celestial = sum(m.celestialPrimary(), sample.celestialFirst(), sample.celestialHigher());
            float[] beam = sum(m.solarPrimary(), sample.solarFirst(), sample.solarHigher()), sky = new float[3];
            for (int c = 0; c < 3; c++) {
                float solar = Math.min(beam[c], celestial[c]);
                beam[c] = VoxelTransport.unit(solar, sun.power() * (c == 0 ? sun.red() : c == 1 ? sun.green() : sun.blue()));
                sky[c] = VoxelTransport.unit(celestial[c] - solar,
                    sun.skyPower() * (c == 0 ? sun.skyRed() : c == 1 ? sun.skyGreen() : sun.skyBlue()));
            }
            int material = world.cell(m.x(), m.y(), m.z());
            boolean side = !VoxelTransport.diffuse(material) && m.normal() != 1;
            faces.add(new CoarseAtlas.Face(m.x(), m.y(), m.z(), m.normal(), rgb(m.primary()), rgb(sample.firstBounce()),
                rgb(sample.higherBounce()), m.skyClass(), m.sunlit(), side ? 0 : m.emission(),
                m.normal() == 1 && material == VoxelTransport.INSET_TOP, celestial, m.sunDetail(), beam, sky,
                m.sunlit() && VoxelTransport.colouredBeam(m.solarPrimary().r(), m.solarPrimary().g(), m.solarPrimary().b(), sun),
                0, m.shadowReach()));
        }
        return grouped ? CoarseAtlas.grouped(faces, 1, sun) : new CoarseAtlas(faces, sun);
    }

    private static float[] rgb(VoxelTransport.Spectrum c) { return new float[]{c.r(), c.g(), c.b()}; }
    private static float[] sum(VoxelTransport.Spectrum a, VoxelTransport.Spectrum b, VoxelTransport.Spectrum c) {
        return new float[]{a.r() + b.r() + c.r(), a.g() + b.g() + c.g(), a.b() + b.b() + c.b()};
    }

    /** The table as a tile makes it: from the field's own arrays, with no record for a face. */
    private static CoarseAtlas direct(CoarseField field, World world, boolean grouped) {
        var builder = grouped ? new CoarseAtlas.Builder(field, world, world.bounds(), 1)
            : new CoarseAtlas.Builder(field, world, world.bounds());
        while (!builder.complete()) builder.advance(1_000_000);
        var all = new CoarseAtlas.Builder(field, world);
        while (!all.complete()) all.advance(1_000_000);
        if (!grouped) equalAtlas(all.result(), builder.result());
        return builder.result();
    }

    private static byte[] keys(CoarseAtlas atlas) {
        var target = ByteBuffer.allocate(atlas.height() * CoarseAtlas.WIDTH * 16);
        atlas.keys(target, 0, atlas.height());
        return target.array();
    }

    private static byte[] light(CoarseAtlas atlas) {
        var target = ByteBuffer.allocate(atlas.height() * CoarseAtlas.WIDTH * CoarseAtlas.LAYERS * 8);
        atlas.light(target, 0, atlas.height());
        return target.array();
    }

    private static void equalAtlas(CoarseAtlas expected, CoarseAtlas actual) {
        assertEquals(expected.faces(), actual.faces());
        assertEquals(expected.height(), actual.height());
        assertEquals(expected.maximumProbes(), actual.maximumProbes());
        assertEquals(Float.floatToRawIntBits(expected.celestialPeak()), Float.floatToRawIntBits(actual.celestialPeak()));
        assertArrayEquals(keys(expected), keys(actual));
        assertArrayEquals(light(expected), light(actual));
    }

    @Test void warmBanksMatchFreshPublishesAcrossSizesSourcesAndRelights() {
        var large = new World(12, true);
        var small = new World(6, false);
        var unlit = new World(12, false); // Same geometry as large, a different source set.
        try (var pool = new CoarseFieldBuffers.Pool(1, 24 * MIB)) {
            CoarseField field;
            CoarseField.Snapshot frozen;
            CoarseAtlas frozenAtlas;
            CoarseFieldBuffers bank;
            long allocations;
            try (var lease = pool.borrow()) {
                bank = lease.buffers();
                field = new CoarseField(large, large.bounds(), SUN, Quality.FULL, 0, bank);
                frozen = finish(field);
                frozenAtlas = atlas(frozen, large, false);
                equalAtlas(frozenAtlas, direct(field, large, false));
                equalAtlas(atlas(frozen, large, true), direct(field, large, true));
                assertTrue(frozen.samples().stream().anyMatch(s -> !s.celestialFirst().equals(s.firstBounce())),
                    "fixture must exercise the lamp-specific order");
                var fresh = finish(new CoarseField(large, large.bounds(), SUN, Quality.FULL));
                assertEquals(fresh, frozen);
                equalAtlas(atlas(fresh, large, false), frozenAtlas);
                allocations = bank.allocations();
                field.park();
                lease.recycle();
            }
            // Smaller fresh geometry uses the same capacity, then the original parked
            // topology is relit with and without lamps. Previous snapshots must stay immutable.
            try (var lease = pool.borrow()) {
                assertSame(bank, lease.buffers());
                var next = new CoarseField(small, small.bounds(), DIM, Quality.FAST, 0, lease.buffers());
                next.edgeDetail(false);
                var fresh = new CoarseField(small, small.bounds(), DIM, Quality.FAST);
                fresh.edgeDetail(false);
                var expected = finish(fresh);
                var actual = finish(next);
                assertEquals(expected, actual);
                equalAtlas(atlas(expected, small, true), atlas(actual, small, true));
                equalAtlas(atlas(expected, small, true), direct(next, small, true));
                equalAtlas(atlas(expected, small, false), direct(next, small, false));
                next.park();
                assertEquals(allocations, bank.allocations());
                lease.recycle();
            }
            for (World world : List.of(unlit, large, unlit)) {
                try (var lease = pool.borrow()) {
                    assertSame(bank, lease.buffers());
                    field.restart(world, DIM, bank);
                    var actual = finish(field);
                    var expected = finish(new CoarseField(world, world.bounds(), DIM, Quality.FULL));
                    assertEquals(expected, actual);
                    equalAtlas(atlas(expected, world, false), atlas(actual, world, false));
                    equalAtlas(atlas(expected, world, false), direct(field, world, false));
                    equalAtlas(atlas(expected, world, true), direct(field, world, true));
                    field.park();
                    assertEquals(allocations, bank.allocations());
                    lease.recycle();
                }
            }
            assertEquals(finish(new CoarseField(large, large.bounds(), SUN, Quality.FULL)), frozen);
            equalAtlas(atlas(frozen, large, false), frozenAtlas);
        }
    }

    @Test void aLargeTileReallyReusesItsHumongousPrimaryAcrossPublishes() {
        var world = new World(104, false);
        try (var pool = new CoarseFieldBuffers.Pool(1, 24 * MIB)) {
            CoarseFieldBuffers bank;
            CoarseField.Snapshot frozen;
            CoarseAtlas published;
            long allocations;
            try (var lease = pool.borrow()) {
                bank = lease.buffers();
                var field = new CoarseField(world, world.bounds(), SUN, Quality.FAST, 0, bank);
                field.edgeDetail(false);
                frozen = finish(field);
                assertTrue(9L * Float.BYTES * field.faceCount() > MIB,
                    "the real solve must require a humongous primary array at the recorded region size");
                published = atlas(frozen, world, false);
                allocations = bank.allocations();
                field.park();
                lease.recycle();
            }
            try (var lease = pool.borrow()) {
                assertSame(bank, lease.buffers());
                var field = new CoarseField(world, world.bounds(), SUN, Quality.FAST, 0, bank);
                field.edgeDetail(false);
                var next = finish(field);
                assertEquals(frozen, next);
                equalAtlas(published, atlas(next, world, false));
                equalAtlas(published, direct(field, world, false));
                assertEquals(allocations, bank.allocations(), "no replacement of warm solve/snapshot arrays");
                field.park();
                lease.recycle();
            }
        }
    }

    @Test void aBankThatGrowsTakesRoomForTheTilesALittleLarger() {
        var bank = new CoarseFieldBuffers();
        int length = 1 << 18;
        float[] primary = bank.primary(length), order = bank.order(0, length), smooth = bank.smoothing(1, length);
        assertEquals(length, primary.length, "the first tile's arrays are as long as it needs");
        assertEquals(3, bank.allocations());
        float[] grown = bank.primary(length + 1);
        assertEquals(length + 1 + (length + 1 >> 2), grown.length);
        assertNotSame(order, bank.order(0, length + 1));
        assertNotSame(smooth, bank.smoothing(1, length + 1));
        bank.emission(length);
        int half = length + (length >> 1);
        assertEquals(half + (half >> 2), bank.emission(half).length);
        long allocations = bank.allocations();
        // Every tile up to a quarter larger finds the arrays long enough.
        for (int larger = length + 2; larger <= grown.length; larger += 4099) {
            assertSame(grown, bank.primary(larger));
            bank.order(0, larger); bank.smoothing(1, larger);
        }
        assertEquals(allocations, bank.allocations());
    }

    @Test void humongousSizedBanksAllocateOnlyOnFirstUseAndClearLogicalTable() {
        // A 2 MiB G1 region has a 1 MiB humongous cutoff. Each of these arrays
        // exceeds it, even without its header. Exercise the actual production bank.
        int length = 1 << 19;
        try (var pool = new CoarseFieldBuffers.Pool(1, 24 * MIB)) {
            CoarseFieldBuffers bank;
            long allocations;
            float[] primary, order, smooth;
            int[] table;
            try (var lease = pool.borrow()) {
                bank = lease.buffers();
                primary = bank.primary(length);
                order = bank.order(2, length);
                smooth = bank.smoothing(1, length);
                table = bank.table(length);
                table[0] = 23; table[length - 1] = 17;
                bank.emission(length);
                bank.detail(length + 1);
                allocations = bank.allocations();
                assertEquals(6, allocations);
                lease.recycle();
            }
            for (int i = 0; i < 12; i++) {
                try (var lease = pool.borrow()) {
                    assertSame(bank, lease.buffers());
                    assertSame(primary, bank.primary(length));
                    assertSame(order, bank.order(2, length));
                    assertSame(smooth, bank.smoothing(1, length));
                    assertSame(table, bank.table(length));
                    assertEquals(0, table[0]);
                    assertEquals(0, table[length - 1]);
                    table[0] = 91; table[length - 1] = 18;
                    bank.emission(length);
                    bank.detail(length + 1);
                    assertEquals(allocations, bank.allocations());
                    lease.recycle();
                }
            }
        }
    }

    @Test void poolNeverSharesLiveBanksAndResetRejectsLateReturns() {
        var pool = new CoarseFieldBuffers.Pool(1, 2 * MIB);
        try (var first = pool.borrow(); var second = pool.borrow()) {
            assertNotSame(first.buffers(), second.buffers());
            first.buffers().primary(1 << 18);
            first.recycle();
            assertTrue(pool.retainedBytes() > MIB);
            pool.close();
            assertEquals(0, pool.retainedBytes());
            second.recycle(); // A worker that completed after world reset.
            assertEquals(0, pool.retainedBytes());
            assertThrows(IllegalStateException.class, pool::borrow);
        }
        try (var bounded = new CoarseFieldBuffers.Pool(1, MIB); var oversized = bounded.borrow()) {
            oversized.buffers().primary(1 << 19);
            oversized.recycle();
            assertEquals(0, bounded.retainedBytes());
            try (var cancelled = bounded.borrow()) {
                cancelled.buffers().primary(64);
                // A cancelled lease closes without being returned.
            }
            assertEquals(0, bounded.retainedBytes());
        }
    }

    @Test void rayLinksKeepOrderWithoutLargeGrowthOrTrimCopies() {
        var links = new CoarseField.HitLinks();
        int count = (1 << 19) + 17; // A contiguous int[] would exceed 2 MiB.
        for (int i = 0; i < count; i++) links.add(i ^ 0x51234567);
        assertEquals(count, links.size());
        for (int i = 0; i < count; i++) assertEquals(i ^ 0x51234567, links.get(i));
        assertTrue(4L * CoarseField.HitLinks.PAGE_SIZE < MIB);
        assertTrue(links.bytes() < 4L * count + 64 * 1024);
    }

    @Test void rayLinksOfASmallFieldTakeTwoBytesEach() {
        var links = new CoarseField.HitLinks(CoarseField.HitLinks.NARROW_MEMBERS);
        int count = (1 << 19) + 17;
        for (int i = 0; i < count; i++) links.add(i * 40503 & 0xffff);
        assertEquals(count, links.size());
        for (int i = 0; i < count; i++) assertEquals(i * 40503 & 0xffff, links.get(i));
        assertTrue(links.bytes() < 2L * count + 64 * 1024);
        var wide = new CoarseField.HitLinks(CoarseField.HitLinks.NARROW_MEMBERS + 1);
        wide.add(CoarseField.HitLinks.NARROW_MEMBERS);
        assertEquals(CoarseField.HitLinks.NARROW_MEMBERS, wide.get(0));
    }
}
