package io.github.lkjsxc.sunsunlantern;

import io.github.lkjsxc.sunsunlantern.core.SunBounce;
import io.github.lkjsxc.sunsunlantern.core.SunVisibility;
import io.github.lkjsxc.sunsunlantern.settings.LanternOptions;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LanternClient implements ClientModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("Sunsun Lantern");

    private static final int ANCHOR_STEP = 8;
    private static volatile TerrainField lighting = TerrainField.EMPTY;
    private static LanternClient instance;

    private final Executor worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "Sunsun Lantern lighting");
        thread.setDaemon(true);
        return thread;
    });

    private ClientLevel world;
    private long worldRevision;
    private long occupancyRevision;
    private Request requested;
    private TerrainSnapshot snapshot;
    private SunVisibility sunVisibility = new SunVisibility();
    private boolean capturing;
    private boolean solving;
    private boolean loggedLighting;

    @Override
    public void onInitializeClient() {
        var loader = FabricLoader.getInstance();
        LanternOptions.initialize();
        if (LanternOptions.shadersInstalled()) {
            LOGGER.info("Bounced sunlight disabled because a shader-pack renderer is installed");
            return;
        }

        instance = this;
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        ClientChunkEvents.CHUNK_LOAD.register((level, chunk) -> chunkChanged(level, chunk.getPos().x(), chunk.getPos().z()));
        ClientChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> chunkChanged(level, chunk.getPos().x(), chunk.getPos().z()));
        LOGGER.info("Bounced sunlight terrain integration ready ({})",
            loader.isModLoaded("sodium") ? "Sodium" : "stock");
    }

    public static void bouncedSunlightChanged(Minecraft client) {
        if (instance != null) {
            instance.reset(client, client.level, true);
        }
    }

    public static void blockChanged(ClientLevel level, BlockPos pos, BlockState before, BlockState after) {
        if (instance != null && LanternOptions.bounceEnabled()
            && TerrainSnapshot.affectsLighting(level, pos, before, after, LanternOptions.coloredBounceEnabled())) {
            instance.terrainChanged(level, pos.getX(), pos.getZ(), pos.getX(), pos.getZ());
        }
    }

    public static int faceLight(BlockPos pos, BlockState state, Direction face) {
        if (face == null || state.getLightEmission() != 0 || !state.isSolidRender()) {
            return 0;
        }
        return lighting.light(pos, face.get3DDataValue());
    }

    /** The current immutable world-space chroma field, published with the terrain lift. */
    public static BounceColor bounceColor() {
        return instance != null && instance.world == Minecraft.getInstance().level ? lighting.color : null;
    }

    public static int applyLight(int packed, int bounce) {
        int sky = LightCoordsUtil.smoothSky(packed);
        int remaining = Math.max(0, SunBounce.MAX_SKY_COORD - sky);
        int lift = (remaining * bounce + SunBounce.MAX_SKY_COORD / 2) / SunBounce.MAX_SKY_COORD;
        return LightCoordsUtil.smoothPack(LightCoordsUtil.smoothBlock(packed), sky + lift);
    }

    private void tick(Minecraft client) {
        if (world != client.level) {
            reset(client, client.level, false);
        }
        if (!LanternOptions.bounceEnabled() || world == null || world.dimension() != Level.OVERWORLD || client.player == null) {
            return;
        }

        var camera = client.gameRenderer.mainCamera().blockPosition();
        var anchor = new BlockPos(snap(camera.getX()), snap(camera.getY()), snap(camera.getZ()));
        var request = new Request(anchor, occupancyRevision, worldRevision);

        if (solving || !capturing && request.equals(requested)) {
            return;
        }
        if (!capturing && (snapshot == null || !snapshot.anchor.equals(anchor))) {
            snapshot = new TerrainSnapshot(anchor, LanternOptions.coloredBounceEnabled());
        }
        capturing = true;
        boolean complete;
        try (var timing = TerrainTiming.start("snapshot")) {
            complete = snapshot.capture(world);
        }
        if (complete) {
            capturing = false;
            submit(client, new Request(snapshot.anchor, occupancyRevision, worldRevision), snapshot);
        }
    }

    private void submit(Minecraft client, Request request, TerrainSnapshot complete) {
        solving = true;
        requested = request;
        var visibility = sunVisibility;
        CompletableFuture.supplyAsync(() -> complete.calculate(visibility), worker)
            .whenComplete((result, failure) -> client.execute(() -> {
                solving = false;
                if (failure != null) {
                    if (request.equals(requested)) {
                        requested = null;
                    }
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
        capturing = false;
        snapshot = null;
        sunVisibility = new SunVisibility();
        publish(client, TerrainField.EMPTY, remesh);
    }

    private void publish(Minecraft client, TerrainField next, boolean remesh) {
        var previous = lighting;
        lighting = next;
        if (!remesh) {
            return;
        }
        try (var timing = TerrainTiming.start("remesh")) {
            var sections = new LongOpenHashSet(previous.sections.keySet());
            sections.addAll(next.sections.keySet());
            for (long key : sections) {
                if (!Arrays.equals(previous.sections.get(key), next.sections.get(key))) {
                    var pos = SectionPos.of(key);
                    client.levelExtractor.setSectionDirty(pos.x(), pos.y(), pos.z());
                    if (timing != null) {
                        timing.sections++;
                    }
                }
            }
        }
    }

    private void chunkChanged(ClientLevel level, int x, int z) {
        terrainChanged(level, x << 4, z << 4, (x << 4) + 15, (z << 4) + 15);
    }

    private void terrainChanged(ClientLevel level, int minX, int minZ, int maxX, int maxZ) {
        if (level == world && snapshot != null && LanternOptions.bounceEnabled()
            && snapshot.invalidate(minX, minZ, maxX, maxZ)) {
            occupancyRevision++;
        }
    }

    private static int snap(int coordinate) {
        return Math.floorDiv(coordinate + ANCHOR_STEP / 2, ANCHOR_STEP) * ANCHOR_STEP;
    }

    private record Request(BlockPos anchor, long occupancyRevision, long worldRevision) {}

    public record BounceColor(BlockPos origin, byte[] texels) {
        public static final int SIZE = TerrainSnapshot.SIZE;
    }
}
