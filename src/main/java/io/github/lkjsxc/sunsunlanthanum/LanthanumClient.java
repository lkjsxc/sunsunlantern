package io.github.lkjsxc.sunsunlanthanum;

import com.mojang.blaze3d.platform.InputConstants;
import io.github.lkjsxc.sunsunlanthanum.core.VoxelVolume;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LanthanumClient implements ClientModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("Sunsun Lanthanum");

    private static final int ANCHOR_STEP = 8;
    private static final int ANGLE_STEP = 4;
    private static final int RAIN_STEPS = 4;
    private static volatile TerrainField lighting = TerrainField.EMPTY;
    private static LanthanumClient instance;

    private final Executor worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "Sunsun Lanthanum lighting");
        thread.setDaemon(true);
        return thread;
    });

    private Path config;
    private boolean enabled;
    private KeyMapping toggle;
    private ClientLevel world;
    private long worldRevision;
    private long occupancyRevision;
    private Request requested;
    private Request capturing;
    private TerrainSnapshot snapshot;
    private boolean solving;
    private boolean loggedLighting;

    @Override
    public void onInitializeClient() {
        var loader = FabricLoader.getInstance();
        if (loader.isModLoaded("iris") || loader.isModLoaded("vitrail")) {
            LOGGER.info("Bounced sunlight disabled because a shader-pack renderer is installed");
            return;
        }

        config = loader.getConfigDir().resolve("sunsunlanthanum.properties");
        enabled = readEnabled();
        instance = this;
        toggle = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "key.sunsunlanthanum.toggle", InputConstants.KEY_B, KeyMapping.Category.MISC));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        ClientChunkEvents.CHUNK_LOAD.register((level, chunk) -> chunkChanged(level, chunk.getPos().x(), chunk.getPos().z()));
        ClientChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> chunkChanged(level, chunk.getPos().x(), chunk.getPos().z()));
        LOGGER.info("Bounced sunlight terrain integration ready ({})",
            loader.isModLoaded("sodium") ? "Sodium" : "stock");
    }

    public static void blockChanged(ClientLevel level, BlockPos pos) {
        if (instance != null) {
            instance.terrainChanged(level, pos.getX(), pos.getZ(), 0);
        }
    }

    public static int faceLight(BlockPos pos, BlockState state, Direction face) {
        if (face == null || state.getLightEmission() != 0 || !state.isSolidRender()) {
            return 0;
        }
        return lighting.light(pos, face.get3DDataValue());
    }

    public static int applyLight(int packed, int bounce) {
        int block = LightCoordsUtil.smoothBlock(packed);
        int lifted = block + ((240 - block) * bounce + 7) / 15;
        return LightCoordsUtil.smoothPack(lifted, LightCoordsUtil.smoothSky(packed));
    }

    private void tick(Minecraft client) {
        if (world != client.level) {
            reset(client, client.level, false);
        }
        while (toggle.consumeClick()) {
            enabled = !enabled;
            writeEnabled();
            reset(client, world, true);
            String key = enabled ? "message.sunsunlanthanum.on" : "message.sunsunlanthanum.off";
            if (client.player != null) {
                client.player.sendOverlayMessage(Component.translatable(key));
            }
            LOGGER.info("Bounced sunlight toggled {}", enabled ? "on" : "off");
        }
        if (!enabled || world == null || world.dimension() != Level.OVERWORLD || client.player == null) {
            return;
        }

        var camera = client.gameRenderer.mainCamera().blockPosition();
        var anchor = new BlockPos(snap(camera.getX()), snap(camera.getY()), snap(camera.getZ()));
        float sun = world.environmentAttributes().getValue(EnvironmentAttributes.SUN_ANGLE, camera);
        int angle = Math.round(sun / ANGLE_STEP) * ANGLE_STEP;
        int rain = Math.round(world.getRainLevel(1) * RAIN_STEPS);
        var request = new Request(anchor, angle, rain, occupancyRevision, worldRevision);
        if (Math.cos(Math.toRadians(angle)) < 0.18) {
            if (!request.equals(requested)) {
                requested = request;
                snapshot = null;
                publish(client, TerrainField.EMPTY, true);
            }
            return;
        }

        if (!solving && snapshot == null && !request.equals(requested)) {
            snapshot = new TerrainSnapshot(anchor);
            capturing = request;
        }
        if (snapshot == null) {
            return;
        }
        if (capturing.occupancyRevision != occupancyRevision) {
            snapshot = null;
            return;
        }
        if (snapshot.capture(world)) {
            submit(client, capturing, snapshot);
            snapshot = null;
        }
    }

    private void submit(Minecraft client, Request request, TerrainSnapshot complete) {
        solving = true;
        requested = request;
        float strength = 1.0f - 0.8f * request.rain / RAIN_STEPS;
        CompletableFuture.supplyAsync(() -> complete.calculate(request.angle, strength), worker)
            .whenComplete((result, failure) -> client.execute(() -> {
                solving = false;
                if (failure != null) {
                    LOGGER.warn("Bounced sunlight calculation failed", failure);
                    return;
                }
                if (world != client.level || request.worldRevision != worldRevision
                    || request.occupancyRevision != occupancyRevision || !request.equals(requested)) {
                    return;
                }
                publish(client, result, true);
                if (!loggedLighting && !result.sections.isEmpty()) {
                    loggedLighting = true;
                    LOGGER.info("Bounced sunlight applied to {} terrain sections", result.sections.size());
                }
            }));
    }

    private void reset(Minecraft client, ClientLevel next, boolean remesh) {
        world = next;
        worldRevision++;
        requested = null;
        capturing = null;
        snapshot = null;
        publish(client, TerrainField.EMPTY, remesh);
    }

    private void publish(Minecraft client, TerrainField next, boolean remesh) {
        var previous = lighting;
        lighting = next;
        if (!remesh) {
            return;
        }
        var sections = new LongOpenHashSet(previous.sections.keySet());
        sections.addAll(next.sections.keySet());
        for (long key : sections) {
            if (!Arrays.equals(previous.sections.get(key), next.sections.get(key))) {
                var pos = SectionPos.of(key);
                client.levelExtractor.setSectionDirty(pos.x(), pos.y(), pos.z());
            }
        }
    }

    private void chunkChanged(ClientLevel level, int x, int z) {
        terrainChanged(level, (x << 4) + 8, (z << 4) + 8, 8);
    }

    private void terrainChanged(ClientLevel level, int x, int z, int margin) {
        if (level != world || !enabled) {
            return;
        }
        // The sun travels along the X axis, so occluders need a wider X range.
        int radius = TerrainSnapshot.SIZE / 2 + margin;
        var pending = snapshot == null ? requested : capturing;
        if (pending != null
            && Math.abs(pending.anchor.getX() - x) <= radius + VoxelVolume.SUN_RANGE
            && Math.abs(pending.anchor.getZ() - z) <= radius) {
            occupancyRevision++;
        }
    }

    private static int snap(int coordinate) {
        return Math.floorDiv(coordinate + ANCHOR_STEP / 2, ANCHOR_STEP) * ANCHOR_STEP;
    }

    private boolean readEnabled() {
        var settings = new Properties();
        if (Files.exists(config)) {
            try (var reader = Files.newBufferedReader(config)) {
                settings.load(reader);
            } catch (IOException | IllegalArgumentException exception) {
                LOGGER.warn("Could not read {}", config, exception);
            }
        }
        return Boolean.parseBoolean(settings.getProperty("bouncedSunlight", "true"));
    }

    private void writeEnabled() {
        try {
            Files.createDirectories(config.getParent());
            Files.writeString(config, "bouncedSunlight=" + enabled + "\n");
        } catch (IOException exception) {
            LOGGER.warn("Could not save {}", config, exception);
        }
    }

    private record Request(BlockPos anchor, int angle, int rain, long occupancyRevision, long worldRevision) {}
}
