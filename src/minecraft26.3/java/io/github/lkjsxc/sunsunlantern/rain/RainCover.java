package io.github.lkjsxc.sunsunlantern.rain;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import io.github.lkjsxc.sunsunlantern.TextureUpload;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.Arrays;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Util;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import org.lwjgl.system.MemoryUtil;

public final class RainCover {
    public static final RainCover SHARED = new RainCover();

    // Water rings fade before the edge of this camera-local window. Wet terrain uses a shorter range.
    private static final int CHUNKS = 12;
    private static final int SIZE = CHUNKS * 16;
    private static final Heightmap.Types COVER = Heightmap.Types.MOTION_BLOCKING;
    private static final Heightmap.Types SOLID_COVER = Heightmap.Types.MOTION_BLOCKING_NO_LEAVES;
    private final Tile[] tiles = new Tile[CHUNKS * CHUNKS];
    private final BlockPos.MutableBlockPos column = new BlockPos.MutableBlockPos();
    private WeakReference<ClientLevel> world;
    private int originX;
    private int originZ;
    private long nextUpdate;
    private GpuTexture texture;
    private GpuTextureView view;
    private ByteBuffer bytes;
    private FloatBuffer heights;

    private RainCover() {}

    public void prepare(CommandEncoder encoder, ClientLevel level, BlockPos camera) {
        int x = SectionPos.blockToSectionCoord(camera.getX()) - CHUNKS / 2;
        int z = SectionPos.blockToSectionCoord(camera.getZ()) - CHUNKS / 2;
        boolean reset = world == null || world.get() != level;
        long now = Util.getMillis();
        if (!reset && x == originX && z == originZ && now < nextUpdate) {
            return;
        }
        if (texture == null) {
            var device = RenderSystem.getDevice();
            texture = device.createTexture("Lantern precipitation heights", GpuTexture.USAGE_COPY_DST
                | GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.RG32_FLOAT, SIZE, SIZE, 1, 1);
            view = device.createTextureView(texture);
            bytes = MemoryUtil.memAlloc(SIZE * SIZE * 2 * Float.BYTES);
            heights = bytes.asFloatBuffer();
        }
        if (reset) {
            world = new WeakReference<>(level);
        }
        originX = x;
        originZ = z;
        nextUpdate = now + 50;
        boolean changed = reset;
        var chunks = level.getChunkSource();
        for (int chunkZ = z; chunkZ < z + CHUNKS; chunkZ++) {
            for (int chunkX = x; chunkX < x + CHUNKS; chunkX++) {
                // Keep the overlapping tiles when the camera crosses a chunk boundary.
                int tileX = Math.floorMod(chunkX, CHUNKS);
                int tileZ = Math.floorMod(chunkZ, CHUNKS);
                int index = tileZ * CHUNKS + tileX;
                var chunk = chunks.getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
                var heightmap = chunk != null && chunk.hasPrimedHeightmap(COVER)
                    ? chunk.getOrCreateHeightmapUnprimed(COVER) : null;
                var solidHeightmap = heightmap != null && chunk.hasPrimedHeightmap(SOLID_COVER)
                    ? chunk.getOrCreateHeightmapUnprimed(SOLID_COVER) : heightmap;
                var source = heightmap == null ? null : heightmap.getRawData();
                var solidSource = solidHeightmap == null ? null : solidHeightmap.getRawData();
                var previous = tiles[index];
                if (!reset && (source == null ? previous == null
                    : previous != null && previous.matches(source, solidSource))) {
                    continue;
                }
                writeTile(level, tileX, tileZ, chunkX, chunkZ, heightmap, solidHeightmap);
                tiles[index] = source == null ? null : new Tile(source, source.clone(), solidSource, solidSource.clone());
                changed = true;
            }
        }
        if (changed) {
            TextureUpload.write(encoder, texture, bytes, 0, 0, SIZE, SIZE);
        }
    }

    private void writeTile(ClientLevel level, int tileX, int tileZ, int chunkX, int chunkZ,
                           Heightmap heightmap, Heightmap solidHeightmap) {
        int worldX = SectionPos.sectionToBlockCoord(chunkX);
        int worldZ = SectionPos.sectionToBlockCoord(chunkZ);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                float cover = Float.MAX_VALUE;
                float solid = Float.MAX_VALUE;
                if (heightmap != null) {
                    int top = heightmap.getFirstAvailable(x, z) - 1;
                    column.set(worldX + x, top + 1, worldZ + z);
                    if (level.getPrecipitationAt(column) == Biome.Precipitation.RAIN) {
                        // Water rings still use the topmost blocker, including leaves.
                        cover = top;
                        solid = solidHeightmap.getFirstAvailable(x, z) - 1;
                    }
                }
                int texel = 2 * ((tileZ * 16 + z) * SIZE + tileX * 16 + x);
                heights.put(texel, cover);
                heights.put(texel + 1, solid);
            }
        }
    }

    public static float atlasCoordinate(double coordinate) {
        return (float) (coordinate % SIZE);
    }

    public GpuTextureView view() {
        return view;
    }

    private void invalidate() {
        if (world != null) {
            world = null;
            Arrays.fill(tiles, null);
        }
    }

    public void close() {
        invalidate();
        if (texture != null) {
            view.close();
            texture.close();
            MemoryUtil.memFree(bytes);
            view = null;
            texture = null;
            bytes = null;
            heights = null;
        }
    }

    private record Tile(long[] source, long[] snapshot, long[] solidSource, long[] solidSnapshot) {
        boolean matches(long[] data, long[] solidData) {
            return source == data && solidSource == solidData
                && Arrays.equals(snapshot, data) && Arrays.equals(solidSnapshot, solidData);
        }
    }
}
