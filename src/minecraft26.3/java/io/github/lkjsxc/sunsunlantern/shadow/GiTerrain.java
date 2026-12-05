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
import io.github.lkjsxc.sunsunlantern.settings.LanternOptions;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import io.github.lkjsxc.sunsunlantern.core.GiFramePolicy;
import io.github.lkjsxc.sunsunlantern.core.VisibleFaceMeter;
import io.github.lkjsxc.sunsunlantern.core.FarOptics;
import org.joml.Matrix4f;
import io.github.lkjsxc.sunsunlantern.core.CelestialGiKey;
import io.github.lkjsxc.sunsunlantern.core.CelestialUniforms;
import io.github.lkjsxc.sunsunlantern.atmosphere.ViewCelestial;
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
    private static ClientLevel solverWorld;
    private static CelestialGiKey celestialKey = new CelestialGiKey();
    private static boolean skylitCamera;
    private static boolean loggedPipeline;
    private static boolean complete, prepared;
    private static final VisibleFaceMeter METER = new VisibleFaceMeter();
    private static final Matrix4f CLIP_TO_WORLD = new Matrix4f();
    private static final Vector4f RAY = new Vector4f();

    private record Update(ClientLevel world, long generation, DiffuseField field, GiScene snapshot, Domain bounds, Quality quality,
                          List<DiffuseField.Band> bands,
                          long elapsedNs, long bufferBytes, int sweeps) {}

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

    public static FarOptics.DiffuseTier tier() {
        boolean full = switch (QUALITY_OVERRIDE) {
            case "fast" -> false;
            case "full" -> true;
            default -> LanternOptions.fullDiffuseQuality();
        };
        return FarOptics.tier(ENABLED, LanternOptions.diffuseRequested(), full);
    }

    public static boolean requested() { return tier() != FarOptics.DiffuseTier.OFF; }

    public static boolean inspecting() {
        return InspectionLayer.current() == InspectionLayer.FOG || active() && InspectionLayer.current() != InspectionLayer.COLOR;
    }

    public static boolean drawHaze() {
        return !active() || skylitCamera && (InspectionLayer.current() == InspectionLayer.COLOR || InspectionLayer.current() == InspectionLayer.FOG);
    }

    public static boolean active() {
        return frame != null;
    }

    public static boolean bind(RenderPass pass, RenderPipeline original, boolean sodium) {
        if (!active() || original == null || !DiffuseShaderDefines.sdrTarget(original)) return false;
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

    public static void prepare(LevelRenderState state, Matrix4f projection) {
        frame = null;
        prepared = false;
        if (!ENABLED) return;
        if (!requested()) {
            if (domain != null) {
                generation++;
                METER.revoke(generation);
                domain = null;
                complete = false;
            }
            return;
        }
        var level = Minecraft.getInstance().level;
        var volume = ShadowClient.activeVolume();
        if (!ViewCelestial.active() || level == null || level.dimension() != Level.OVERWORLD || volume == null
            || state.cameraRenderState.fogType != FogType.NONE || state.renderWireframeTerrain) {
            // Drop world references on disconnect. Underwater preserves the same-world cache.
            if (level != world) {
                world = null;
                domain = null;
                scene = null;
                GiScene.clearCapture();
                solver = null;
                solverScene = null;
                solverDomain = null;
                solverWorld = null;
                celestialKey = new CelestialGiKey();
                generation++;
                METER.revoke(generation);
            } else if (volume == null && domain != null) {
                generation++;
                METER.revoke(generation);
                domain = null;
                complete = false;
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
        if (level != world) celestialKey = new CelestialGiKey();
        celestialKey.update(ViewCelestial.state());
        var nextSun = celestialKey.transport();
        Quality nextQuality = tier() == FarOptics.DiffuseTier.FULL ? Quality.FULL : Quality.FAST;
        var held = ShadowClient.heldLights().snapshot(Minecraft.getInstance().player, state.worldPartialTicks);
        var nextScene = GiScene.capture(volume, (next.x() >> 4) - 2, (next.y() >> 4) - 1, (next.z() >> 4) - 2,
            level == world ? scene : null, held);
        held = nextScene.heldLights();
        var device = RenderSystem.getDevice();
        var encoder = device.createCommandEncoder();
        if (field == null) {
            field = device.createTexture("Sunsun Lantern diffuse radiance",
                GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT,
                GpuFormat.RGBA16_FLOAT, ROW_WIDTH, SIZE * SIZE, 1, 1);
            fieldView = device.createTextureView(field);
            staging = MemoryUtil.memAlloc(ROW_WIDTH * 8);
        }
        boolean captureChanged = world != level || !next.equals(domain) || nextQuality != quality || !nextScene.geometryEquals(scene);
        boolean sourcesChanged = !nextSun.equals(sun) || scene == null || !held.equals(scene.heldLights());
        boolean removedHeld = scene != null && held.size() < scene.heldLights().size();
        // Let a coherent generation finish under continuous movement/time changes.
        // Geometry and source removal must revoke the old atlas immediately.
        if (GiFramePolicy.invalidate(captureChanged, removedHeld, complete, sourcesChanged)) {
            world = level;
            domain = next;
            sun = nextSun;
            quality = nextQuality;
            scene = nextScene;
            complete = false;
            generation++;
            METER.revoke(generation);
            ViewCelestial.meter().beginMetering();
            encoder.clearColorTexture(field, new Vector4f());
            if (TIMING) LanternClient.LOGGER.info("GI invalidation epoch={} ns={}", generation, System.nanoTime());
        }

        boolean meter = InspectionLayer.current() == InspectionLayer.COLOR;
        long meterStart = TIMING ? System.nanoTime() : 0;
        if (meter) {
            projection.mul(camera.viewRotationMatrix, CLIP_TO_WORLD).invert();
            METER.beginSelection();
            // One ray per 8x4 screen stratum. No readback or per-frame sample allocation.
            for (int j = 0; j < 4; j++) for (int i = 0; i < 8; i++) {
                RAY.set((i + 0.5f) / 4 - 1, (j + 0.5f) / 2 - 1, 0.5f, 1);
                CLIP_TO_WORLD.transform(RAY);
                if (RAY.w != 0) METER.select(scene, domain, camera.pos.x, camera.pos.y, camera.pos.z,
                    RAY.x / RAY.w, RAY.y / RAY.w, RAY.z / RAY.w);
            }
            METER.endSelection();
        }

        if (pending != null && pending.isDone()) {
            try {
                var update = pending.join();
                if (update.world == world) {
                    solver = update.field;
                    solverScene = update.snapshot;
                    solverDomain = update.bounds;
                    solverQuality = update.quality;
                    solverWorld = update.world;
                    solverGeneration = update.generation;
                }
                if (GiFramePolicy.accepts(world, generation, update.world, update.generation)) {
                    for (var band : update.bands) {
                        staging.asShortBuffer().put(band.texels());
                        TextureUpload.write(encoder, field, staging, 0, band.y() * SIZE + band.z(), ROW_WIDTH, 1);
                        METER.accept(generation, band, SIZE, quality.finalSweep());
                    }
                    complete = solver.complete();
                    if (complete) METER.complete(generation);
                    if (TIMING) {
                        LanternClient.LOGGER.info("GI worker epoch={} sweep={} ns={} rows={} bytes={} complete={}",
                            generation, update.sweeps, update.elapsedNs, update.bands.size(), update.bufferBytes, complete);
                    }
                }
            } catch (RuntimeException failure) {
                LanternClient.LOGGER.error("Diffuse terrain calculation or publication failed", failure);
                complete = true;
                solver = null;
                solverScene = null;
                solverDomain = null;
                solverWorld = null;
                pending = null;
                METER.revoke(generation);
                ViewCelestial.meter().beginMetering();
                encoder.clearColorTexture(field, new Vector4f());
            }
            pending = null;
        }
        if (meter) {
            METER.meter(generation, ViewCelestial.meter());
            if (TIMING) LanternClient.LOGGER.info("GI meter epoch={} complete={} samples={} ns={}",
                generation, complete, ViewCelestial.meter().acceptedSamples(), System.nanoTime() - meterStart);
        }
        if (pending == null && !complete) {
            GiScene captured = scene;
            Domain bounds = domain;
            Sun lighting = sun;
            DiffuseField previous = solverWorld == world && solverDomain != null
                && bounds.size() == solverDomain.size() && nextQuality == solverQuality ? solver : null;
            GiScene priorScene = solverScene;
            ClientLevel capturedWorld = world;
            long previousRevision = solverGeneration;
            long revision = generation;
            pending = CompletableFuture.supplyAsync(() -> {
                long start = System.nanoTime();
                var task = previous;
                GiScene prepared = priorScene;
                if (task == null || previousRevision != revision) {
                    prepared = captured.prepare(previous == null ? null : priorScene);
                    if (task == null) {
                        task = new DiffuseField(prepared, bounds, lighting, nextQuality);
                    } else {
                        task.recenter(prepared, bounds, lighting, captured.dirtySince(priorScene));
                    }
                }
                var bands = task.advance(nextQuality.sliceNs);
                long elapsed = System.nanoTime() - start;
                return new Update(capturedWorld, revision, task, prepared, bounds, nextQuality, bands, elapsed, task.complete() && TIMING ? task.bufferBytes() : 0,
                    task.completedSweeps());
            }, WORKER);
        }

        prepared = true;
    }

    public static boolean metering() { return prepared && InspectionLayer.current() == InspectionLayer.COLOR; }

    public static void begin(LevelRenderState state) {
        if (!prepared) return;
        var camera = state.cameraRenderState;
        var device = RenderSystem.getDevice();
        var encoder = device.createCommandEncoder();
        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.malloc(32 + CelestialUniforms.PRIMARY_BYTES);
            bytes.putFloat((float) (camera.pos.x - domain.x())).putFloat((float) (camera.pos.y - domain.y()))
                .putFloat((float) (camera.pos.z - domain.z())).putFloat(0);
            bytes.putInt(SIZE).putInt(InspectionLayer.current().ordinal()).putInt(0).putInt(skylitCamera ? 1 : 0);
            CelestialUniforms.primary(bytes, ViewCelestial.state(), ViewCelestial.gain());
            bytes.flip();
            frame = encoder.transientMemory().uploadGpu(bytes, device.getDeviceInfo().limits().minUniformOffsetAlignment(),
                GpuBuffer.USAGE_UNIFORM);
        }
    }

    public static void end() { frame = null; prepared = false; }

    static void close() {
        end();
        METER.revoke(++generation);
        WORKER.shutdownNow();
        if (field != null) {
            fieldView.close();
            field.close();
            field = null;
            MemoryUtil.memFree(staging);
        }
    }
}
