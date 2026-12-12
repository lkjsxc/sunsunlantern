package io.github.lkjsxc.sunsunlantern.core;

import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * Transient arrays for one active coarse solve. A tile keeps its topology when
 * parked, but none of these arrays. Only the worker holding the lease may use
 * its buffers; immutable snapshots and atlases never refer to them.
 */
public final class CoarseFieldBuffers {
    private int[] emission, table, movedAt;
    private short[] detail;
    private byte[] air;
    private float[] primary;
    private final float[][] orders = new float[3][], smoothing = new float[2][];
    private long allocations;

    // Only valid during one geometry solve. A later solve can close any of these cells.
    byte[] air(int length) {
        if (air == null || air.length < length) {
            air = new byte[length];
            allocations++;
        } else Arrays.fill(air, 0, length, (byte) 0);
        return air;
    }

    int[] emission(int length) {
        if (emission == null || emission.length < length) {
            emission = new int[room(emission == null, length)];
            allocations++;
        }
        return emission; // Every member is written by primaryStep.
    }

    // A later solve can restart at a different quality and reuse any worker's bank.
    int[] movedAt(int length) {
        if (movedAt == null || movedAt.length < length) {
            movedAt = new int[room(movedAt == null, length)];
            allocations++;
        } else Arrays.fill(movedAt, 0, length, 0);
        return movedAt;
    }

    int[] table(int length) {
        if (table == null || table.length < length) {
            table = new int[length];
            allocations++;
        } else Arrays.fill(table, 0, length, 0);
        return table;
    }

    short[] detail(int length) {
        if (detail == null || detail.length < length) {
            detail = new short[room(detail == null, length)];
            allocations++;
        }
        return detail; // Written by detailStep, or cleared when detail is off.
    }

    float[] primary(int length) {
        if (primary == null || primary.length < length) {
            primary = new float[room(primary == null, length)];
            allocations++;
        }
        return primary; // All nine components of every face are written before bouncing.
    }

    float[] order(int slot, int length) {
        return floats(orders, slot, length);
    }

    float[] smoothing(int slot, int length) {
        return floats(smoothing, slot, length);
    }

    private float[] floats(float[][] arrays, int slot, int length) {
        float[] array = arrays[slot];
        if (array == null || array.length < length) {
            arrays[slot] = array = new float[room(array == null, length)];
            allocations++;
        }
        return array;
    }

    /**
     * The length to make an array that must hold this many. A bank's first arrays are as long as its first
     * tile needs; one that has to grow takes a quarter more, or it would be made again for every tile a
     * little larger than the last, each time an array the collector sets apart.
     */
    private static int room(boolean first, int length) {
        return first ? length : (int) Math.min(Integer.MAX_VALUE - 8L, length + (length >> 2));
    }

    // Conservative accounting of payload, headers and the bank's references.
    long bytes() {
        long bytes = 128;
        if (air != null) bytes += 32L + air.length;
        if (emission != null) bytes += 32L + 4L * emission.length;
        if (movedAt != null) bytes += 32L + 4L * movedAt.length;
        if (table != null) bytes += 32L + 4L * table.length;
        if (detail != null) bytes += 32L + 2L * detail.length;
        if (primary != null) bytes += 32L + 4L * primary.length;
        for (float[] array : orders) if (array != null) bytes += 32L + 4L * array.length;
        for (float[] array : smoothing) if (array != null) bytes += 32L + 4L * array.length;
        return bytes;
    }

    long allocations() { return allocations; }

    /** World/quality-scoped cache of idle banks, bounded by both count and bytes. */
    public static final class Pool implements AutoCloseable {
        private final int maxBanks;
        private final long maxBytes;
        private final ArrayDeque<CoarseFieldBuffers> free = new ArrayDeque<>();
        private long retained;
        private boolean closed;

        public Pool(int maxBanks, long maxBytes) {
            if (maxBanks < 0 || maxBytes < 0) throw new IllegalArgumentException("negative buffer cache limit");
            this.maxBanks = maxBanks;
            this.maxBytes = maxBytes;
        }

        public synchronized Lease borrow() {
            if (closed) throw new IllegalStateException("coarse buffer cache is closed");
            var buffers = free.pollFirst();
            if (buffers == null) buffers = new CoarseFieldBuffers();
            else retained -= buffers.bytes();
            return new Lease(this, buffers);
        }

        private synchronized void recycle(CoarseFieldBuffers buffers) {
            long bytes = buffers.bytes();
            if (!closed && free.size() < maxBanks && bytes <= maxBytes - retained) {
                free.addFirst(buffers);
                retained += bytes;
            }
        }

        synchronized long retainedBytes() { return retained; }

        /** Old jobs may finish after reset, but their returned banks cannot repopulate this cache. */
        @Override public synchronized void close() {
            closed = true;
            free.clear();
            retained = 0;
        }
    }

    /**
     * A worker-confined lease. Recycle only after the field has parked and
     * dropped every alias; cancellation/failure instead discards the bank.
     */
    public static final class Lease implements AutoCloseable {
        private final Pool pool;
        private CoarseFieldBuffers buffers;

        private Lease(Pool pool, CoarseFieldBuffers buffers) {
            this.pool = pool;
            this.buffers = buffers;
        }

        public CoarseFieldBuffers buffers() {
            if (buffers == null) throw new IllegalStateException("coarse buffer lease is closed");
            return buffers;
        }

        public void recycle() {
            var returned = buffers();
            buffers = null;
            pool.recycle(returned);
        }

        @Override public void close() { buffers = null; }
    }
}
