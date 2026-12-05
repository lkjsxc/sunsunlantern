package io.github.lkjsxc.sunsunlantern.shadow;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.InspectionLayer;
import io.github.lkjsxc.sunsunlantern.TextureUpload;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.GiPublication;
import io.github.lkjsxc.sunsunlantern.core.GiPublication.Ticket;
import io.github.lkjsxc.sunsunlantern.settings.LanternOptions;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.material.FogType;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

public final class GiTerrain extends RenderPipeline {
    public static final boolean ENABLED = Boolean.getBoolean("sunsunlantern.gi");
    public static final Identifier STOCK = Identifier.fromNamespaceAndPath("sunsunlantern", "core/gi_terrain");
    public static final Identifier SODIUM = Identifier.fromNamespaceAndPath("sunsunlantern", "core/gi_sodium");
    private static final int SIZE = 32, TEXELS_PER_CELL = 6 * DiffuseField.LAYERS;
    private static final int ROW_WIDTH = SIZE * TEXELS_PER_CELL;
    private static final GiPublication PUBLICATION = new GiPublication(SIZE);
    private static final Map<Long, GiScene.CapturedHeight> CAPTURED_COLUMNS = new HashMap<>();
    private static final String QUALITY_OVERRIDE = System.getProperty("sunsunlantern.giQuality", "");
    private static final boolean TIMING = Boolean.getBoolean("sunsunlantern.giTiming");
    private static final Map<RenderPipeline, GiTerrain> VARIANTS = new IdentityHashMap<>();
    private static final BindGroupLayout LAYOUT = BindGroupLayout.builder()
        .withUniform("LanternGi", UniformType.UNIFORM_BUFFER)
        .withUniform("LanternRadiance", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LanternRadianceValid", UniformType.COMBINED_IMAGE_SAMPLER)
        .build();
    private static final java.util.concurrent.ExecutorService WORKER = Executors.newSingleThreadExecutor(task -> {
        var thread = new Thread(task, "Sunsun Lantern diffuse field");
        thread.setDaemon(true);
        thread.setPriority(Thread.NORM_PRIORITY - 2);
        return thread;
    });

    private static GpuTexture field;
    private static GpuTextureView fieldView;
    private static GpuTexture validity;
    private static GpuTextureView validityView;
    private static ByteBuffer staging;
    private static ByteBuffer mask;
    private static GpuBufferSlice frame;
    private static ClientLevel world;
    private static GiScene scene;
    private static Domain domain;
    private static Sun sun;
    private static Quality quality;
    private static boolean geometryDirty;
    private static CompletableFuture<Update> pending;
    private static DiffuseField solver;
    private static GiScene solverScene;
    private static Quality solverQuality;
    private static Ticket solverTicket;
    private static ClientLevel solverWorld;
    private static boolean skylitCamera;
    private static boolean loggedPipeline;
    private static boolean complete;

    private record Update(ClientLevel world, Ticket ticket, DiffuseField field, GiScene snapshot, Quality quality,
                          List<DiffuseField.Band> bands, long elapsedNs, long rebuilds, int sweeps) {}

    private GiTerrain(RenderPipeline original, Identifier shader) {
        super(Identifier.fromNamespaceAndPath("sunsunlantern", "gi/" + original.getLocation().getNamespace()
                + "/" + original.getLocation().getPath()),
            Map.of(ShaderType.VERTEX, shader, ShaderType.FRAGMENT, shader), original.getShaderDefines().withOverrides(DiffuseShaderDefines.LIGHT),
            layouts(original), original.getColorTargetStates().toArray(ColorTargetState[]::new),
            original.getDepthStencilState(), original.getPolygonMode(), original.isCull(),
            original.getVertexFormatBindings().toArray(VertexFormat[]::new), original.getPrimitiveTopology(),
            original.pushConstantSize(), original.getSortKey());
    }

    private static ArrayList<BindGroupLayout> layouts(RenderPipeline original) {
        var layouts = new ArrayList<>(original.getBindGroupLayouts());
        layouts.add(LAYOUT);
        return layouts;
    }

    public static void registerStock(Consumer<RenderPipeline> register) {
        if (!ENABLED) return;
        for (var original : List.of(RenderPipelines.SOLID_TERRAIN, RenderPipelines.SOLID_TERRAIN_MULTIDRAW,
            RenderPipelines.CUTOUT_TERRAIN, RenderPipelines.CUTOUT_TERRAIN_MULTIDRAW)) {
            var variant = new GiTerrain(original, STOCK);
            VARIANTS.put(original, variant);
            register.accept(variant);
        }
    }

    public static boolean inspecting() {
        return InspectionLayer.current() == InspectionLayer.FOG || active() && InspectionLayer.current() != InspectionLayer.COLOR;
    }

    public static boolean drawHaze() {
        return !active() || skylitCamera && (InspectionLayer.current() == InspectionLayer.COLOR || InspectionLayer.current() == InspectionLayer.FOG);
    }

    public static boolean active() {
        return frame != null;
    }

    static void geometryChanged(ClientLevel level, int sx, int sy, int sz, boolean blocksSky) {
        if (level != world) return;
        var height = CAPTURED_COLUMNS.get(GiScene.columnKey(sx, sz));
        if (height != null && sy >= height.min() && (blocksSky || sy <= height.max())) geometryDirty = true;
    }

    static void chunkUnloaded(ClientLevel level, int sx, int sz) {
        if (level == world && CAPTURED_COLUMNS.containsKey(GiScene.columnKey(sx, sz))) geometryDirty = true;
    }

    public static boolean bind(RenderPass pass, RenderPipeline original, boolean sodium) {
        if (!active() || original == null) return false;
        var variant = VARIANTS.computeIfAbsent(original, pipeline -> new GiTerrain(pipeline, sodium ? SODIUM : STOCK));
        var compiled = RenderSystem.getCompiledPipelineNullable(variant);
        if (compiled == null) return false;
        if (!loggedPipeline) {
            loggedPipeline = true;
            LanternClient.LOGGER.info("Diffuse terrain ready on {} ({})",
                RenderSystem.getDevice().getDeviceInfo().backendName(), sodium ? "Sodium" : "stock");
        }
        pass.setPipeline(compiled);
        var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        pass.setUniform("LanternGi", frame);
        pass.setUniform("LanternRadiance", fieldView, nearest);
        pass.setUniform("LanternRadianceValid", validityView, nearest);
        return true;
    }

    public static void begin(LevelRenderState state) {
        frame = null;
        if (!ENABLED) return;
        var level = Minecraft.getInstance().level;
        var volume = ShadowClient.activeVolume();
        if (level == null || level.dimension() != Level.OVERWORLD || volume == null
            || state.cameraRenderState.fogType != FogType.NONE || state.renderWireframeTerrain) {
            // Drop world references on disconnect. Underwater preserves the same-world cache.
            if (level != world) {
                world = null;
                domain = null;
                scene = null;
                solver = null;
                solverScene = null;
                solverTicket = null;
                solverWorld = null;
                CAPTURED_COLUMNS.clear();
                PUBLICATION.invalidate(false);
            }
            return;
        }

        var camera = state.cameraRenderState;
        var pos = camera.blockPos;
        skylitCamera = level.getBrightness(LightLayer.SKY, pos) > 0;
        Domain next = domain;
        if (level != world || next == null || pos.getX() < next.x() + 6 || pos.getX() >= next.x() + SIZE - 6
            || pos.getY() < next.y() + 6 || pos.getY() >= next.y() + SIZE - 6
            || pos.getZ() < next.z() + 6 || pos.getZ() >= next.z() + SIZE - 6) {
            next = new Domain((pos.getX() & ~7) - 12, (pos.getY() & ~7) - 10, (pos.getZ() & ~7) - 12, SIZE);
        }
        // Quantize slow changes to keep a full solve time between transport generations.
        double angle = Sun.sampleAngle(state.skyRenderState.sunAngle);
        var nextSun = new Sun(-Math.sin(angle), Math.cos(angle), 0,
            Sun.samplePower(Math.cos(angle), state.skyRenderState.rainBrightness));
        Quality nextQuality = switch (QUALITY_OVERRIDE) {
            case "fast" -> Quality.FAST;
            case "full" -> Quality.FULL;
            default -> LanternOptions.fullDiffuseQuality() ? Quality.FULL : Quality.FAST;
        };
        var nextScene = new GiScene(volume, (next.x() >> 4) - 2, (next.y() >> 4) - 1, (next.z() >> 4) - 2);
        var device = RenderSystem.getDevice();
        var encoder = device.createCommandEncoder();
        if (field == null) {
            field = device.createTexture("Sunsun Lantern diffuse radiance",
                GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
                GpuFormat.RGBA16_FLOAT, ROW_WIDTH, SIZE * SIZE, 1, 1);
            fieldView = device.createTextureView(field);
            validity = device.createTexture("Sunsun Lantern radiance validity",
                GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
                GpuFormat.R8_UNORM, SIZE, SIZE * SIZE, 1, 1);
            validityView = device.createTextureView(validity);
            staging = MemoryUtil.memAlloc(ROW_WIDTH * 8);
            mask = MemoryUtil.memAlloc(SIZE * SIZE * SIZE);
        }
        long now = System.nanoTime();
        boolean reset = world != level || nextQuality != quality;
        boolean recenter = !next.equals(domain);
        boolean changedScene = !nextScene.sameCapture(scene);
        boolean changedSun = !nextSun.equals(sun);
        boolean changedEmitters = changedScene && nextScene.changedSources(scene);
        boolean visibilityChanged = geometryDirty || changedScene && nextScene.changedKnownGeometry(scene);
        int before = PUBLICATION.coverage();
        if (recenter) {
            PUBLICATION.domain(next);
            // Every retained receiver is less than one domain width from the old
            // capture origin. Keep all columns which any such capture could have used.
            int sx = next.x() >> 4, sz = next.z() >> 4;
            CAPTURED_COLUMNS.keySet().removeIf(key -> Math.abs((int) (key >> 32) - sx) > 6 || Math.abs(key.intValue() - sz) > 6);
        }
        if (reset || visibilityChanged) {
            // Higher bounces can depend on donors throughout the domain. Revoke the
            // publication when a captured column changed, including rows in other rooms.
            PUBLICATION.invalidate(visibilityChanged && !reset);
            CAPTURED_COLUMNS.clear();
        }
        if (changedScene) PUBLICATION.captureChanged();
        if (changedSun || changedEmitters) PUBLICATION.sourceChanged(now);
        PUBLICATION.expire(now);
        if (TIMING && (reset || visibilityChanged || recenter || changedSun || changedScene)) {
            LanternClient.LOGGER.info("GI transition ns={} reset={} recenter={} geometry={} sun={} capture={} emitter={} before={} retained={}",
                now, reset, recenter, visibilityChanged, changedSun, changedScene, changedEmitters,
                before, PUBLICATION.coverage());
        }
        world = level;
        domain = next;
        sun = nextSun;
        quality = nextQuality;
        scene = nextScene;
        geometryDirty = false;

        if (pending != null && pending.isDone()) {
            try {
                var update = pending.join();
                if (update.world == world) {
                    solver = update.field;
                    solverScene = update.snapshot;
                    solverQuality = update.quality;
                    solverTicket = update.ticket;
                    solverWorld = update.world;
                }
                if (PUBLICATION.accepts(update.ticket)) {
                    long uploadStart = System.nanoTime();
                    int uploaded = 0, indirect = 0;
                    for (var band : update.bands) {
                        int cells = PUBLICATION.publish(update.ticket, band.y(), band.z(), band.sweep(), now,
                            (offset, x, y, width) -> {
                                int texels = width * TEXELS_PER_CELL;
                                staging.clear();
                                staging.asShortBuffer().put(band.texels(), offset * TEXELS_PER_CELL * 4, texels * 4);
                                staging.limit(texels * 8);
                                TextureUpload.write(encoder, field, staging, x * TEXELS_PER_CELL, y, texels, 1);
                            });
                        uploaded += cells;
                        if (band.sweep() > 0 && cells > 0) indirect++;
                    }
                    if (update.sweeps > 0 && update.snapshot.sameCapture(scene)) {
                        PUBLICATION.finishPrimary(update.ticket, now);
                    }
                    complete = solver.complete();
                    if (TIMING) {
                        LanternClient.LOGGER.info("GI publish ns={} first={} covered={} cells={} uploadNs={} visibility={} source={}",
                            System.nanoTime(), indirect, PUBLICATION.coverage(), uploaded, System.nanoTime() - uploadStart,
                            update.ticket.visibility(), update.ticket.source());
                        LanternClient.LOGGER.info("GI worker epoch={} sweep={} ns={} rows={} rebuilds={} complete={}",
                            update.ticket.visibility(), update.sweeps, update.elapsedNs, update.bands.size(), update.rebuilds, complete);
                    }
                } else if (TIMING) {
                    LanternClient.LOGGER.info("GI discarded ns={} visibility={} source={}",
                        now, update.ticket.visibility(), update.ticket.source());
                }
            } catch (java.util.concurrent.CompletionException failure) {
                LanternClient.LOGGER.error("Diffuse terrain calculation failed", failure.getCause());
                PUBLICATION.invalidate(false);
                solver = null;
                solverScene = null;
                solverTicket = null;
            }
            pending = null;
        }
        if (pending == null) {
            var ticket = PUBLICATION.solve(complete);
            if (!complete || ticket != solverTicket) {
                schedule(level, ticket, scene, sun, quality);
            }
        }
        mask.clear();
        if (PUBLICATION.writeMask(mask)) {
            TextureUpload.write(encoder, validity, mask, 0, 0, SIZE, SIZE * SIZE);
        }

        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.malloc(48);
            bytes.putFloat((float) (camera.pos.x - domain.x())).putFloat((float) (camera.pos.y - domain.y()))
                .putFloat((float) (camera.pos.z - domain.z())).putFloat(0);
            int atlasOrigin = (domain.x() & 31) | (domain.y() & 31) << 5 | (domain.z() & 31) << 10;
            bytes.putInt(SIZE).putInt(InspectionLayer.current().ordinal()).putInt(atlasOrigin).putInt(0);
            bytes.putFloat((float) sun.x()).putFloat((float) sun.y()).putFloat(sun.power()).putFloat(0).flip();
            frame = encoder.transientMemory().uploadGpu(bytes, device.getDeviceInfo().limits().minUniformOffsetAlignment(),
                GpuBuffer.USAGE_UNIFORM);
        }
    }

