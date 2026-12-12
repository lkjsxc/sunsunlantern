package io.github.lkjsxc.sunsunlantern.core;

import static io.github.lkjsxc.sunsunlantern.core.VoxelTransport.*;
import static org.junit.jupiter.api.Assertions.*;

import io.github.lkjsxc.sunsunlantern.core.CoarseField.Bounds;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import java.util.List;
import org.junit.jupiter.api.Test;

final class CoarseLinkCacheTest {
    private static final Bounds WEST = new Bounds(-16, 0, 0, 32, 16, 16);
    private static final Bounds EAST = new Bounds(0, 0, 0, 32, 16, 16);
    private static final Bounds BOTH = new Bounds(-16, 0, 0, 48, 16, 16);
    private static final Sun SUN = new Sun(-.3, 1, .2, 1);
    private static final long LIMIT = 2L << 20;

    // All tokens compare equal by value. Only the same object certifies unchanged evidence.
    private record Token() {}
    private static final class Sections implements CoarseLinkCache.Scene {
        final Token fixed = new Token();
        Token east = new Token();
        Token farCorner = new Token();
        CoarseLinkCache cache = new CoarseLinkCache(LIMIT);
        boolean shutter, lamp, gap;

        public List<Bounds> receiverRegions() {
            return List.of(new Bounds(-16, 0, 0, 16, 16, 16), new Bounds(0, 0, 0, 16, 16, 16),
                new Bounds(16, 0, 0, 16, 16, 16));
        }
        public CoarseLinkCache linkCache() { return cache; }
        public Object linkToken(int x, int y, int z) {
            if (x == 2 && y == 2 && z == 2) return farCorner;
            return x == 1 ? (gap ? null : east) : fixed;
        }

        public int cell(int x, int y, int z) {
            if (gap && x >> 4 == 1) return UNKNOWN;
            if (x < -16 || x >= 32 || z < 1 || z > 14 || y < 0 || y > 10) return AIR;
            if (x == 18 && y > 0) return DIFFUSE | 0xecaa83;
            if (x == 16 && y == 8 && shutter) return DIFFUSE | 0x333333;
            if (x == 9 && y == 7 && z == 8) return LEAVES;
            return y == 0 || x == 12 && y <= 6 || x == -3 ? DIFFUSE | 0xbababa : AIR;
        }
        public boolean openSky(int x, int y, int z) {
            return y > (x == 16 && shutter ? 8 : 0);
        }
        public List<Emitter> emitters(int x, int y, int z) {
            return lamp ? List.of(new Emitter(14.5, 4.5, 7.5, 1, .6f, .2f)) : List.of();
        }
    }

    private static CoarseField solve(Sections scene, Bounds bounds, Quality quality, int level) {
        var field = new CoarseField(scene, bounds, SUN, quality, level);
        while (!field.complete()) field.advance(500_000);
        return field;
    }

    private static CoarseField compare(Sections scene, Bounds bounds, Quality quality, int level, boolean reused) {
        var cache = scene.cache;
        scene.cache = null;
        var fresh = solve(scene, bounds, quality, level);
        scene.cache = cache;
        var result = solve(scene, bounds, quality, level);
        assertEquals(fresh.snapshot(), result.snapshot());
        assertEquals(fresh.primaryRays(), result.primaryRays());
        assertEquals(fresh.settlePasses(), result.settlePasses());
        if (reused) assertTrue(result.visibilityRays() < fresh.visibilityRays());
        else assertEquals(fresh.visibilityRays(), result.visibilityRays());
        return result;
    }

    @Test void bothDirectionsRemapDonorsEvenWhenTheFirstSolveExcludedThem() {
        for (var quality : Quality.values()) {
            var scene = new Sections();
            var west = compare(scene, WEST, quality, 0, false);
            var east = compare(scene, EAST, quality, 0, true);
            assertFalse(java.util.Arrays.equals(west.incident(12, 3, 7, 5), east.incident(12, 3, 7, 5)));
            compare(scene, WEST, quality, 0, true);
            compare(scene, BOTH, quality, 0, true);
            assertTrue(scene.cache.retainedBytes() > 0 && scene.cache.retainedBytes() <= LIMIT);
        }
    }

    @Test void matchingEvidenceSurvivesSourceChangesButNeverStaleOrMissingGeometry() {
        var scene = new Sections();
        compare(scene, EAST, Quality.FAST, 0, false);
        compare(scene, EAST, Quality.FULL, 0, false);
        compare(scene, EAST, Quality.FULL, 1, false);
        scene.lamp = true;
        var open = compare(scene, EAST, Quality.FULL, 0, true).snapshot();
        scene.shutter = true;
        scene.east = new Token();
        assertNotEquals(open, compare(scene, EAST, Quality.FULL, 0, false).snapshot());
        scene.gap = true;
        compare(scene, EAST, Quality.FULL, 0, false);
        scene.gap = false;
        scene.shutter = false;
        scene.east = new Token();
        assertEquals(open, compare(scene, EAST, Quality.FULL, 0, false).snapshot());
    }

    @Test void incompleteLastTokenCannotOverwritePublishedEvidence() {
        var scene = new Sections();
        var original = scene.farCorner;
        // WEST visits two sections. Only the second needs (2, 2, 2), last in its Full halo.
        compare(scene, WEST, Quality.FULL, 0, false);
        assertEquals(new CoarseLinkCache.Stats(2, 0, 0), scene.cache.stats());
        scene.farCorner = null;
        compare(scene, WEST, Quality.FULL, 0, true);
        assertEquals(new CoarseLinkCache.Stats(3, 1, 0), scene.cache.stats());
        scene.farCorner = original;
        compare(scene, WEST, Quality.FULL, 0, true);
        assertEquals(new CoarseLinkCache.Stats(5, 3, 0), scene.cache.stats());
        scene.farCorner = new Token();
        compare(scene, WEST, Quality.FULL, 0, true);
        assertEquals(new CoarseLinkCache.Stats(7, 4, 0), scene.cache.stats());
    }

    @Test void clippedAndOversizedSectionsFallBackToTracing() {
        var scene = new Sections();
        var part = new Bounds(1, 0, 0, 31, 16, 16);
        compare(scene, part, Quality.FAST, 0, false);
        assertEquals(0, scene.cache.retainedBytes());
        scene.cache = new CoarseLinkCache(128);
        compare(scene, EAST, Quality.FAST, 0, false);
        compare(scene, EAST, Quality.FAST, 0, false);
        assertEquals(0, scene.cache.retainedBytes());
    }
}
