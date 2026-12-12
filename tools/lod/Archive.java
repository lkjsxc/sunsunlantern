package io.github.lkjsxc.sunsunlantern.shadow;

import com.seibel.distanthorizons.api.enums.config.EDhApiDataCompressionMode;
import com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiWorldGenerationStep;
import com.seibel.distanthorizons.api.interfaces.block.IDhApiBlockStateWrapper;
import com.seibel.distanthorizons.api.objects.data.DhApiTerrainDataPoint;
import com.seibel.distanthorizons.core.enums.EDhDirection;
import com.seibel.distanthorizons.core.sql.dto.FullDataSourceV2DTO;
import com.seibel.distanthorizons.core.util.FullDataPointUtil;
import com.seibel.distanthorizons.core.util.objects.dataStreams.DhDataInputStream;
import com.seibel.distanthorizons.core.util.objects.pooling.PhantomArrayList.PhantomArrayListPool;
import it.unimi.dsi.fastutil.bytes.ByteArrayList;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import static io.github.lkjsxc.sunsunlantern.shadow.LodInput.*;

/** Untimed fixture import and the DH arm. No client world, DB writes or generated terrain. */
final class Archive {
    private static final EDhApiDataCompressionMode MODE = EDhApiDataCompressionMode.getFromValue((byte) 4);
    private static final EDhDirection[] PARTS = {null, EDhDirection.NORTH, EDhDirection.SOUTH, EDhDirection.EAST, EDhDirection.WEST};
    private static final Map<BlockState, Wrapper> wrappers = new IdentityHashMap<>();

    private static <T extends Comparable<T>> BlockState set(BlockState state, Property<T> key, String value) {
        return state.setValue(key, key.getValue(value.toLowerCase(java.util.Locale.ROOT)).orElseThrow(() -> new IllegalArgumentException(state + " " + key + "=" + value)));
    }

    private static BlockState parse(String mapping) {
        String name = mapping.split("_DH-BSW_", 2)[1];
        if (name.equals("AIR")) return Blocks.AIR.defaultBlockState();
        String[] parts = name.split("_STATE_", -1);
        var block = BuiltInRegistries.BLOCK.getOptional(Identifier.parse(parts[0])).orElseThrow();
        var state = block.defaultBlockState();
        for (String pair : parts[1].split("[{}]+")) {
            if (pair.isEmpty()) continue;
            var entry = pair.split(":");
            state = set(state, block.getStateDefinition().getProperty(entry[0]), entry[1]);
        }
        return state;
    }

    private static byte[] blob(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n <= 0 || n > 32 * 1024 * 1024) throw new IOException("bad V2 blob size");
        byte[] bytes = new byte[n];
        in.readFully(bytes);
        return bytes;
    }

    static Map<Pos, Patch> read(Path path) throws Exception {
        var patches = new HashMap<Pos, Patch>();
        // Pinned 3.3.4 V2 codec. It normally gets its five blobs and mapping through a live DH world.
        var decode = FullDataSourceV2DTO.class.getDeclaredMethod("readBlobToDataSourceDataArrayV2",
            ByteArrayList.class, LongArrayList[].class, EDhDirection.class, EDhApiDataCompressionMode.class);
        decode.setAccessible(true);
        var pool = new PhantomArrayListPool("lod");
        var lists = new LongArrayList[4096];
        Arrays.setAll(lists, i -> new LongArrayList());
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
            for (int level; (level = in.readByte()) != -1; ) {
                int x0 = in.readInt() * 64, z0 = in.readInt() * 64;
                BlockState[] mapping;
                try (var tmp = pool.checkoutByteArrays(1); var map = DhDataInputStream.create(blob(in), MODE, tmp)) {
                    mapping = new BlockState[map.readInt()];
                    for (int i = 0; i < mapping.length; i++) {
                        mapping[i] = parse(map.readUTF());
                        wrappers.computeIfAbsent(mapping[i], Wrapper::new);
                    }
                }
                byte[] steps = new byte[4096];
                try (var tmp = pool.checkoutByteArrays(1); var gen = DhDataInputStream.create(blob(in), MODE, tmp)) {
                    gen.readFully(steps);
                }
                for (var part : PARTS) decode.invoke(null, ByteArrayList.wrap(blob(in)), lists, part, MODE);
                int side = 32 >> level;
                for (int i = 0; i < lists.length; i++) {
                    var column = lists[i];
                    // Reconstructed children cannot certify a parent. Keep surface-only L1 in the DH inventory.
                    if (column.isEmpty() || steps[i] <= 0 || level == 0 && steps[i] != EDhApiWorldGenerationStep.LIGHT.value)
                        continue;
                    int x = x0 + i / 64, z = z0 + i % 64;
                    var pos = new Pos(Math.floorDiv(x, side), Math.floorDiv(z, side));
                    var patch = patches.computeIfAbsent(pos, key -> new Patch());
                    int at = (x & (side - 1)) + (z & (side - 1)) * side;
                    var runs = new Run[column.size()];
                    for (int j = 0; j < runs.length; j++) {
                        long point = column.getLong(j);
                        int bottom = MIN + FullDataPointUtil.getBottomY(point);
                        runs[j] = new Run(bottom, bottom + FullDataPointUtil.getHeight(point), mapping[FullDataPointUtil.getId(point)]);
                    }
                    if (level == 0) patch.blocks[at] = runs;
                    else { patch.merged[at] = runs; patch.mergedColumns++; }
                }
            }
        }
        return patches;
    }

    // Only isAir and the native state are used by DhCoarseArchive.decode.
    private record Wrapper(BlockState state) implements IDhApiBlockStateWrapper {
        public boolean isAir() { return state.isAir(); }
        public Object getWrappedMcObject() { return state; }
        public boolean isSolid() { throw new UnsupportedOperationException(); }
        public boolean isLiquid() { throw new UnsupportedOperationException(); }
        public int getOpacity() { throw new UnsupportedOperationException(); }
        public String getSerialString() { throw new UnsupportedOperationException(); }
        public byte getMaterialId() { throw new UnsupportedOperationException(); }
    }

    static Capture dh(Pos pos, Patch patch) {
        if (patch == null || patch.mergedColumns == 0) return null;
        var spans = new DhApiTerrainDataPoint[16][16][];
        for (int i = 0; i < 256; i++) {
            Run[] runs = patch.merged[i];
            var points = spans[i & 15][i >> 4] = new DhApiTerrainDataPoint[runs == null ? 0 : runs.length];
            for (int j = 0; j < points.length; j++) {
                Run run = runs[j];
                points[j] = DhApiTerrainDataPoint.create((byte) 1, 0, 0, run.bottom(), run.top(), wrappers.get(run.state()), null);
            }
        }
        var decoded = DhCoarseArchive.decode(spans, new DhCoarseArchive.Position(pos.x(), pos.z()),
            MIN >> 5, MAX >> 5, 1, lights(pos.x(), pos.z(), patch.blocks));
        return decoded.sections().isEmpty() ? null : new Capture(decoded.first(), decoded.sections());
    }
}
