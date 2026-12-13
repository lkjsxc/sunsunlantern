package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Spill;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Support;
import io.github.lkjsxc.sunsunlantern.shadow.TerrainTrace.Kind;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/** Local, trusted recordings only. Both passes consume the very same immutable inputs. */
final class Tape {
    record Key(int level, int x, int y, int z) {
        boolean inside(CoarseScene.Bounds b) {
            return b != null && b.containsColumn(x, z, 0) && y >= b.y() && y < b.y() + b.height();
        }
    }

    record Input(int id, int geometry, CoarseScene.Image image, byte[] flags) {
        int flag(int index) { return flags == null ? 0 : flags[index]; }
    }

    record Event(Kind kind, long time, int generation, long revision, Key key, long edit, long deadline,
                 int[] extra, Input input, float[] heights) {
        CoarseScene.Bounds bounds() {
            return new CoarseScene.Bounds(key.x, key.y, key.z, extra[0], extra[1], extra[2], extra[3], extra[4]);
        }
        boolean change() { return kind == Kind.CAPTURED || kind == Kind.REVOKED || kind == Kind.WITHDRAWN; }
    }

    private final Map<Integer, Object> objects = new HashMap<>();
    private final Map<Integer, CoarseScene.Image> geometries = new HashMap<>();
    private final DataInputStream in;
    private Tape(DataInputStream in) { this.in = in; }

    static List<Event> read(Path file) throws IOException {
        try (var in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file)), 65536))) {
            if (in.readInt() != TerrainTrace.MAGIC) throw new IOException("Not a terrain trace");
            var reader = new Tape(in);
            List<Event> events = new ArrayList<>();
            long time = Long.MIN_VALUE;
            for (;;) {
                var event = reader.next();
                if (event.time < time || event.revision != events.size() + 1L) throw new IOException("out of order");
                time = event.time;
                if (event.kind == Kind.END) break;
                events.add(event);
            }
            if (in.read() != -1) throw new IOException("data after footer");
            return events;
        }
    }

    private Event next() throws IOException {
        var kind = Kind.values()[in.readUnsignedByte()];
        long time = in.readLong();
        int generation = in.readInt();
        long revision = in.readLong();
        var key = new Key(in.readInt(), in.readInt(), in.readInt(), in.readInt());
        long edit = in.readLong(), deadline = in.readLong();
        int[] extra = new int[in.readUnsignedByte()];
        for (int i = 0; i < extra.length; i++) extra[i] = in.readInt();
        Input input = kind == Kind.CAPTURED ? input(key.y) : null;
        float[] heights = kind == Kind.HEIGHT ? new float[4096] : null;
        if (heights != null) for (int i = 0; i < heights.length; i++) heights[i] = in.readFloat();
        return new Event(kind, time, generation, revision, key, edit, deadline, extra, input, heights);
    }

    private Object reference(int id) throws IOException {
        if (id != 0 && !objects.containsKey(id)) throw new IOException("undefined trace reference");
        return objects.get(id);
    }

    private Object array(boolean bytes) throws IOException {
        int id = in.readInt();
        if (id >= 0) return reference(id);
        int length = in.readInt();
        if (length < 0 || length > 4096) throw new IOException("invalid terrain array");
        if (bytes) {
            byte[] values = new byte[length];
            in.readFully(values);
            objects.put(-id, values);
            return values;
        }
        int[] values = new int[length];
        for (int i = 0; i < length; i++) values[i] = in.readInt();
        objects.put(-id, values);
        return values;
    }

    private Input input(int sy) throws IOException {
        int id = in.readInt();
        if (id >= 0) return (Input) reference(id);
        int geometry = in.readInt();
        boolean archived = in.readBoolean(), receivers = in.readBoolean();
        int[] cells = (int[]) array(false);
        byte[] index = (byte[]) array(true);
        int[] palette = (int[]) array(false);
        int bits = in.readInt();
        int[] tops = (int[]) array(false);
        byte[] flags = (byte[]) array(true);
        int count = in.readInt();
        List<Source> lights = new ArrayList<>();
        for (int i = 0; i < count; i++) lights.add(new Source(in.readInt(), in.readInt(), in.readInt(),
            in.readInt(), in.readInt(), in.readInt(), in.readInt(), in.readInt(), in.readBoolean(),
            Support.values()[in.readUnsignedByte()], in.readBoolean(), Spill.values()[in.readUnsignedByte()]));
        var transport = new ShadowVolume.TransportSection(cells, tops, lights, index, palette, bits);
        var image = geometry == 0 ? CoarseScene.airSection(sy, tops) : new CoarseScene.Image(transport, receivers);
        if (archived) image = image.asArchived();
        var previous = geometries.putIfAbsent(geometry, image);
        if (previous != null && geometry != 0)
            image = new CoarseScene.Image(transport, receivers, archived, previous.identity());
        var result = new Input(-id, geometry, image, flags);
        objects.put(-id, result);
        return result;
    }
}
