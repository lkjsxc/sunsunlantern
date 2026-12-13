package io.github.lkjsxc.sunsunlantern.shadow;

import static io.github.lkjsxc.sunsunlantern.shadow.TerrainTrace.LIVE;

import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.InspectionLayer;
import io.github.lkjsxc.sunsunlantern.far.FarTerrain;
import io.github.lkjsxc.sunsunlantern.core.GroundWetness;
import io.github.lkjsxc.sunsunlantern.rain.RainCover;
import io.github.lkjsxc.sunsunlantern.settings.LanternOptions;
import io.github.lkjsxc.sunsunlantern.settings.TorchLightMode;
import io.github.lkjsxc.sunsunlantern.settings.WaterMode;
import io.github.lkjsxc.sunsunlantern.water.WaterRenderer;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import java.util.Locale;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

public final class ShadowClient implements ClientModInitializer {
    private static ShadowClient instance;
    private final ShadowVolume volume = new ShadowVolume();
    private final HeldTorchLights heldLights = new HeldTorchLights();
    private final GroundWetness ground = new GroundWetness();
    private ClientLevel wetnessLevel;

    @Override
    public void onInitializeClient() {
        LanternOptions.enableAdvancedLighting();
        if (LanternOptions.shadersInstalled()) {
            LanternClient.LOGGER.info("Sun shadows disabled because a shader-pack renderer is installed");
            return;
        }
        instance = this;
        FarTerrain.initialize();
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> {
            var command = ClientCommands.literal("lanterntransport");
            for (var layer : InspectionLayer.values()) {
                command.then(ClientCommands.literal(layer.name().toLowerCase(Locale.ROOT))
                    .requires(source -> layer == InspectionLayer.COLOR || layer == InspectionLayer.FOG || LanternOptions.giEnabled())
                    .executes(context -> {
                        layer.select();
                        return 1;
                    }));
            }
            dispatcher.register(command);
        });
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        ClientChunkEvents.CHUNK_LOAD.register((level, chunk) -> {
            volume.chunkChanged(level, chunk.getPos().x(), chunk.getPos().z());
            if (LanternOptions.giEnabled()) CoarseTerrain.chunkChanged(level, chunk.getPos().x(), chunk.getPos().z(), false);
        });
        ClientChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> {
            volume.chunkChanged(level, chunk.getPos().x(), chunk.getPos().z());
            if (LanternOptions.giEnabled()) GiTerrain.chunkUnloaded(level, chunk.getPos().x(), chunk.getPos().z());
        });
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
            GiTerrain.close();
            ShadowRenderer.close();
            WaterRenderer.close();
            FarTerrain.close();
            RainCover.SHARED.close();
        });
    }

    private void tick(Minecraft client) {
        ClientLevel level = client.level;
        boolean overworld = level != null && level.dimension() == Level.OVERWORLD;
        ClientLevel nextWetnessLevel = overworld ? level : null;
        if (nextWetnessLevel != wetnessLevel) {
            wetnessLevel = nextWetnessLevel;
            ground.reset();
        }
        if (overworld && !client.isPaused() && level.tickRateManager().runsNormally()) {
            ground.tick(level.getRainLevel(1.0f));
        }
        boolean torch = LanternOptions.torchLight() != TorchLightMode.OFF;
        boolean gi = overworld && LanternOptions.giEnabled();
        heldLights.update(torch && level != null ? client.player : null);
        boolean wet = LanternOptions.wetGroundEnabled() && (ground.sample(0.0f) > 0.0f || ground.sample(1.0f) > 0.0f);
        if (level == null || !(torch || overworld && (gi || LanternOptions.directEnabled() || wet
            || LanternOptions.water() != WaterMode.OFF || LanternOptions.coloredBounceEnabled()
            || LanternOptions.skyEnabled()))) {
            volume.clear();
            return;
        }
        volume.tick(level, client.gameRenderer.mainCamera().blockPosition(), torch, gi);
    }

    static ShadowVolume activeVolume() {
        var level = Minecraft.getInstance().level;
        return instance != null && instance.volume.belongsTo(level)
            ? instance.volume : null;
    }

    public static SectionPos volumeOrigin() {
        var volume = activeVolume();
        return volume == null ? null : volume.origin();
    }

    static HeldTorchLights heldLights() {
        return instance.heldLights;
    }

    public static float wetness(float partialTick) {
        var level = Minecraft.getInstance().level;
        if (!LanternOptions.wetGroundEnabled() || instance == null || level == null
            || level != instance.wetnessLevel) {
            return 0.0f;
        }
        return instance.ground.sample(level.tickRateManager().runsNormally() ? partialTick : 1.0f);
    }

    public static void blockChanged(ClientLevel level, BlockPos pos, BlockState before, BlockState after) {
        if (instance != null && level.dimension() == Level.OVERWORLD && LanternOptions.giEnabled() && before != after) {
            int x = pos.getX() >> 4, z = pos.getZ() >> 4;
            int y = pos.getY() >> 4;
            var blocksHorizon = Heightmap.Types.MOTION_BLOCKING.isOpaque();
            boolean heightChanged = blocksHorizon.test(before) != blocksHorizon.test(after);
            int oldMaterial = ShadowVolume.transportMaterial(before, level, pos);
            int material = ShadowVolume.transportMaterial(after, level, pos);
            boolean source = before.getLightEmission() > 0 || after.getLightEmission() > 0;
            if (heightChanged || oldMaterial != material || source) {
                var previous = before.getLightEmission() == 0 ? null
                    : TorchSources.from(before, pos.getX(), pos.getY(), pos.getZ(), before.getLightEmission());
                var current = after.getLightEmission() == 0 ? null
                    : TorchSources.from(after, pos.getX(), pos.getY(), pos.getZ(), after.getLightEmission());
                var edit = new GiScene.Edit(oldMaterial, material, blocksHorizon.test(before), blocksHorizon.test(after),
                    previous, current);
                if (LIVE != null) LIVE.edited = TerrainTrace.flag(after);
                instance.volume.blockEdited(level, pos, edit);
                GiTerrain.blockEdited(level, pos, edit);
            } else {
                instance.volume.dirty(level, x, y, z);
            }
        }
        if (instance != null && (ShadowVolume.material(before) != ShadowVolume.material(after)
            || LanternOptions.torchLight() != TorchLightMode.OFF
                && (before.getLightEmission() > 0 || after.getLightEmission() > 0))) {
            instance.volume.dirty(level, pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4);
        }
    }

    public static void lightChanged(ClientLevel level, SectionPos pos) {
        if (instance != null) {
            instance.volume.dirty(level, pos.x(), pos.y(), pos.z());
        }
    }
}
