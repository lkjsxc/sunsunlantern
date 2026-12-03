package io.github.lkjsxc.sunsunlantern.shadow;

import com.mojang.blaze3d.platform.InputConstants;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

public final class ShadowClient implements ClientModInitializer {
    private static ShadowClient instance;
    private final ShadowVolume volume = new ShadowVolume();
    private Path config;
    private KeyMapping toggle;
    private boolean enabled;

    @Override
    public void onInitializeClient() {
        var loader = FabricLoader.getInstance();
        if (loader.isModLoaded("iris") || loader.isModLoaded("vitrail")) {
            LanternClient.LOGGER.info("Sun shadows disabled because a shader-pack renderer is installed");
            return;
        }
        config = loader.getConfigDir().resolve("sunsunlantern-shadows.properties");
        enabled = readEnabled();
        instance = this;
        toggle = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "key.sunsunlantern.shadow_toggle", InputConstants.KEY_J, KeyMapping.Category.MISC));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        ClientChunkEvents.CHUNK_LOAD.register((level, chunk) ->
            volume.chunkChanged(level, chunk.getPos().x(), chunk.getPos().z()));
        ClientChunkEvents.CHUNK_UNLOAD.register((level, chunk) ->
            volume.chunkChanged(level, chunk.getPos().x(), chunk.getPos().z()));
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> ShadowRenderer.close());
    }

    private void tick(Minecraft client) {
        while (toggle.consumeClick()) {
            enabled = !enabled;
            writeEnabled();
            String message = enabled ? "message.sunsunlantern.shadows_on" : "message.sunsunlantern.shadows_off";
            if (client.player != null) {
                client.player.sendOverlayMessage(Component.translatable(message));
            }
            LanternClient.LOGGER.info("Sun shadows toggled {}", enabled ? "on" : "off");
        }
        if (!enabled || client.level == null || client.level.dimension() != Level.OVERWORLD) {
            volume.clear();
            return;
        }
        volume.tick(client.level, client.gameRenderer.mainCamera().blockPosition());
    }

    static ShadowVolume activeVolume() {
        var level = Minecraft.getInstance().level;
        return instance != null && instance.enabled && instance.volume.belongsTo(level)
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

    private boolean readEnabled() {
        var settings = new Properties();
        if (Files.exists(config)) {
            try (var reader = Files.newBufferedReader(config)) {
                settings.load(reader);
            } catch (IOException | IllegalArgumentException exception) {
                LanternClient.LOGGER.warn("Could not read {}", config, exception);
            }
        }
        return Boolean.parseBoolean(settings.getProperty("sunShadows", "true"));
    }

    private void writeEnabled() {
        try {
            Files.createDirectories(config.getParent());
            Files.writeString(config, "sunShadows=" + enabled + "\n");
        } catch (IOException exception) {
            LanternClient.LOGGER.warn("Could not save {}", config, exception);
        }
    }
}