    private static void schedule(ClientLevel level, Ticket ticket, GiScene captured, Sun lighting, Quality preset) {
        var previous = solverWorld == level && preset == solverQuality ? solver : null;
        var priorScene = solverScene;
        var priorTicket = solverTicket;
        if (priorTicket != ticket) {
            complete = false;
            captured.rememberColumns(CAPTURED_COLUMNS);
            if (TIMING) LanternClient.LOGGER.info("GI solve ns={} visibility={} source={}",
                System.nanoTime(), ticket.visibility(), ticket.source());
        }
        pending = CompletableFuture.supplyAsync(() -> {
            long start = System.nanoTime();
            var task = previous;
            GiScene prepared = priorScene;
            if (priorTicket != ticket || task == null) {
                prepared = captured.sameCapture(priorScene) && previous != null ? priorScene : captured.prepare();
                if (task == null) {
                    task = new DiffuseField(prepared, ticket.domain(), lighting, preset);
                } else {
                    task.recenter(prepared, ticket.domain(), lighting, captured.dirtySince(priorScene));
                }
            }
            long rebuilds = task.visibilityRebuilds();
            var bands = task.advance(Math.max(0, preset.sliceNs - (System.nanoTime() - start)));
            long elapsed = System.nanoTime() - start;
            return new Update(level, ticket, task, prepared, preset, bands, elapsed,
                task.visibilityRebuilds() - rebuilds, task.completedSweeps());
        }, WORKER);
    }

    static void close() {
        frame = null;
        WORKER.shutdownNow();
        if (field != null) {
            fieldView.close();
            field.close();
            validityView.close();
            validity.close();
            field = null;
            MemoryUtil.memFree(staging);
            MemoryUtil.memFree(mask);
        }
    }
}
