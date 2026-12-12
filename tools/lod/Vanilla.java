package io.github.lkjsxc.sunsunlantern.shadow;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.InflaterInputStream;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.block.state.BlockState;
import static io.github.lkjsxc.sunsunlantern.shadow.LodInput.*;

/** Independent offline control. Read only complete vanilla 26.3 Overworld chunks in the fly plan. */
final class Vanilla {
    static Map<Pos, Patch> read(Path region, Flight flight) throws IOException {
        var result = new HashMap<Pos, Patch>();
        for (var step : flight.steps()) for (var pos : step.entered()) {
            int cx = pos.x() * 2, cz = pos.z() * 2;
            var path = region.resolve("r." + (cx >> 5) + "." + (cz >> 5) + ".mca");
            if (!Files.exists(path)) continue;
            // Each aligned 2x2 group lies entirely inside one region.
            try (var file = new RandomAccessFile(path.toFile(), "r")) {
                var patch = new Patch();
                boolean full = true;
                for (int i = 0; i < 4 && full; i++)
                    full = chunk(file, cx + (i & 1), cz + (i >> 1), patch.blocks);
                if (full) result.put(pos, patch);
            }
        }
        return result;
    }

    private static boolean chunk(RandomAccessFile file, int cx, int cz, Run[][] target) throws IOException {
        file.seek(4L * ((cx & 31) + (cz & 31) * 32));
        int sector = file.readInt();
        if (sector == 0) return false;
        file.seek((sector >>> 8) * 4096L);
        int size = file.readInt() - 1;
        if (size <= 0 || size > (sector & 255) * 4096 - 5 || file.readByte() != 2)
            throw new IOException("Expected an internal zlib chunk");
        byte[] data = new byte[size];
        file.readFully(data);
        CompoundTag root;
        try (var in = new DataInputStream(new InflaterInputStream(new ByteArrayInputStream(data)))) {
            root = NbtIo.read(in);
        }
        if (!"minecraft:full".equals(root.getStringOr("Status", ""))) return false;
        if (root.getInt("xPos").orElseThrow() != cx || root.getInt("zPos").orElseThrow() != cz)
            throw new IOException("Chunk coordinates disagree");
        BlockState[] blocks = new BlockState[256 * (MAX - MIN)];
        for (var tag : root.getList("sections").orElseThrow()) {
            var section = tag.asCompound().orElseThrow();
            int floor = 16 * section.getByte("Y").orElseThrow();
            if (floor < MIN || floor >= MAX) continue;
            int first = (floor - MIN) * 256;
            if (blocks[first] != null) throw new IOException("Duplicate section");
            var states = section.getCompound("block_states").orElseThrow();
            var entries = states.getList("palette").orElseThrow();
            var palette = new BlockState[entries.size()];
            for (int i = 0; i < palette.length; i++)
                palette[i] = BlockState.CODEC.parse(NbtOps.INSTANCE, entries.get(i)).getOrThrow();
            if (palette.length == 1) Arrays.fill(blocks, first, first + 4096, palette[0]);
            else {
                int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(palette.length - 1));
                var indices = new SimpleBitStorage(bits, 4096, states.getLongArray("data").orElseThrow());
                for (int i = 0; i < 4096; i++) blocks[first + i] = palette[indices.get(i)];
            }
        }
        int offset = (cx & 1) * 16 + (cz & 1) * 512;
        var runs = new ArrayList<Run>();
        for (int i = 0; i < 256; i++) {
            runs.clear();
            for (int top = MAX; top > MIN; ) {
                int bottom = top - 1;
                var state = blocks[(bottom - MIN) * 256 + i];
                if (state == null) return false;
                while (bottom > MIN && blocks[(bottom - MIN - 1) * 256 + i] == state) bottom--;
                runs.add(new Run(bottom, top, state));
                top = bottom;
            }
            target[offset + (i & 15) + (i >> 4) * 32] = runs.toArray(Run[]::new);
        }
        return true;
    }
}
