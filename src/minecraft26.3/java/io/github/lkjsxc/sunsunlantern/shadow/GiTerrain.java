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
import io.github.lkjsxc.sunsunlantern.TextureUpload;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.settings.LanternOptions;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.nio.ByteBuffer;
import java.util.ArrayList;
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
import org.joml.Vector4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

public final class GiTerrain extends RenderPipeline {
    public static final boolean ENABLED = Boolean.getBoolean("sunsunlantern.gi");
    public static final Identifier STOCK = Identifier.fromNamespaceAndPath("sunsunlantern", "core/gi_terrain");
    public static final Identifier SODIUM = Identifier.fromNamespaceAndPath("sunsunlantern", "core/gi_sodium");
    private static final int SIZE = 32, ROW_WIDTH = SIZE * 6 * DiffuseField.LAYERS;
    private static final String QUALITY_OVERRIDE = System.getProperty("sunsunlantern.giQuality", "");
    private static final boolean TIMING = Boolean.getBoolean("sunsunlantern.giTiming");
    private static final Map<RenderPipeline, GiTerrain> VARIANTS = new IdentityHashMap<>();
    private static final BindGroupLayout LAYOUT = BindGroupLayout.builder()
        .withUniform("LanternGi", UniformType.UNIFORM_BUFFER)
        .withUniform("LanternRadiance", UniformType.COMBINED_IMAGE_SAMPLER)
        .build();
    private static final java.util.concurrent.ExecutorService WORKER = Executors.newSingleThreadExecutor(task -> {
        var thread = new Thread(task, "Sunsun Lantern diffuse field");
        thread.setDaemon(true);
        thread.setPriority(Thread.NORM_PRIORITY - 2);
        return thread;
    });

    private static GpuTexture field;
    private static GpuTextureView fieldView;
    private static ByteBuffer staging;
    private static GpuBufferSlice frame;
    private static ClientLevel world;
    private static GiScene scene;
    private static Domain domain;
    private static Sun sun;
    private static Quality quality;
    private static long generation;
    private static CompletableFuture<Update> pending;
    private static DiffuseField solver;
    private static GiScene solverScene;
    private static Domain solverDomain;
    private static Quality solverQuality;
    private static long solverGeneration;
    private static boolean skylitCamera;
    private static boolean loggedPipeline;
    private static boolean complete;
    private static volatile Layer layer = Layer.COLOR;

    private record Update(long generation, DiffuseField field, GiScene snapshot, Domain bounds, Quality quality,
                          List<DiffuseField.Band> bands,
                          long elapsedNs, long bufferBytes, int sweeps) {}

    public enum Layer { COLOR, SOURCE, DIRECT, BOUNCE1, BOUNCE2, SKY_VISIBILITY, FOG, BLOCKERS }

    private GiTerrain(RenderPipeline original, Identifier shader) {
        super(Identifier.fromNamespaceAndPath("sunsunlantern", "gi/" + original.getLocation().getNamespace()
                + "/" + original.getLocation().getPath()),
            Map.of(ShaderType.VERTEX, shader, ShaderType.FRAGMENT, shader), original.getShaderDefines(),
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

    public static void inspect(Layer next) {
        layer = next;
    }

    public static boolean inspecting() {
        return active() && layer != Layer.COLOR;
    }

    public static boolean inspectingFog() {
        return ENABLED && layer == Layer.FOG;
    }

    public static boolean drawHaze() {
        return !active() || skylitCamera && (layer == Layer.COLOR || layer == Layer.FOG);
    }

    public static boolean active() {
        return frame != null;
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
                solverDomain = null;
                generation++;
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
        double angle = Math.rint(state.skyRenderState.sunAngle * 96 / Math.PI) * Math.PI / 96;
        float brightness = Math.clamp((float) Math.cos(angle) / 0.18f, 0, 1) * state.skyRenderState.rainBrightness;
        var nextSun = new Sun(-Math.sin(angle), Math.cos(angle), 0, Math.round(brightness * 8) / 8.0f);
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
                GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT,
                GpuFormat.RGBA16_FLOAT, ROW_WIDTH, SIZE * SIZE, 1, 1);
            fieldView = device.createTextureView(field);
            staging = MemoryUtil.memAlloc(ROW_WIDTH * 8);
        }
        if (world != level || !next.equals(domain) || !nextSun.equals(sun) || nextQuality != quality || !nextScene.geometryEquals(scene)) {
            world = level;
            domain = next;
            sun = nextSun;
            quality = nextQuality;
            scene = nextScene;
            complete = false;
            generation++;
            encoder.clearColorTexture(field, new Vector4f());
            if (TIMING) LanternClient.LOGGER.info("GI invalidation epoch={} ns={}", generation, System.nanoTime());
        }

        if (pending != null && pending.isDone()) {
            try {
                var update = pending.join();
                solver = update.field;
                solverScene = update.snapshot;
                solverDomain = update.bounds;
                solverQuality = update.quality;
                solverGeneration = update.generation;
                if (update.generation == generation) {
                    for (var band : update.bands) {
                        staging.asShortBuffer().put(band.texels());
                        TextureUpload.write(encoder, field, staging, 0, band.y() * SIZE + band.z(), ROW_WIDTH, 1);
                    }
                    complete = solver.complete();
                    if (TIMING) {
                        LanternClient.LOGGER.info("GI worker epoch={} sweep={} ns={} rows={} bytes={} complete={}",
                            generation, update.sweeps, update.elapsedNs, update.bands.size(), update.bufferBytes, complete);
                    }
                }
            } catch (java.util.concurrent.CompletionException failure) {
                LanternClient.LOGGER.error("Diffuse terrain calculation failed", failure.getCause());
                complete = true;
            }
            pending = null;
        }
        if (pending == null && !complete) {
            GiScene captured = scene;
            Domain bounds = domain;
            Sun lighting = sun;
            DiffuseField previous = bounds.equals(solverDomain) && nextQuality == solverQuality ? solver : null;
            boolean reuseVisibility = captured.sameVisibility(solverScene);
            long previousRevision = solverGeneration;
            long revision = generation;
            pending = CompletableFuture.supplyAsync(() -> {
                long start = System.nanoTime();
                var task = previous;
                if (task == null) {
                    task = new DiffuseField(captured.prepare(), bounds, lighting, nextQuality);
                } else if (previousRevision != revision) {
                    task.restart(captured.prepare(), lighting, reuseVisibility);
                }
                var bands = task.advance(nextQuality.sliceNs);
                long elapsed = System.nanoTime() - start;
                return new Update(revision, task, captured, bounds, nextQuality, bands, elapsed, task.complete() && TIMING ? task.bufferBytes() : 0,
                    task.completedSweeps());
            }, WORKER);
        }

        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.malloc(32);
            bytes.putFloat((float) (camera.pos.x - domain.x())).putFloat((float) (camera.pos.y - domain.y()))
                .putFloat((float) (camera.pos.z - domain.z())).putFloat(0);
            bytes.putInt(SIZE).putInt(layer.ordinal()).putInt(0).putInt(0).flip();
            frame = encoder.transientMemory().uploadGpu(bytes, device.getDeviceInfo().limits().minUniformOffsetAlignment(),
                GpuBuffer.USAGE_UNIFORM);
        }
    }

    static void close() {
        frame = null;
        WORKER.shutdownNow();
        if (field != null) {
            fieldView.close();
            field.close();
            field = null;
            MemoryUtil.memFree(staging);
        }
    }
}
