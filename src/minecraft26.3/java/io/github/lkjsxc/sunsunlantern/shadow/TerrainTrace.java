package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.LanternClient;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.zip.GZIPOutputStream;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.Fluids;

/**
 * Opt-in diagnostic at the immutable capture boundary. This deliberately includes recording I/O in
 * the observed timeline. Never time the client with recording on. Replayers live outside the mod.
 */
final class TerrainTrace implements AutoCloseable {
    static final String PROPERTY = "sunsunlantern.terrainTrace";
    static final int MAGIC = 0x53554e02;
    static final TerrainTrace LIVE = start();
    enum Kind {
        RESET, CLEAR, MOVE, FRAME, PENDING, REFUSED, ACKNOWLEDGED, UNLOAD, LOAD, CAPTURED, WITHDRAWN,
        REVOKED, PUBLISH, HEIGHT_WINDOW, HEIGHT, HEIGHT_PENDING, END
    }

    private static TerrainTrace start() {
        String path = System.getProperty(PROPERTY);
        if (path == null || path.isBlank()) return null;
        try {
            var trace = new TerrainTrace(Path.of(path), System::nanoTime);
            Runtime.getRuntime().addShutdownHook(new Thread(trace::close, "Sunsun Lantern terrain trace"));
            return trace;
        } catch (IOException failure) {
            LanternClient.LOGGER.warn("Cannot start terrain trace", failure);
            return null;
        }
    }

    // Never pin images, shared arrays or gather tokens for the rest of a flight.
    private static final class Key extends WeakReference<Object> {
        final int hash;
        Key(Object value, ReferenceQueue<Object> queue) {
            super(value, queue);
            hash = System.identityHashCode(value);
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            return other == this || other instanceof Key key && get() != null && refersTo(key.get());
        }
    }

    private final ReferenceQueue<Object> collected = new ReferenceQueue<>();
    private final Map<Key, Integer> ids = new HashMap<>();
    private final Map<Key, byte[]> flags = new HashMap<>();
    private final LongSupplier clock;
    private final DataOutputStream out;
    private final long[] deadlines = new long[2];
    private int serial, generation;
    private long revision, heightDeadline;
    private boolean closed;
    // The render thread admits one client edit and one incremental coarse capture at a time.
    byte edited;
    final byte[] scratch = new byte[4096];

    TerrainTrace(Path path, LongSupplier clock) throws IOException {
        this.clock = clock;
        out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(
            Files.newOutputStream(path, StandardOpenOption.CREATE_NEW)), 1 << 16));
        out.writeInt(MAGIC);
    }

    // Motion blocking and water level cannot be recovered from the transport material alone.
    static byte flag(BlockState state) {
        var fluid = state.getFluidState();
        int water = fluid.getType() == Fluids.WATER || fluid.getType() == Fluids.FLOWING_WATER
            ? fluid.getAmount() : 0;
        return (byte) (water | (Heightmap.Types.MOTION_BLOCKING.isOpaque().test(state) ? 16 : 0));
    }

    synchronized void remember(ShadowVolume.TransportSection data, byte[] values) {
        if (values != null) {
            collect();
            flags.put(new Key(data, collected), values);
        }
    }

    synchronized void patch(ShadowVolume.TransportSection before, ShadowVolume.TransportSection next,
                            int cell, byte value) {
        byte[] values = flags.get(new Key(before, null));
        if (cell >= 0) {
            values = values == null ? new byte[4096] : values.clone();
            values[cell] = value;
        }
        remember(next, values);
    }

    private void collect() {
        for (var key = collected.poll(); key != null; key = collected.poll()) {
            ids.remove(key);
            flags.remove(key);
        }
    }

    // A negative ID defines the object. Subsequent uses reference it by positive ID.
    private int id(Object value) {
        if (value == null) return 0;
        collect();
        Key key = new Key(value, collected);
        Integer prior = ids.putIfAbsent(key, serial + 1);
        return prior == null ? -(++serial) : prior;
    }

    private void array(Object value) throws IOException {
        int key = id(value);
        out.writeInt(key);
        if (key >= 0) return;
        if (value instanceof byte[] bytes) {
            out.writeInt(bytes.length);
            out.write(bytes);
        } else {
            int[] ints = (int[]) value;
            out.writeInt(ints.length);
            for (int i : ints) out.writeInt(i);
        }
    }

    private void image(CoarseScene.Image image) throws IOException {
        int key = id(image);
        out.writeInt(key);
        if (key >= 0) return;
        var data = image.data();
        out.writeInt(Math.abs(id(image.identity())));
        out.writeBoolean(image.archived());
        out.writeBoolean(image.receivers());
        array(data.cells());
        array(data.index());
        array(data.palette());
        out.writeInt(data.bits());
        array(data.tops());
        array(flags.get(new Key(data, null)));
        out.writeInt(image.sources().size());
        for (var source : image.sources()) {
            out.writeInt(source.x()); out.writeInt(source.y()); out.writeInt(source.z());
            out.writeInt(source.offsetX()); out.writeInt(source.offsetY()); out.writeInt(source.offsetZ());
            out.writeInt(source.emission()); out.writeInt(source.palette()); out.writeBoolean(source.flame());
            out.writeByte(source.support().ordinal()); out.writeBoolean(source.surface());
            out.writeByte(source.spill().ordinal());
        }
    }

    void mark(Kind kind, int level, int x, int y, int z, int... extra) {
        write(kind, level, x, y, z, 0, null, null, extra);
    }

    synchronized void frame(int level, int x, int y, int z, long deadline) {
        deadlines[level] = deadline;
        mark(Kind.FRAME, level, x, y, z);
    }

    synchronized void height(int shift, int x, int floor, int z, TerrainProvider.HeightTile tile, long deadline) {
        heightDeadline = deadline;
        write(tile == null ? Kind.HEIGHT_PENDING : Kind.HEIGHT, shift, x, floor, z, 0, null, tile);
    }

    synchronized void write(Kind kind, int level, int x, int y, int z, long edit,
                            CoarseScene.Image section, TerrainProvider.HeightTile tile, int... extra) {
        if (closed) return;
        try {
            if (kind == Kind.RESET) {
                generation++;
                deadlines[0] = deadlines[1] = 0;
            }
            out.writeByte(kind.ordinal());
            out.writeLong(clock.getAsLong());
            out.writeInt(generation);
            out.writeLong(++revision);
            out.writeInt(level); out.writeInt(x); out.writeInt(y); out.writeInt(z);
            out.writeLong(edit);
            out.writeLong(switch (kind) {
                case HEIGHT, HEIGHT_PENDING -> heightDeadline;
                case HEIGHT_WINDOW, MOVE, RESET, CLEAR, REFUSED, LOAD, UNLOAD, END -> 0;
                default -> deadlines[level];
            });
            if (kind == Kind.PUBLISH) deadlines[level] = 0;
            out.writeByte(extra.length);
            for (int field : extra) out.writeInt(field);
            if (kind == Kind.CAPTURED) image(section);
            if (kind == Kind.HEIGHT) for (int i = 0; i < 4096; i++) out.writeFloat(tile.top(i));
        } catch (IOException failure) {
            closed = true;
            try { out.close(); } catch (IOException ignored) {}
            LanternClient.LOGGER.warn("Incomplete terrain trace", failure);
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        mark(Kind.END, 0, 0, 0, 0);
        closed = true;
        try { out.close(); } catch (IOException failure) {
            LanternClient.LOGGER.warn("Incomplete terrain trace", failure);
        }
    }
}
