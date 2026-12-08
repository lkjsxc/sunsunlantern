package io.github.lkjsxc.sunsunlantern.atmosphere;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LightLayer;

/**
 * The camera's skylight, held across columns the client has not loaded yet. Fast travel outruns chunk loading,
 * and an unloaded column reads as dark as a cave: the sky and haze must not switch off over it.
 */
public final class CameraSkylight {
    private static ClientLevel world;
    private static int held;

    private CameraSkylight() {}

    public static int at(ClientLevel level, BlockPos pos) {
        if (level != world) {
            world = level;
            held = 0;
        }
        if (level.getChunkSource().hasChunk(pos.getX() >> 4, pos.getZ() >> 4)) {
            held = level.getBrightness(LightLayer.SKY, pos);
        }
        return held;
    }
}
