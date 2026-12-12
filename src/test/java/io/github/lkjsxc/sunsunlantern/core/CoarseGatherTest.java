package io.github.lkjsxc.sunsunlantern.core;

import static io.github.lkjsxc.sunsunlantern.core.VoxelTransport.*;
import static org.junit.jupiter.api.Assertions.*;

import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import java.util.List;
import org.junit.jupiter.api.Test;

final class CoarseGatherTest {
    private static final int POST = shape(new float[]{.375f, 0, .375f, .625f, 1, .625f});

    /** A known box with opaque, partial and shaped contacts, surrounded by missing sections. */
    private record Terrain(int origin, boolean empty) implements Scene {
        @Override public int cell(int x, int y, int z) {
            x -= origin; y -= origin; z -= origin;
            if (empty || Math.abs(x) + Math.abs(y) + Math.abs(z) <= 1) return AIR;
            if (Math.max(Math.max(Math.abs(x), Math.abs(y)), Math.abs(z)) > 10) return UNKNOWN;
            int hash = (x * 73856093 ^ y * 19349663 ^ z * 83492791);
            return switch (hash & 31) {
                case 0, 1, 2 -> DIFFUSE | (hash & 0xffffff);
                case 3 -> LEAVES;
                case 4 -> POST;
                case 5 -> BLOCKER;
                default -> AIR;
            };
        }
        @Override public boolean openSky(int x, int y, int z) { return y > origin && x >= origin; }
        @Override public boolean openSkyEdge(int x, int y, int z, int nx, int nz) { return z < origin; }
        @Override public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
    }

    @Test void aSideContactAtATiedCrossingStillBlocksTheRay() {
        var scene = new Scene() {
            @Override public int cell(int x, int y, int z) {
                return x == 1 && y == 1 && z == 0 ? DIFFUSE : AIR;
            }
            @Override public boolean openSky(int x, int y, int z) { return true; }
            @Override public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        var bounds = new CoarseField.Bounds(0, 0, 0, 16, 16, 16);
        var gather = new CoarseGather(bounds, new CoarseFieldBuffers(), 12);
        gather.select(new double[][]{{.5, .5, Math.sqrt(.5)}}, 1);
        var ray = new Ray();
        assertEquals(OCCLUDED, gather.cast(scene, ray, 0, 0, 0, 0));
        assertTrue(ray.fullCubeHit);
        assertEquals(1, ray.casts);
    }

    @Test void everyQuadratureMatchesTheVoxelWalkAtEveryCellScale() {
        var buffers = new CoarseFieldBuffers();
        for (var quality : Quality.values()) for (int level = 0; level <= 4; level++) {
            double reach = (double) quality.transportReach() / (1 << level);
            for (int origin : new int[]{-29_999_999, -1, 0, 16_777_216}) for (boolean empty : new boolean[]{true, false}) {
                var scene = new Terrain(origin, empty);
                var bounds = new CoarseField.Bounds(origin, origin, origin, 16, 16, 16);
                var gather = new CoarseGather(bounds, buffers, reach);
                var reference = new Ray();
                var actual = new Ray();
                reference.cellBlocks = actual.cellBlocks = 1 << level;
                for (int n = 0; n < 6; n++) {
                    for (var directions : List.of(quality.ordinaryDirections(), quality.nearDirections(),
                        quality.cornerDirections(), quality.gapDirections(), quality.risingSkyDirections(n))) {
                        gather.select(directions, n);
                        for (int i = 0; i < directions.length; i++) {
                            var d = directions[i];
                            int expected = VoxelTransport.gather(scene, reference, point(origin, DX[n]),
                                point(origin, DY[n]), point(origin, DZ[n]), n, d[0], d[1], d[2], reach);
                            assertEquals(expected, gather.cast(scene, actual, origin, origin, origin, i));
                            assertEquals(reference.casts, actual.casts);
                            assertEquals(reference.fullCubeHit, actual.fullCubeHit);
                            assertEquals(reference.crossedPartial, actual.crossedPartial);
                            assertEquals(reference.keptRed, actual.keptRed);
                            assertEquals(reference.keptGreen, actual.keptGreen);
                            assertEquals(reference.keptBlue, actual.keptBlue);
                            if (diffuse(expected)) {
                                assertEquals(reference.x, actual.x);
                                assertEquals(reference.y, actual.y);
                                assertEquals(reference.z, actual.z);
                                assertEquals(reference.normal, actual.normal);
                            }
                        }
                    }
                }
            }
        }
    }
}
