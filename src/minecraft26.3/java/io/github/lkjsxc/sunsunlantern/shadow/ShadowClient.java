package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.settings.LanternOptions;
import io.github.lkjsxc.sunsunlantern.water.WaterRenderer;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

public final class ShadowClient implements ClientModInitializer {
    private static ShadowClient instance;
    private final ShadowVolume volume = new ShadowVolume();

    @Override
    public void onInitializeClient() {
        LanternOptions.enableAdvancedLighting();
        if (LanternOptions.shadersInstalled()) {
            LanternClient.LOGGER.info("Sun shadows disabled because a shader-pack renderer is installed");
            return;
        }
        instance = this;
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        ClientChunkEvents.CHUNK_LOAD.register((level, chunk) ->
            volume.chunkChanged(level, chunk.getPos().x(), chunk.getPos().z()));
        ClientChunkEvents.CHUNK_UNLOAD.register((level, chunk) ->
            volume.chunkChanged(level, chunk.getPos().x(), chunk.getPos().z()));
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
            ShadowRenderer.close();
            WaterRenderer.close();
        });
    }

    private void tick(Minecraft client) {
        if (!LanternOptions.directEnabled() || client.level == null || client.level.dimension() != Level.OVERWORLD) {
            volume.clear();
            return;
        }
        volume.tick(client.level, client.gameRenderer.mainCamera().blockPosition());
    }

    static ShadowVolume activeVolume() {
        var level = Minecraft.getInstance().level;
        return instance != null && LanternOptions.directEnabled() && instance.volume.belongsTo(level)
            ? instance.volume : null;
    }

    public static void blockChanged(ClientLevel level, BlockPos pos, BlockState before, BlockState after) {
        if (instance != null && ShadowVolume.material(before) != ShadowVolume.material(after)) {
            instance.volume.dirty(level, pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4);
        }
    }

    public static void skyChanged(ClientLevel level, SectionPos pos) {
        if (instance != null) {
            instance.volume.dirty(level, pos.x(), pos.y(), pos.z());
        }
    }
}
