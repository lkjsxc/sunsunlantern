package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;
import io.github.lkjsxc.sunsunlantern.core.CoarseField.Bounds;
import io.github.lkjsxc.sunsunlantern.core.CoarseDependencies.Tile;
import io.github.lkjsxc.sunsunlantern.core.CoarseDependencies.Topology;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.HeldLight;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CoarseDependenciesTest {
    private static final int WHITE = VoxelTransport.DIFFUSE | 0xd0d0d0;
    private static final Sun BEAM = new Sun(.6, .8, 0, 1, 1, 1, 1, 0, 0, 0, 0);
    private static final Sun DARK = new Sun(0, 1, 0, 0);
    private record Cell(int x, int y, int z) {}
    private static final class World implements CoarseField.RegionalScene {
        final Map<Cell, Integer> blocks = new HashMap<>();
        List<Emitter> lights = List.of();
        List<HeldLight> held = List.of();
        void set(int x, int y, int z, int material) { blocks.put(new Cell(x, y, z), material); }
        void floor(int x) { for (int dx = 0; dx < 2; dx++) for (int z = 0; z < 2; z++) set(x + dx, 0, z, WHITE); }
        @Override public List<Bounds> receiverRegions() {
            return blocks.keySet().stream().map(c -> new Bounds(c.x, c.y, c.z, 1, 1, 1)).toList();
        }
        @Override public int cell(int x, int y, int z) {
            return x >= -64 && x < 320 && y >= -16 && y < 80 && z >= -64 && z < 64
                ? blocks.getOrDefault(new Cell(x, y, z), VoxelTransport.AIR) : VoxelTransport.UNKNOWN;
        }
        @Override public boolean openSky(int x, int y, int z) {
            for (var c : blocks.keySet()) if (c.x == x && c.z == z && c.y >= y) return false;
            return cell(x, y, z) != VoxelTransport.UNKNOWN;
        }
        @Override public List<Emitter> emitters(int x, int y, int z) { return lights; }
        @Override public List<HeldLight> heldLights() { return held; }
    }
    private static CoarseField solve(World world, Sun sun, Quality quality) {
        var field = new CoarseField(world, new Bounds(-32, -8, -32, 320, 80, 64), sun, quality);
        finish(field);
        return field;
    }
    private static void finish(CoarseField field) {
        for (int n = 0; !field.complete(); n++) {
            assertTrue(n < 100_000);
            field.advance(1_000_000);
        }
        field.snapshot();
    }
    private static byte[] mask(int width, CoarseDependencies.Coverage current, CoarseDependencies.Coverage previous) {
        var known = new byte[width]; Arrays.fill(known, (byte) 1);
        var tiles = ByteBuffer.allocate(width * CoarseDependencies.MASK_BYTES_PER_SECTION);
        CoarseDependencies.mask(known, 0, 0, 0, width, 1, 1, tiles, current, previous);
        for (int i = 0; i < width; i++) known[i] = (byte) (tiles.get(i * CoarseDependencies.MASK_BYTES_PER_SECTION) & 7);
        return known;
    }

    @Test void blockerAcrossColumnBoundaryRevokesBothEndpointsAndPreservesDistantLight() {
        for (var quality : Quality.values()) {
            var world = new World(); world.floor(0); world.floor(128);
            var field = solve(world, BEAM, quality);
            assertTrue(field.incident(0, 0, 0, 1)[0] > 0);
            var builder = new CoarseAtlas.Builder(field.snapshot(), world, field.faceCount());
            while (!builder.complete()) builder.advance(Long.MAX_VALUE);
            var atlas = builder.result();
            int control = atlas.slot(128, 0, 0, 1);
            float controlLight = atlas.component(control, 0, 0);
            var current = field.dependencies().coverage();
            var previous = field.dependencies().coverage();
            // The 56-block primary ray from (0,0,0) crosses this different column.
            world.set(18, 25, 0, WHITE);
            var dirty = DirtyRegions.empty().block(18, 25, 0).blockColumn(18, 0);
            assertTrue(current.revoke(dirty)); previous.revoke(dirty);
            assertFalse(current.validAt(0, 0, 0));
            assertTrue(current.validAt(128, 0, 0));
            assertEquals(7, mask(9, current, previous)[0]);
            assertEquals(1, mask(9, current, previous)[8]);
            assertEquals(controlLight, atlas.component(control, 0, 0), "retained radiance and hash chains stay intact");

            var replacement = solve(world, BEAM, quality);
            assertEquals(0, replacement.incident(0, 0, 0, 1)[0]);
            var fresh = replacement.dependencies().coverage();
            assertEquals(5, mask(9, fresh, current)[0], "revocation follows old current into the previous role");
            assertEquals(1, mask(9, fresh, current)[8]);
        }
    }

    @Test void sourceRemovalWithUnchangedAirRevokesLocallyAndSealedRoomCompletesBlack() {
        for (var quality : Quality.values()) {
            var world = new World(); world.floor(0); world.floor(128);
            for (int x = -1; x <= 2; x++) for (int z = -1; z <= 2; z++) {
                world.set(x, 3, z, WHITE);
                for (int y = 0; y <= 2; y++) if (x == -1 || x == 2 || z == -1 || z == 2)
                    world.set(x, y, z, WHITE);
            }
            world.lights = List.of(new Emitter(.5, 2.5, .5, 2, 1, .5f));
            var lit = solve(world, DARK, quality);
            assertTrue(lit.incident(0, 0, 0, 1)[0] > 0);
            var coverage = lit.dependencies().coverage();
            var litAtlas = atlas(lit, world);
            var displayed = lit.dependencies().coverage(litAtlas);
            int material = world.cell(0, 2, 0);
            world.lights = List.of();
            coverage.revoke(DirtyRegions.empty().sourceVoxel(0, 2, 0));
            assertEquals(material, world.cell(0, 2, 0));
            assertFalse(coverage.validAt(0, 0, 0));
            assertTrue(coverage.validAt(128, 0, 0));
            var dark = solve(world, BEAM, quality);
            assertArrayEquals(new float[9], dark.incident(0, 0, 0, 1));
            assertTrue(displayed.revoke(DirtyRegions.empty().sourceVoxel(0, 2, 0)));
            var darkAtlas = atlas(dark, world);
            comparePatchedFace(displayed, litAtlas.slot(0, 0, 0, 1), darkAtlas, darkAtlas.slot(0, 0, 0, 1));
        }
    }

    @Test void pendingPlacedSourceEditKeepsOtherSourcesAndMatchesTheSourceFreeSolve() {
        var world = new World(); world.floor(0); world.floor(128);
        world.set(1, 1, 1, WHITE);
        var removed = new Emitter(.5, 2.5, .5, 2, 1, .5f);
        var retained = new Emitter(2.5, 2.5, .5, .5f, 1, 2);
        world.lights = List.of(removed, retained);
        var lit = solve(world, BEAM, Quality.FULL);
        var atlas = atlas(lit, world);
        var coverage = lit.dependencies().coverage(atlas);
        var edit = DirtyRegions.empty().sourceVoxel(0, 2, 0);
        assertTrue(coverage.revoke(edit));
        assertFalse(coverage.revoke(edit));
        assertEquals(CoarseDependencies.Coverage.State.FULL, coverage.state(0, 0, 0, 1));
        assertEquals(CoarseDependencies.Coverage.State.FULL, coverage.state(128, 0, 0, 1));
        world.lights = List.of(retained);
        var reference = atlas(solve(world, BEAM, Quality.FULL), world);
        int original = atlas.slot(0, 0, 0, 1), expected = reference.slot(0, 0, 0, 1);
        assertTrue(atlas.component(original, 0, 0) > reference.component(expected, 0, 0));
        comparePatchedFace(coverage, original, reference, expected);

        assertTrue(coverage.revoke(DirtyRegions.empty().sourceVoxel(2, 2, 0)));
        world.lights = List.of();
        var ambient = atlas(solve(world, BEAM, Quality.FULL), world);
        comparePatchedFace(coverage, original, ambient, ambient.slot(0, 0, 0, 1));
        coverage.revoke(DirtyRegions.empty().block(0, 0, 0));
        assertEquals(CoarseDependencies.Coverage.State.MISSING, coverage.state(0, 0, 0, 1));
    }

    private static CoarseAtlas atlas(CoarseField field, World world) {
        var builder = new CoarseAtlas.Builder(field.snapshot(), world, field.faceCount());
        while (!builder.complete()) builder.advance(Long.MAX_VALUE);
        return builder.result();
    }

    private static void comparePatchedFace(CoarseDependencies.Coverage coverage, int slot, CoarseAtlas reference, int expected) {
        int grid = CoarseDependencies.MASK_BYTES_PER_SECTION;
        int bytes = coverage.sourceEditBytes(), mask = coverage.sourceEditMask();
        assertTrue(bytes > 0);
        var upload = ByteBuffer.allocate(grid + 2 * bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        CoarseDependencies.mask(new byte[]{1}, 0, 0, 0, 1, 1, 1, upload, coverage, coverage);
        assertEquals(129, Byte.toUnsignedInt(upload.get(0)));
        assertEquals(0, coverage.sourceMaskBytes());
        for (int table = grid; table < upload.capacity(); table += bytes) {
            int index = (slot * 0x9e3779b9 >>> 7) & mask;
            while (upload.getInt(table + index * 28) != slot + 1) {
                assertNotEquals(0, upload.getInt(table + index * 28));
                index = (index + 1) & mask;
            }
            for (int layer = 0; layer < 4; layer++) for (int channel = 0; channel < 3; channel++) {
                float patched = Float.float16ToFloat(upload.getShort(table + index * 28 + 4 + 6 * layer + 2 * channel));
                assertEquals(reference.component(expected, layer, channel), patched, 0.0003f);
            }
        }
    }

    @Test void donorInfluenceUsesSynchronousBoundedReverseEdges() {
        var reads = new CoarseDependencies(new World());
        reads.receiver(0, 0, 0); reads.cell(1000, 0, 0);
        for (int x = 16; x <= 64; x += 16) reads.receiver(x, 0, 0);
        var topology = new Topology(
            new Tile[]{Tile.at(0, 0, 0), Tile.at(16, 0, 0), Tile.at(32, 0, 0),
                Tile.at(48, 0, 0), Tile.at(16, 1, 0), Tile.at(64, 0, 0)},
            new int[][]{{}, {0}, {1}, {2}, {}, {4}}, new short[6]);
        var coverage = reads.snapshot(2, topology).coverage();
        coverage.revoke(DirtyRegions.empty().block(1000, 0, 0));
        assertFalse(coverage.validAt(0, 0, 0));
        assertFalse(coverage.validAt(16, 0, 0));
        assertFalse(coverage.validAt(32, 0, 0));
        assertTrue(coverage.validAt(48, 0, 0), "two Jacobi orders cannot reach a third donor hop");
        assertTrue(coverage.validAt(64, 0, 0), "independent groups that share a tile cannot bridge donor paths");
    }

    @Test void angularInvalidationRespectsExactFacesAndHalfFloatPrecision() {
        var reads = new CoarseDependencies(new World());
        reads.receiver(0, 0, 0); reads.cell(1, 4, 0);
        var tiles = new Tile[]{Tile.at(0, 0, 0), Tile.at(16, 0, 0), Tile.at(32, 0, 0)};
        var shapes = new short[]{
            Topology.groupFaces(CoarseField.key(0, 0, 0, 1), 1),
            Topology.groupFaces(CoarseField.key(16, 0, 0, 2), 1),
            Topology.groupFaces(CoarseField.key(32, 0, 0, 1), 1)
        };
        var topology = new Topology(tiles, new int[][]{{}, {0}, {1}}, shapes,
            new short[][]{{}, {64}, {64}});
        var proof = new float[]{
            1, 0, 1, 1, 0, 0, 0,
            1, 0, 0.00001f, 0.00001f, 0, 0, 0,
            1, 0, 0.00001f, 0.00001f, 0, 0, 0
        };
        float[] zero = new float[3];
        var atlas = new CoarseAtlas(List.of(
            new CoarseAtlas.Face(0, 0, 0, 1, zero, zero, zero, 0, false, 0, false),
            new CoarseAtlas.Face(16, 0, 0, 2, zero, zero, zero, 0, false, 0, false),
            new CoarseAtlas.Face(16, 0, 0, 1, zero, zero, zero, 0, false, 0, false),
            new CoarseAtlas.Face(32, 0, 0, 1, zero, zero, zero, 0, false, 0, false)));
        var precise = reads.snapshot(2, topology, proof).coverage(atlas);
        assertTrue(precise.revoke(DirtyRegions.empty().voxel(1, 4, 0)));
        assertFalse(precise.validAt(0, 0, 0, 1));
        assertFalse(precise.validAt(16, 0, 0, 2));
        assertTrue(precise.validAt(16, 0, 0, 1));
        assertTrue(precise.validAt(32, 0, 0, 1));

        var known = new byte[]{1, 1, 1};
        int gridBytes = known.length * CoarseDependencies.MASK_BYTES_PER_SECTION;
        var packed = ByteBuffer.allocate(gridBytes + precise.faceMaskBytes());
        CoarseDependencies.mask(known, 0, 0, 0, 3, 1, 1, packed, null, precise);
        assertEquals(129, Byte.toUnsignedInt(packed.get(CoarseDependencies.MASK_BYTES_PER_SECTION)));
        assertEquals(1, Byte.toUnsignedInt(packed.get(2 * CoarseDependencies.MASK_BYTES_PER_SECTION)));
        int slot = atlas.slot(16, 0, 0, 2);
        assertNotEquals(0, packed.get(gridBytes + slot / 8) & (1 << (slot & 7)));
    }

    @Test void skyHeightsAndEmptyEmitterBinsAreDependencies() {
        var reads = new CoarseDependencies(new World());
        reads.receiver(0, 0, 0); reads.openSky(32, 80, 0);
        reads.receiver(128, 0, 0); reads.emitters(128, 1, 0);
        var dependencies = reads.snapshot(6);
        var sky = dependencies.coverage();
        sky.revoke(DirtyRegions.empty().column(2, 0));
        assertFalse(sky.validAt(0, 0, 0)); assertTrue(sky.validAt(128, 0, 0));
        var source = dependencies.coverage();
        source.revoke(DirtyRegions.empty().block(144, 4, 0));
        assertTrue(source.validAt(0, 0, 0)); assertFalse(source.validAt(128, 0, 0));
    }

    @Test void geometricLinkReadSeedsOnlyTheGroupThatMadeIt() {
        var reads = new CoarseDependencies(new World());
        reads.linkGroups(4);
        reads.receiver(0, 0, 0); reads.link(0); reads.cell(8, 8, 8);
        reads.finishLinkRay(true, false);
        reads.receiver(0, 1, 0); reads.link(1); reads.cell(8, 8, 9);
        reads.finishLinkRay(false, true);
        reads.cell(8, 8, 8); reads.finishLinkRay(false, false);
        reads.receiver(16, 0, 0); reads.link(2); reads.cell(9, 8, 8);
        reads.finishLinkRay(false, true);
        reads.receiver(32, 0, 0); reads.link(3); reads.cell(9, 8, 8);
        reads.finishLinkRay(false, true);
        reads.finishLink();
        var topology = new Topology(new Tile[]{Tile.at(0, 0, 0), Tile.at(0, 1, 0),
            Tile.at(16, 0, 0), Tile.at(32, 0, 0)}, new int[][]{{}, {}, {1}, {0}}, new short[4]);

        var coverage = reads.snapshot(6, topology).coverage();
        coverage.revoke(DirtyRegions.empty().voxel(8, 8, 8));
        assertFalse(coverage.validAt(0, 0, 0));
        assertTrue(coverage.validAt(16, 0, 0));
        assertFalse(coverage.validAt(32, 0, 0));
    }

    @Test void editedDonorRayCanRemoveIndirectLightButKeepsItsReceiversPrimaryContribution() {
        var reads = new CoarseDependencies(new World());
        reads.linkGroups(2);
        reads.receiver(0, 0, 0);
        reads.link(0);
        reads.cell(8, 8, 8);
        reads.finishLinkRay(false, true);
        reads.cell(9, 8, 8);
        reads.finishLinkRay(true, false);
        reads.link(1);
        reads.finishLink();
        var tiles = new Tile[]{Tile.at(0, 0, 0), Tile.at(16, 0, 0)};
        var shapes = new short[]{
            Topology.groupFaces(CoarseField.key(0, 0, 0, 1), 1),
            Topology.groupFaces(CoarseField.key(16, 0, 0, 1), 1)
        };
        var topology = new Topology(tiles, new int[][]{{}, {0}}, shapes,
            new short[][]{{}, {(short) 32768}});
        var proof = new float[]{
            2, 0, 1, 1, 0.25f, 1.2f, 0,
            1, 0, 0.5f, 0.1f, 0, 0, 0
        };
        float[] zero = new float[3];
        var atlas = new CoarseAtlas(List.of(
            new CoarseAtlas.Face(0, 0, 0, 1, zero, zero, zero, 0, false, 0, false),
            new CoarseAtlas.Face(16, 0, 0, 1, zero, zero, zero, 0, false, 0, false)));

        var first = reads.snapshot(1, topology, proof);
        var donorEdit = DirtyRegions.empty().voxel(8, 8, 8);
        var coverage = first.coverage(atlas);
        coverage.revoke(donorEdit);
        assertFalse(coverage.validAt(0, 0, 0, 1));
        assertTrue(coverage.validAt(16, 0, 0, 1));

        var skyEdit = DirtyRegions.empty().voxel(9, 8, 8);
        coverage = first.coverage(atlas);
        coverage.revoke(skyEdit);
        assertFalse(coverage.validAt(16, 0, 0, 1), "losing a sky ray can change primary at the first order");

        coverage = reads.snapshot(2, topology, proof).coverage(atlas);
        coverage.revoke(donorEdit);
        assertFalse(coverage.validAt(16, 0, 0, 1), "the lost indirect contribution can reach the following order");

        var weakerSky = proof.clone();
        weakerSky[5] = 0.1f;
        coverage = reads.snapshot(1, topology, weakerSky).coverage(atlas);
        coverage.revoke(skyEdit);
        assertFalse(coverage.validAt(0, 0, 0, 1));
        assertTrue(coverage.validAt(16, 0, 0, 1), "the receiver retains its separate beam contribution");
    }

    @Test void heldRemovalTracksItsReachBeforeBouncePropagation() {
        var world = new World(); world.floor(0); world.floor(128);
        world.held = List.of(new HeldLight(.5, 2.5, .5, 2, 1, .5f, 12));
        var field = solve(world, DARK, Quality.FULL);
        var coverage = field.dependencies().coverage();
        var latestPose = List.of(new HeldLight(64.5, 2.5, .5, 2, 1, .5f, 12));
        var removal = CoarseDependencies.heldRemoval(latestPose, List.of(), world.held, world.held);
        coverage.revoke(removal);
        assertFalse(coverage.validAt(0, 0, 0), "removal revokes the displayed old position, not just the latest pose");
        assertTrue(coverage.validAt(128, 0, 0));
        assertTrue(CoarseDependencies.heldRemoval(world.held, latestPose, world.held, List.of()).isEmpty(),
            "ordinary held movement keeps completed light until replacement");
    }

    @Test void voxelEditsKeepIndependentReceiversInTheSameSection() {
        var reads = new CoarseDependencies(new World());
        reads.receiver(1, 0, 1); reads.cell(-1, 3, 1);
        reads.receiver(9, 0, 1); reads.cell(-1, 3, 0);
        reads.receiver(13, 0, 1); reads.openSky(-1, 3, 1);
        var snapshot = reads.snapshot(6);
        var coverage = snapshot.coverage();
        assertTrue(coverage.revoke(DirtyRegions.empty().voxel(-1, 3, 1)));
        assertFalse(coverage.validAt(1, 0, 1));
        assertTrue(coverage.validAt(9, 0, 1));
        assertTrue(coverage.validAt(13, 0, 1));
        var height = snapshot.coverage();
        assertTrue(height.revoke(DirtyRegions.empty().skyVoxel(-1, 3, 1)));
        assertTrue(height.validAt(1, 0, 1));
        assertFalse(height.validAt(13, 0, 1));
    }

    @Test void warmRestartCannotMutateAnOlderEndpointsDependencies() {
        var world = new World(); world.floor(0);
        var field = solve(world, new Sun(0, 1, 0, 1), Quality.FULL);
        var old = field.dependencies().coverage();
        field.restart(world, BEAM); finish(field);
        var next = field.dependencies().coverage();
        var remoteRaySection = DirtyRegions.empty().block(29, 40, 0);
        old.revoke(remoteRaySection); next.revoke(remoteRaySection);
        assertTrue(old.validAt(0, 0, 0));
        assertFalse(next.validAt(0, 0, 0));
    }

    @Test void masksPreserveWorldCoordinatesAndUnknownStatesAcrossRecenter() {
        var reads = new CoarseDependencies(new World());
        reads.receiver(-16, 0, 0); reads.cell(-16, 0, 0);
        var coverage = reads.snapshot(4).coverage();
        coverage.revoke(DirtyRegions.empty().block(-16, 0, 0));
        byte[] shifted = {0, 1, 1};
        var tiles = ByteBuffer.allocate(3 * CoarseDependencies.MASK_BYTES_PER_SECTION);
        CoarseDependencies.mask(shifted, -2, 0, 0, 3, 1, 1, tiles, coverage, coverage);
        int section = CoarseDependencies.MASK_BYTES_PER_SECTION;
        assertEquals(0, tiles.get(0));
        assertEquals(7, tiles.get(section));
        assertEquals(1, tiles.get(section + 1));
        assertEquals(1, tiles.get(section * 2));
        assertThrows(IllegalArgumentException.class,
            () -> CoarseDependencies.mask(new byte[0], 0, 0, 0, 1, 1, 1, ByteBuffer.allocate(CoarseDependencies.MASK_BYTES_PER_SECTION), null, null));
    }
}
