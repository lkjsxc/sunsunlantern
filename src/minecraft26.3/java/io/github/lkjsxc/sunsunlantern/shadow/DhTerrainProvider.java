package io.github.lkjsxc.sunsunlantern.shadow;

import com.seibel.distanthorizons.api.interfaces.world.IDhApiLevelWrapper;
import com.seibel.distanthorizons.core.config.Config;
import net.minecraft.client.multiplayer.ClientLevel;

/** World data from the pinned Distant Horizons 3.3.4 Blaze3D adapter. */
final class DhTerrainProvider implements TerrainProvider {
    private final boolean archive = Boolean.parseBoolean(System.getProperty("sunsunlantern.dhArchive", "true"));

    @Override public boolean enabled() { return DhCoarseArchive.renderingEnabled(); }
    @Override public boolean residentReceivers() { return true; }
    @Override public Blocks blocks() { return archive ? new DhCoarseArchive() : null; }
    @Override public Level cells(int level) {
        return archive && Boolean.parseBoolean(System.getProperty("sunsunlantern.dhLevels", "true"))
            ? new DhLevelArchive(level) : null;
    }

    @Override public Heights heights(ClientLevel client) {
        var world = DhCoarseArchive.findLevel(client);
        return world == null ? null : new DhHeights(world);
    }

    private record DhHeights(IDhApiLevelWrapper world) implements Heights {
        @Override public int floor() { return world.getMinHeight(); }
        @Override public int radiusBlocks() {
            return Config.Client.Advanced.Graphics.Quality.lodChunkRenderDistanceRadius.get() * 16;
        }
        @Override public HeightTile read(int shift, int tileX, int tileZ) throws Exception {
            var cells = DhCoarseArchive.readTops(world, shift, tileX, tileZ);
            return cells == null ? null : new HeightTile(cells, world.getMaxHeight());
        }
    }
}
