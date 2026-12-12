package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lkjsxc.sunsunlantern.core.CoarseField.Bounds;
import io.github.lkjsxc.sunsunlantern.core.CoarseLinkCache.Cursor;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;

final class CoarseLinkCacheCursorTest {
    // Equal by value, but only identity certifies the halo.
    private record Token() {}

    // Immutable synthetic evidence; the cursor stream is supplied directly, not traced.
    private record Snapshot(CoarseLinkCache linkCache, Token stable, Token east)
        implements CoarseLinkCache.Scene {
        public Object linkToken(int x, int y, int z) { return x == 1 ? east : stable; }
        public List<Bounds> receiverRegions() { return List.of(); }
        public int cell(int x, int y, int z) { return VoxelTransport.AIR; }
        public boolean openSky(int x, int y, int z) { return true; }
        public List<VoxelTransport.Emitter> emitters(int x, int y, int z) { return List.of(); }
    }

    private static Cursor cursor(Snapshot scene, int section) {
        var result = CoarseLinkCache.cursor(scene,
            List.of(new Bounds(section * 16, 0, 0, 16, 16, 16)), Quality.FAST, 1, 8);
        assertNotNull(result);
        return result;
    }

    // Two one-member groups with no donor hits and distinct raw sky words.
    private static int sky(int value) { return Float.floatToRawIntBits(value / 100f); }

    private static void writeBody(Cursor cursor, int value) {
        assertTrue(cursor.recording());
        cursor.endHits();
        cursor.append(sky(value));
        cursor.append(sky(value + 1));
    }

    private static void readBody(Cursor cursor, int value) {
        assertEquals(0, cursor.next(), "hit count");
        assertEquals(sky(value), cursor.next(), "first sky word");
        assertEquals(sky(value + 1), cursor.next(), "second sky word");
    }

    private static void secondGroup(Cursor cursor, int section, int value, boolean hit) {
        assertEquals(hit, cursor.begin(section * 16 + 1, 0, 0));
        if (hit) readBody(cursor, value + 2);
        else writeBody(cursor, value + 2);
    }

    private static Cursor pending(Snapshot scene, int section, int value) {
        var cursor = cursor(scene, section);
        assertFalse(cursor.begin(section * 16, 0, 0));
        writeBody(cursor, value);
        secondGroup(cursor, section, value, false);
        return cursor;
    }

    private static Cursor pin(Snapshot scene, int section, int value) {
        var cursor = cursor(scene, section);
        assertTrue(cursor.begin(section * 16, 0, 0));
        readBody(cursor, value);
        return cursor;
    }

    @Test void pinnedStreamsSurviveLateCanceledPublicationAndEviction(TestReporter reporter) {
        // A deliberately tiny per-cache budget to exercise eviction cheaply. It is not a heap bound.
        var cache = new CoarseLinkCache(2500);
        var stable = new Token();
        var old = new Snapshot(cache, stable, new Token());
        var current = new Snapshot(cache, stable, new Token());
        assertEquals(old.east(), current.east());
        assertNotSame(old.east(), current.east());

        var oldPending = pending(old, 0, 11);
        pending(current, 0, 22).finish();
        // Both readers consume their first group while the older writer is outstanding.
        var first = pin(current, 0, 22);
        pending(current, 4, 33).finish();
        var second = pin(current, 4, 33);
        assertFalse(cursor(old, 0).begin(0, 0, 0), "old evidence must reject newer stream");

        // Model cancellation after the worker's last poll, before section finish.
        var canceled = new CompletableFuture<Integer>();
        assertTrue(canceled.cancel(false));
        oldPending.finish();
        assertFalse(canceled.complete(11));

        // Late publication is allowed to replace or preserve the newer entry. A miss is
        // a retrace cost, never permission to consume a stream from another snapshot.
        var oldProbe = cursor(old, 0);
        boolean oldHit = oldProbe.begin(0, 0, 0);
        if (oldHit) {
            readBody(oldProbe, 11);
            secondGroup(oldProbe, 0, 11, true);
        }
        var currentProbe = cursor(current, 0);
        boolean currentHit = currentProbe.begin(0, 0, 0);
        if (currentHit) readBody(currentProbe, 22);
        else writeBody(currentProbe, 22);
        secondGroup(currentProbe, 0, 22, currentHit);
        currentProbe.finish();
        assertFalse(cursor(old, 0).begin(0, 0, 0), "current stream must reject old evidence");

        // Disjoint publications exhaust the small budget even after the readers' MRU touches.
        long evictions = cache.stats().evicted();
        for (int section = 8; section < 14; section++) pending(current, section, 40 + section).finish();
        assertTrue(cache.stats().evicted() > evictions);
        assertFalse(cursor(current, 0).begin(0, 0, 0), "first key evicted");
        assertFalse(cursor(current, 4).begin(64, 0, 0), "second key evicted");
        // The existing readers still own their original selected words; neither re-looks up.
        secondGroup(first, 0, 22, true);
        secondGroup(second, 4, 33, true);
        first.finish();
        second.finish();

        reporter.publishEntry(Map.of(
            "late-old-misses", oldHit ? "0" : "1",
            "late-current-misses", currentHit ? "0" : "1",
            "post-eviction-misses", "2",
            "budget-evictions", Long.toString(cache.stats().evicted() - evictions)));
    }
}
