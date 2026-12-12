package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * Optional, world-scoped reuse of sky samples and raw donor hits between overlapping solves.
 * The cache owns no fields or scenes. Only completed sections become visible to other workers.
 */
public final class CoarseLinkCache {
    public interface Scene extends CoarseField.RegionalScene {
        CoarseLinkCache linkCache();

        /**
         * An opaque, lightweight identity for this 16-cube in section coordinates. Equal identity
         * must guarantee identical cell, openSky and openSkyEdge answers, including evidence from
         * outside the section. Return null for missing or uncertified sections. A token must never
         * hold a reference to terrain, a snapshot or the world.
         */
        Object linkToken(int sx, int sy, int sz);
    }

    private record Key(int x, int y, int z, Quality quality, int cellBlocks) {}
    private record Entry(Object[] tokens, int[] words) {
        // Include key, map node and table slot, arrays and up to one plain Object per token.
        static long baseBytes(int tokenCount) { return 256L + 32L * tokenCount; }
        long bytes() { return baseBytes(tokens.length) + 4L * words.length; }

        boolean matches(Object[] current) {
            for (int i = 0; i < tokens.length; i++) if (tokens[i] != current[i]) return false;
            return true;
        }
    }

    private final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>(64, .75f, true);
    private final long limit;
    private long retained, eligible, reused, evicted;

    public CoarseLinkCache(long limit) {
        if (limit < 0) throw new IllegalArgumentException("negative link cache limit");
        this.limit = limit;
    }

    public synchronized long retainedBytes() { return retained; }

    /** Section visits with complete evidence, matching streams selected, and budget evictions. */
    public record Stats(long eligible, long reused, long evicted) {}
    public synchronized Stats stats() { return new Stats(eligible, reused, evicted); }

    private synchronized Entry lookup(Key key, Object[] tokens) {
        eligible++;
        var entry = entries.get(key);
        if (entry == null || !entry.matches(tokens)) return null;
        reused++;
        return entry;
    }

    private synchronized void publish(Key key, Entry entry) {
        if (entry.bytes() > limit) return;
        var old = entries.put(key, entry);
        if (old != null) retained -= old.bytes();
        retained += entry.bytes();
        while (retained > limit) {
            retained -= entries.pollFirstEntry().getValue().bytes();
            evicted++;
        }
    }

    static Cursor cursor(VoxelTransport.Scene scene, List<CoarseField.Bounds> regions,
                         Quality quality, int cellBlocks, double reach) {
        if (!(scene instanceof Scene certified)) return null;
        var cache = certified.linkCache();
        if (cache == null || cache.limit == 0) return null;
        // Scan and patch order inside a whole section are invariant. Aligned 2x2 patches
        // never cross its boundary. Clipping or arbitrary receiver subregions break this.
        int pad = (int) Math.ceil(reach) + 1;
        for (var region : regions) {
            if (((region.x() | region.y() | region.z()) & 15) != 0
                || region.width() != 16 || region.height() != 16 || region.depth() != 16) return null;
            // A wrapped world coordinate would lie outside the certified halo.
            if (region.x() < Integer.MIN_VALUE + pad || region.x() > Integer.MAX_VALUE - pad - 15
                || region.y() < Integer.MIN_VALUE + pad || region.y() > Integer.MAX_VALUE - pad - 15
                || region.z() < Integer.MIN_VALUE + pad || region.z() > Integer.MAX_VALUE - pad - 15) return null;
        }
        return new Cursor(certified, cache, quality, cellBlocks, (pad + 15) / 16);
    }

    /** One worker's sequential stream. A group stores a hit count, hit coordinates in ray
     * order, then the two raw sky floats of each member in lane order. */
    static final class Cursor {
        private final Scene scene;
        private final CoarseLinkCache cache;
        private final Quality quality;
        private final int cellBlocks, radius, maxWords;
        private final Object[] tokens;
        private Key key;
        private boolean recording;
        private int[] input, output = new int[256];
        private int pos, header;

        Cursor(Scene scene, CoarseLinkCache cache, Quality quality, int cellBlocks, int radius) {
            this.scene = scene;
            this.cache = cache;
            this.quality = quality;
            this.cellBlocks = cellBlocks;
            this.radius = radius;
            int span = 2 * radius + 1;
            tokens = new Object[span * span * span];
            // Stop recording before a section would exceed either the entry budget or the scratch cap.
            maxWords = Math.clamp((cache.limit - Entry.baseBytes(tokens.length)) / 4, 0, 65536);
        }

        boolean begin(int x, int y, int z) {
            int sx = x >> 4, sy = y >> 4, sz = z >> 4;
            if (key == null || key.x != sx || key.y != sy || key.z != sz) {
                finish();
                key = new Key(sx, sy, sz, quality, cellBlocks);
                pos = 0;
                input = null;
                // A complete scan overwrites every slot. A partial scan can neither look up nor record.
                int i = 0;
                for (int dy = -radius; dy <= radius; dy++)
                    for (int dz = -radius; dz <= radius; dz++)
                        for (int dx = -radius; dx <= radius; dx++) {
                            Object token = scene.linkToken(sx + dx, sy + dy, sz + dz);
                            if (token == null) return false;
                            tokens[i++] = token;
                        }
                var entry = cache.lookup(key, tokens);
                if (entry != null) input = entry.words;
                else recording = true;
            }
            if (input != null) return true;
            header = pos;
            append(0);
            return false;
        }

        int next() { return input[pos++]; }

        boolean recording() { return recording; }

        void hit(int x, int y, int z, int normal) {
            // Relative to the section origin. The longest reach is 18 cells.
            append(((x - (key.x << 4)) & 255) | ((y - (key.y << 4)) & 255) << 8
                | ((z - (key.z << 4)) & 255) << 16 | normal << 24);
        }

        void endHits() { output[header] = pos - header - 1; }

        void append(int word) {
            if (!recording) return;
            if (pos == maxWords) {
                recording = false;
                return;
            }
            if (pos == output.length) output = Arrays.copyOf(output, 2 * pos);
            output[pos++] = word;
        }

        void finish() {
            if (!recording) return;
            recording = false;
            cache.publish(key, new Entry(tokens.clone(), Arrays.copyOf(output, pos)));
        }
    }
}
