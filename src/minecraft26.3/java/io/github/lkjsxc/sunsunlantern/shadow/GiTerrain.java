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
import io.github.lkjsxc.sunsunlantern.view.BackgroundPipelines;
import io.github.lkjsxc.sunsunlantern.InspectionLayer;
import io.github.lkjsxc.sunsunlantern.atmosphere.CameraSkylight;
import io.github.lkjsxc.sunsunlantern.atmosphere.ViewCelestial;
import io.github.lkjsxc.sunsunlantern.core.CelestialGiKey;
import io.github.lkjsxc.sunsunlantern.core.CelestialUniforms;
import io.github.lkjsxc.sunsunlantern.core.SunDetail;
import io.github.lkjsxc.sunsunlantern.core.FarOptics;
import io.github.lkjsxc.sunsunlantern.core.VisibleFaceMeter;
import io.github.lkjsxc.sunsunlantern.TextureUpload;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.GiPublication;
import io.github.lkjsxc.sunsunlantern.core.GiSparseTransfers;
import io.github.lkjsxc.sunsunlantern.core.GiDisplayHistory;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.PublicationPasses;
import io.github.lkjsxc.sunsunlantern.core.GiPublication.Ticket;
import io.github.lkjsxc.sunsunlantern.settings.LanternOptions;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import io.github.lkjsxc.sunsunlantern.water.WaterPipelines;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.BitSet;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.core.BlockPos;
import io.github.lkjsxc.sunsunlantern.core.EditLightRegions;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.material.FogType;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

public final class GiTerrain extends RenderPipeline {
    public static final Identifier STOCK = Identifier.fromNamespaceAndPath("sunsunlantern", "core/gi_terrain");
    public static final Identifier SODIUM = Identifier.fromNamespaceAndPath("sunsunlantern", "core/gi_sodium");
    public static final Identifier SODIUM_TINT = Identifier.fromNamespaceAndPath("sunsunlantern", "core/gi_sodium_tint");
    private static final int SIZE = 32, TEXELS_PER_CELL = 6 * GiDisplayHistory.LAYERS;
    private static final int ROW_WIDTH = SIZE * TEXELS_PER_CELL;
    private static final GiPublication PUBLICATION = new GiPublication(SIZE);
    private static GiDisplayHistory history;
    private static PublicationPasses workerPasses;
    private static int workerDetailKey;
    private static final GiFrameTrace TRACE = GiFrameTrace.open(SIZE);
    private static final Map<Long, GiScene.CapturedHeight> CAPTURED_COLUMNS = new HashMap<>();
    private static final String QUALITY_OVERRIDE = System.getProperty("sunsunlantern.giQuality", "");
    private static final boolean TIMING = Boolean.getBoolean("sunsunlantern.giTiming");
    private static final Map<RenderPipeline, Variants> VARIANTS = new IdentityHashMap<>();
    private static final Map<RenderPipeline, Variants> TINT_VARIANTS = new IdentityHashMap<>();
    /** The entity shader with the terrain's receivers in place of the lightmap. */
    public static final Identifier ENTITY = Identifier.fromNamespaceAndPath("sunsunlantern", "core/gi_entity");
    public static final Identifier ENTITY_SOURCE = Identifier.withDefaultNamespace("core/entity");
    private static final Map<RenderPipeline, Optional<Variants>> ENTITY_VARIANTS = new IdentityHashMap<>();
    private static final ShaderDefines ENTITY_DEFINES = ShaderDefines.builder().define("LANTERN_GI_ENTITY").build();
    private static final BindGroupLayout LAYOUT = BindGroupLayout.builder()
        .withUniform("LanternGi", UniformType.UNIFORM_BUFFER)
        .withUniform("LanternRadiance", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LanternRadianceValid", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("WorldBlocks", UniformType.COMBINED_IMAGE_SAMPLER)
        .build();
    /** Whether the beam near the camera is traced toward each frame's own Sun (live_beam.glsl). */
    private static final boolean LIVE_BEAM = !"false".equals(System.getProperty("sunsunlantern.liveBeam"));
    private static GpuTextureView liveBlocks;
    static { DiffuseField.liveBeam = LIVE_BEAM; }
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
    private static GpuBufferSlice farShadows;
    private static final BindGroupLayout FAR_LAYOUT = BindGroupLayout.builder()
        .withUniform("LanternDistantMaterial", UniformType.UNIFORM_BUFFER)
        .withUniform("LanternFarShadow0", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LanternFarShadow1", UniformType.COMBINED_IMAGE_SAMPLER).build();
    private static ClientLevel world;
    private static GiScene scene;
    private static Domain domain;
    private static Sun sun, issuedSun;
    // The Sun issued before issuedSun, and for each running release the Sun its faces showed before it;
    // the last entry is for faces solved for issuedSun and not yet released.
    private static final int PRIOR_SUNS = GiDisplayHistory.SUN_GROUPS + 1;
    /** The share of a frame's time the near solver works for, and the longest it works without handing back. */
    private static final double SLICE_SHARE = Double.parseDouble(System.getProperty("sunsunlantern.giSliceShare", "0.6"));
    private static final long MAX_SLICE_NS = 25_000_000;
    private static long lastFrame, frameNs;
    private static Sun beforeIssuedSun;
    private static final Sun[] priorSuns = new Sun[PRIOR_SUNS];
    private static final float[] releaseTags = new float[GiDisplayHistory.SUN_GROUPS];
    private static long celestialGeneration, issuedCelestial;
    private static Quality quality;
    private static final Map<BlockPos, GiScene.Edit> EDITS = new HashMap<>();
    private static final Set<Long> EDIT_HEIGHTS = new HashSet<>();
    private static boolean chunkLost;
    private static Ticket fullySubmitted, sunPredecessor;
    private static BitSet lastEditMask, lastReopening;
    private static CompletableFuture<Update> pending;
    private static Update submitting;
    private static GiSparseTransfers transfers;
    private static DiffuseField solver;
    private static GiScene solverScene;
    private static Quality solverQuality;
    private static Ticket solverTicket;
    private static ClientLevel solverWorld;
    private static boolean skylitCamera;
    private static boolean bound;
    private static boolean loggedPipeline;
    private static boolean complete, prepared;
    private static CelestialGiKey celestialKey = new CelestialGiKey();
    private static int sourceTime = -1, sourceRain, sourceThunder;
    private static final BlockPos.MutableBlockPos METER_BLOCK = new BlockPos.MutableBlockPos();
    private static final VisibleFaceMeter METER = new VisibleFaceMeter((x, y, z, material) -> {
        METER_BLOCK.set(x, y, z);
        return ShadowVolume.surfaceColor(world.getBlockState(METER_BLOCK), world, METER_BLOCK);
    });
    private static final Matrix4f CLIP_TO_WORLD = new Matrix4f();
    private static final Vector4f RAY = new Vector4f();
    private static long meterCohort;

    private record Update(ClientLevel world, Ticket ticket, DiffuseField field, GiScene snapshot, Quality quality,
                          List<DiffuseField.Band> bands, PublicationPasses passes, long elapsedNs, long rebuilds, int sweeps,
                          long detailRays, long detailCandidates, long detailCertified, int mixedFaces, long coreBytes, long memoryNs) {}

    private record Variants(GiTerrain changing, GiTerrain settled, TerrainDepth depth) {
        Variants(RenderPipeline original, Identifier shader) {
            this(new GiTerrain(original, shader, false), new GiTerrain(original, shader, true),
                shader.equals(ENTITY) ? null : new TerrainDepth(original));
        }
    }

    private GiTerrain(RenderPipeline original, Identifier shader, boolean settled) {
        super(Identifier.fromNamespaceAndPath("sunsunlantern", "gi/" + shader.getPath()
                + (settled ? "/settled/" : "/changing/") + original.getLocation().getNamespace()
                + "/" + original.getLocation().getPath()),
            Map.of(ShaderType.VERTEX, shader, ShaderType.FRAGMENT, shader),
            original.getShaderDefines().withOverrides(settled ? DiffuseShaderDefines.SETTLED : DiffuseShaderDefines.LIGHT)
                .withOverrides(shader.equals(ENTITY) ? ENTITY_DEFINES : ShaderDefines.EMPTY),
            layouts(original, shader), original.getColorTargetStates().toArray(ColorTargetState[]::new),
            original.getDepthStencilState(), original.getPolygonMode(), original.isCull(),
            original.getVertexFormatBindings().toArray(VertexFormat[]::new), original.getPrimitiveTopology(),
            original.pushConstantSize(), original.getSortKey());
    }

    private static ArrayList<BindGroupLayout> layouts(RenderPipeline original, Identifier shader) {
        var layouts = new ArrayList<>(original.getBindGroupLayouts());
        layouts.add(LAYOUT);
        layouts.add(CoarseTerrain.LAYOUT);
        if (!shader.equals(ENTITY)) layouts.add(FAR_LAYOUT);
        return layouts;
    }

    /** Far shadows for a chunk face whose tile has no table yet. Without a terrain provider
     * both windows are empty and the shader reads neither texture. */
    private static void bindFarShadows(RenderPass pass) {
        if (farShadows == null) {
            var device = RenderSystem.getDevice();
            try (var stack = org.lwjgl.system.MemoryStack.stackPush()) {
                var bytes = stack.calloc(32 + FarShadows.UNIFORM_BYTES);
                bytes.position(32);
                if (TerrainProviders.ACTIVE != null) FarShadows.uniforms(bytes);
                bytes.position(0);
                farShadows = device.createCommandEncoder().transientMemory().uploadGpu(bytes,
                    device.getDeviceInfo().limits().minUniformOffsetAlignment(), GpuBuffer.USAGE_UNIFORM);
            }
        }
        pass.setUniform("LanternDistantMaterial", farShadows);
        if (TerrainProviders.ACTIVE != null) FarShadows.bind(pass);
        else {
            var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
            pass.setUniform("LanternFarShadow0", fieldView, nearest);
            pass.setUniform("LanternFarShadow1", fieldView, nearest);
        }
    }

    public static void registerStock(Consumer<RenderPipeline> register) {
        // The saved setting can change after these variants are registered.
        for (var original : List.of(RenderPipelines.SOLID_TERRAIN, RenderPipelines.SOLID_TERRAIN_MULTIDRAW,
            RenderPipelines.CUTOUT_TERRAIN, RenderPipelines.CUTOUT_TERRAIN_MULTIDRAW)) {
            var pair = new Variants(original, STOCK);
            VARIANTS.put(original, pair);
            register.accept(pair.changing());
            register.accept(pair.settled());
        }
    }

    private static FarOptics.DiffuseTier tier() {
        boolean full = switch (QUALITY_OVERRIDE) {
            case "fast" -> false;
            case "full" -> true;
            default -> LanternOptions.fullDiffuseQuality();
        };
        return FarOptics.tier(LanternOptions.giEnabled(), full);
    }

    public static boolean inspecting() {
        return InspectionLayer.current() == InspectionLayer.FOG || active() && InspectionLayer.current() != InspectionLayer.COLOR;
    }

    public static boolean drawHaze() {
        return !active() || skylitCamera && (InspectionLayer.current() == InspectionLayer.COLOR || InspectionLayer.current() == InspectionLayer.FOG);
    }

    public static boolean active() {
        return bound;
    }

    static void blockEdited(ClientLevel level, BlockPos pos, GiScene.Edit edit) {
        CoarseTerrain.blockEdited(level, pos, edit);
        if (level != world) return;
        var height = CAPTURED_COLUMNS.get(GiScene.columnKey(pos.getX() >> 4, pos.getZ() >> 4));
        int sy = pos.getY() >> 4;
        if (height == null || sy < height.min() || !edit.height() && sy > height.max()) return;
        EDITS.merge(pos.immutable(), edit, GiScene.Edit::then);
        if (edit.height()) EDIT_HEIGHTS.add(GiScene.columnKey(pos.getX(), pos.getZ()));
    }

    private record EditMask(BitSet cells, BitSet opening, String fallback) {
        static EditMask uncertain(String cause) { return new EditMask(null, null, cause); }
    }

    private static EditMask classifyEdits(GiScene captured, Domain next, boolean removed, boolean settledSource) {
        var origins = new HashSet<BlockPos>();
        EditLightRegions.Placements placements = null, oldClosures = null;
        for (var entry : EDITS.entrySet()) {
            var pos = entry.getKey();
            var edit = entry.getValue();
            if (edit.removedSource()) origins.add(pos);
            if (!edit.geometry()) continue;
            int x = pos.getX(), y = pos.getY(), z = pos.getZ();
            if (captured.cell(x, y, z) != edit.after()) return EditMask.uncertain("unknown edited cell");
            if (edit.before() == VoxelTransport.AIR && edit.after() != VoxelTransport.AIR) {
                if (placements == null) placements = new EditLightRegions.Placements(captured, next);
                placements.add(x, y, z);
            } else if (edit.before() != VoxelTransport.AIR && edit.after() == VoxelTransport.AIR
                && !(edit.height() && edit.raised()) && scene.cell(x, y, z) == edit.before()) {
                // Only an old source-less component can use early light after a break.
                // A formerly open field follows the regular warm final transition.
                if (oldClosures == null) oldClosures = new EditLightRegions.Placements(scene, next);
                oldClosures.add(x, y, z);
            } else if (edit.height() && edit.raised()) {
                return EditMask.uncertain("height change without transport blocker");
            }
        }
        BitSet cells;
        if (placements == null) {
            cells = new BitSet();
        } else {
            var placed = placements.result();
            if (placed.fallback() != EditLightRegions.Fallback.NONE) return EditMask.uncertain("placement " + placed.fallback());
            cells = placed.cells();
        }
        if (removed) captured.removedSourceOrigins(scene, origins);
        if (!origins.isEmpty() || removed) {
            // A displayed blend can contain light from a previous source position or a geometry
            // in which two now-separated rooms communicated. Only a fully submitted, settled
            // predecessor certifies which components could contain the old source.
            if (origins.isEmpty() || !settledSource) return EditMask.uncertain("unsettled source history");
            for (var pos : origins) {
                var influence = EditLightRegions.sourceInfluence(solverScene, next, pos.getX(), pos.getY(), pos.getZ());
                if (influence.fallback() != EditLightRegions.Fallback.NONE)
                    return EditMask.uncertain("source " + influence.fallback());
                cells.or(influence.cells());
            }
        }
        var prior = oldClosures == null ? null : oldClosures.result();
        var opening = prior != null && prior.fallback() == EditLightRegions.Fallback.NONE ? prior.cells() : null;
        return new EditMask(cells, opening, null);
    }

    /** An added emitter can immediately brighten settled dark cells. Keep existing lit
     * targets until final convergence, including the other side of a room wall. */
    private static BitSet addedSourceRegion(GiScene after, Domain bounds) {
        var region = new BitSet();
        for (var entry : EDITS.entrySet()) {
            var edit = entry.getValue();
            if (edit.oldSource() != null || edit.source() == null) continue;
            var pos = entry.getKey();
            int x = pos.getX(), y = pos.getY(), z = pos.getZ();
            if (after.openSky(x, y, z)) {
                region.set(0, SIZE * SIZE * SIZE);
                break;
            }
            // A bound or unknown here only widens eligibility for new light. No receiver is revoked.
            var connected = EditLightRegions.sourceInfluence(after, bounds, x, y, z);
            region.or(connected.cells());
            if (connected.fallback() != EditLightRegions.Fallback.NONE) break;
        }
        return region;
    }

    static void chunkUnloaded(ClientLevel level, int sx, int sz) {
        CoarseTerrain.chunkChanged(level, sx, sz, true);
        if (level == world && CAPTURED_COLUMNS.containsKey(GiScene.columnKey(sx, sz))) chunkLost = true;
    }

    // Finish depth for both solid and cutout before paying for visibility. The same frame's
    // meshes supply position, texture derivatives and face attributes again on the colour draw.
    private static boolean depthOnly;

    public static void prepareDepth(Runnable draw) {
        if (frame == null || liveBlocks == null || !CoarseTerrain.ready() || depthOnly) return;
        depthOnly = true;
        try {
            draw.run();
        } finally {
            depthOnly = false;
        }
    }

    public static boolean bind(RenderPass pass, RenderPipeline original, Identifier shader) {
        if (frame == null || !CoarseTerrain.ready() || original == null || !DiffuseShaderDefines.sdrTarget(original)) return false;
        var variants = shader.equals(SODIUM_TINT) ? TINT_VARIANTS : VARIANTS;
        var pair = variants.get(original);
        if (pair == null) {
            if (shader.equals(STOCK) || !WaterPipelines.SODIUM_SOURCE.equals(original.getShaders().get(ShaderType.VERTEX))
                || !WaterPipelines.SODIUM_SOURCE.equals(original.getShaders().get(ShaderType.FRAGMENT))) return false;
            pair = new Variants(original, shader);
            variants.put(original, pair);
        }
        if (depthOnly) {
            var depth = BackgroundPipelines.get(pair.depth());
            if (depth == null) return false;
            pass.setPipeline(depth);
            return true;
        }
        // Either look is right for a moment while the other compiles.
        var compiled = history.transitioning() ? BackgroundPipelines.either(pair.changing(), pair.settled())
            : BackgroundPipelines.either(pair.settled(), pair.changing());
        if (compiled == null) return false;
        bound = true;
        if (!loggedPipeline) {
            loggedPipeline = true;
            LanternClient.LOGGER.info("Diffuse terrain ready on {} ({})",
                RenderSystem.getDevice().getDeviceInfo().backendName(), shader.equals(STOCK) ? "stock" : "Sodium");
        }
        pass.setPipeline(compiled);
        var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        pass.setUniform("LanternGi", frame);
        pass.setUniform("LanternRadiance", fieldView, nearest);
        pass.setUniform("LanternRadianceValid", validityView, nearest);
        pass.setUniform("WorldBlocks", liveBlocks == null ? fieldView : liveBlocks, nearest);
        CoarseTerrain.bind(pass);
        bindFarShadows(pass);
        return true;
    }

    /** An entity or block entity drawn into the level takes the light of the receivers around it. The
     * emissive layers keep their own light, and the layers of order-independent transparency their shaders. */
    private static Optional<Variants> entityVariants(RenderPipeline original) {
        var defines = original.getShaderDefines();
        boolean plain = !defines.flags().contains("EMISSIVE")
            && defines.flags().stream().noneMatch(flag -> flag.startsWith("OIT_"))
            && defines.values().keySet().stream().noneMatch(name -> name.startsWith("OIT_"));
        return plain && ENTITY_SOURCE.equals(original.getShaders().get(ShaderType.VERTEX))
            && ENTITY_SOURCE.equals(original.getShaders().get(ShaderType.FRAGMENT))
            && DiffuseShaderDefines.sdrTarget(original) ? Optional.of(new Variants(original, ENTITY)) : Optional.empty();
    }

    public static boolean bindEntity(RenderPass pass, RenderPipeline original) {
        if (frame == null || !CoarseTerrain.ready() || original == null) return false;
        var pair = ENTITY_VARIANTS.computeIfAbsent(original, GiTerrain::entityVariants);
        if (pair.isEmpty()) return false;
        var variants = pair.get();
        // Either look is right for a moment while the other compiles.
        var compiled = history.transitioning() ? BackgroundPipelines.either(variants.changing(), variants.settled())
            : BackgroundPipelines.either(variants.settled(), variants.changing());
        if (compiled == null) return false;
        pass.setPipeline(compiled);
        var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        pass.setUniform("LanternGi", frame);
        pass.setUniform("LanternRadiance", fieldView, nearest);
        pass.setUniform("LanternRadianceValid", validityView, nearest);
        pass.setUniform("WorldBlocks", liveBlocks == null ? fieldView : liveBlocks, nearest);
        CoarseTerrain.bind(pass);
        return true;
    }

    public static void prepare(LevelRenderState state, Matrix4f projection) {
        end();
        var tier = tier();
        var level = Minecraft.getInstance().level;
        var eye = state.cameraRenderState.pos;
        var trace = TRACE == null ? null : TRACE.begin(level, tier, eye.x, eye.y, eye.z);
        if (tier == FarOptics.DiffuseTier.OFF) {
            if (domain != null) discardCache();
            return;
        }
        var volume = ShadowClient.activeVolume();
        if (!ViewCelestial.active() || level == null || level.dimension() != Level.OVERWORLD || volume == null
            || state.cameraRenderState.fogType != FogType.NONE || state.renderWireframeTerrain) {
            if (level != world || volume == null && domain != null) discardCache();
            return;
        }

        var camera = state.cameraRenderState;
        var pos = camera.blockPos;
        skylitCamera = CameraSkylight.at(level, pos) > 0;
        Domain next = domain;
        if (level != world || next == null || pos.getX() < next.x() + 6 || pos.getX() >= next.x() + SIZE - 6
            || pos.getY() < next.y() + 6 || pos.getY() >= next.y() + SIZE - 6
            || pos.getZ() < next.z() + 6 || pos.getZ() >= next.z() + SIZE - 6) {
            next = new Domain((pos.getX() & ~7) - 12, (pos.getY() & ~7) - 10, (pos.getZ() & ~7) - 12, SIZE);
        }
        if (level != world) celestialKey = new CelestialGiKey();
        celestialKey.update(ViewCelestial.state());
        var nextSun = celestialKey.transport();
        Quality nextQuality = tier == FarOptics.DiffuseTier.FULL ? Quality.FULL : Quality.FAST;
        var held = ShadowClient.heldLights().snapshot(Minecraft.getInstance().player, state.worldPartialTicks);
        var nextScene = GiScene.capture(volume, level, pos, (next.x() >> 4) - 2, (next.y() >> 4) - 1, (next.z() >> 4) - 2,
            level == world ? scene : null, held);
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
            history = new GiDisplayHistory(SIZE);
            staging = MemoryUtil.memAlloc(ROW_WIDTH * 8);
            mask = MemoryUtil.memAlloc(SIZE * SIZE * SIZE);
        }
        long now = System.nanoTime();
        frameNs = lastFrame == 0 ? 0 : now - lastFrame;
        lastFrame = now;
        history.frame(now);
        var lightingKey = CoarseTerrain.admit(level, volume, camera.blockPos, nextQuality, nextSun,
            celestialKey.timeBin(), celestialKey.rainBin(), celestialKey.thunderBin(), history.displayClock());
        if (CoarseTerrain.unavailable()) return;
        nextSun = lightingKey.sun();
        if (trace != null) {
            trace.displayClock = history.shaderClock();
            trace.displayPhase = history.shaderPhase();
        }
        boolean reset = world != level || domain == null || nextQuality != quality;
        boolean recenter = !next.equals(domain);
        history.domain(next, reset);
        boolean changedScene = !nextScene.sameCapture(scene);
        boolean changedSun = !nextSun.equals(sun);
        var emitterChange = nextScene == scene ? GiScene.SourceChange.NONE : nextScene.sourceChangeSince(scene);
        boolean changedEmitters = emitterChange != GiScene.SourceChange.NONE;
        boolean removedEmitter = emitterChange == GiScene.SourceChange.REMOVED;
        boolean unlocated = chunkLost || changedScene && nextScene.unexplainedGeometry(scene, EDITS, EDIT_HEIGHTS);
        boolean edited = !EDITS.isEmpty() && EDITS.values().stream().anyMatch(GiScene.Edit::geometry);
        boolean reportedRemoval = !EDITS.isEmpty() && EDITS.values().stream().anyMatch(GiScene.Edit::removedSource);
        boolean removal = removedEmitter || reportedRemoval;
        boolean visibilityChanged = unlocated || edited;
        if (trace != null) {
            trace.domain = next;
            trace.geometryChange = visibilityChanged;
            trace.recentered = recenter;
            trace.sunChange = changedSun;
            trace.emitterChange = emitterChange.name();
        }
        int before = PUBLICATION.coverage();
        // Check the original ticket while it still addresses its previous domain.
        // The source flood uses that geometry and intersects the receivers with the new domain.
        boolean settledSource = removal && fullySubmitted != null && PUBLICATION.fresh(fullySubmitted, now)
            && !history.ordinaryTransition() && solverScene != null && solverScene.sameCapture(scene)
            && solverScene.heldLights().equals(scene.heldLights());
        boolean sunOnly = changedSun && !reset && !recenter && !changedScene && !changedEmitters
            && !visibilityChanged && !removal && sourceRain == lightingKey.rain() && sourceThunder == lightingKey.thunder();
        if (changedSun || reset || recenter || changedScene || changedEmitters || visibilityChanged || removal) {
            boolean pure = sunOnly && GiDisplayHistory.singleSunStep(sourceTime, lightingKey.time(), true);
            sunPredecessor = pure && PUBLICATION.soleSourceChange(solverTicket) ? solverTicket : null;
        }
        if (recenter) {
            revokeMeter();
            PUBLICATION.domain(next);
            // Every retained receiver is less than one domain width from the old
            // capture origin. Keep all columns which any such capture could have used.
            int sx = next.x() >> 4, sz = next.z() >> 4;
            CAPTURED_COLUMNS.keySet().removeIf(key -> Math.abs((int) (key >> 32) - sx) > 6 || Math.abs(key.intValue() - sz) > 6);
        }
        EditMask editMask = null;
        if (!reset) {
            if (unlocated) editMask = EditMask.uncertain(chunkLost ? "chunk unloaded" : "unlocated capture change");
            else if (edited || removal) editMask = classifyEdits(nextScene, next, removedEmitter, settledSource);
        }
        if (reset || editMask != null && editMask.fallback() != null) {
            // An edit whose reach cannot be bounded hands every receiver to the far
            // table, which holds the same light more coarsely until this field has
            // solved again. Drawing them black instead blanked the ground around the
            // camera for seconds whenever a lamp 40 blocks away went out.
            PUBLICATION.invalidate(false);
            revokeMeter();
            CAPTURED_COLUMNS.clear();
            fullySubmitted = null;
            lastEditMask = lastReopening = null;
        } else if (editMask != null) {
            lastEditMask = editMask.cells();
            lastReopening = editMask.opening();
            if (removal) PUBLICATION.sourceRemoved(now, next, lastEditMask);
            else PUBLICATION.geometryEdited(next, lastEditMask);
            revokeMeter();
        }
        if ((TIMING || trace != null) && editMask != null) {
            LanternClient.LOGGER.info("GI edit ns={} blocks={} removal={} revoked={} fallback={}", now,
                EDITS.size(), removal, editMask.cells() == null ? SIZE * SIZE * SIZE : editMask.cells().cardinality(),
                editMask.fallback() == null ? "none" : editMask.fallback());
        }
        if (changedScene) PUBLICATION.captureChanged(scene != null && nextScene.unread() < scene.unread());
        if (emitterChange == GiScene.SourceChange.ADDED) {
            PUBLICATION.sourceAdded(now);
            if (!reset && !unlocated && !edited && !EDITS.isEmpty()) {
                var addedRegion = addedSourceRegion(nextScene, next);
                if (!addedRegion.isEmpty()) {
                    lastEditMask = new BitSet();
                    lastReopening = addedRegion;
                    PUBLICATION.geometryEdited(next, lastEditMask);
                }
            }
            revokeMeter();
        } else if (sunOnly && liveBlocks != null && ViewCelestial.active()) {
            // The live beam moves every draw and the stored sky and bounce use this frame's
            // strengths. On a slow solve, expiring these faces exposed a different field
            // in rectangles across an otherwise stationary wall.
            PUBLICATION.compatibleSourceChanged();
        } else if (changedSun || changedEmitters && (!removal || editMask == null || editMask.fallback() != null)) {
            PUBLICATION.sourceChanged(now);
        }
        PUBLICATION.expire(now, history);
        if (TIMING && (reset || visibilityChanged || recenter || changedSun || changedScene)) {
            LanternClient.LOGGER.info("GI transition ns={} reset={} recenter={} geometry={} sun={} capture={} emitter={} removedEmitter={} before={} retained={}",
                now, reset, recenter, visibilityChanged, changedSun, changedScene, changedEmitters, removedEmitter,
                before, PUBLICATION.coverage());
            LanternClient.LOGGER.info("GI capture ns={} {}", now, nextScene.describeChange(scene));
        }
        world = level;
        domain = next;
        sun = nextSun; celestialGeneration = lightingKey.generation();
        if (changedSun || reset) {
            sourceTime = lightingKey.time();
            sourceRain = lightingKey.rain();
            sourceThunder = lightingKey.thunder();
        }
        quality = nextQuality;
        scene = nextScene;
        chunkLost = false;
        EDITS.clear();
        EDIT_HEIGHTS.clear();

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

        if (submitting != null || pending != null && pending.isDone()) {
            try {
                boolean received = submitting == null;
                if (received) {
                    submitting = pending.join();
                    pending = null;
                    transfers = new GiSparseTransfers(submitting.ticket, submitting.bands);
                    if (trace != null) {
                        trace.workerNs = submitting.elapsedNs;
                        trace.workerSweeps = submitting.sweeps;
                        trace.detailRays = submitting.detailRays;
                        trace.detailCandidates = submitting.detailCandidates;
                        trace.detailCertified = submitting.detailCertified;
                        trace.mixedFaces = submitting.mixedFaces;
                        trace.coreBytes = submitting.coreBytes;
                        trace.memoryNs = submitting.memoryNs;
                    }
                    if (submitting.world == world) {
                        solver = submitting.field;
                        solverScene = submitting.snapshot;
                        solverQuality = submitting.quality;
                        solverTicket = submitting.ticket;
                        solverWorld = submitting.world;
                    }
                }
                var update = submitting;
                if (PUBLICATION.accepts(update.ticket)) {
                    long uploadStart = System.nanoTime();
                    var sent = transfers.drain(PUBLICATION, now, history, (band, offset, x, y, width) -> {
                        int texels = width * TEXELS_PER_CELL;
                        staging.clear();
                        var packed = staging.asShortBuffer();
                        history.pack(band, offset, y * SIZE + x, width, PUBLICATION, packed);
                        packed.flip();
                        staging.limit(texels * 8);
                        TextureUpload.write(encoder, field, staging, x * TEXELS_PER_CELL, y, texels, 1);
                        if (trace != null) {
                            trace.radianceBytes += texels * 8;
                            trace.radianceWrites++;
                            TRACE.radiance(packed, x, y, width);
                        }
                    }, band -> METER.accept(meterCohort, band, SIZE, quality.finalSweep()));
                    if (sent.cells() > 0 && update.passes == PublicationPasses.COLD)
                        CoarseTerrain.coldAvailable(issuedCelestial, update.ticket, history.displayClock());
                    if (transfers.complete() && update.sweeps > 0 && update.snapshot.sameCapture(scene)) {
                        PUBLICATION.finishPrimary(update.ticket, now);
                    }
                    complete = transfers.complete() && solver.complete();
                    if (complete && PUBLICATION.fresh(update.ticket, now)) {
                        if (update.passes == PublicationPasses.COLD)
                            CoarseTerrain.coldAvailable(issuedCelestial, update.ticket, history.displayClock());
                        if (update.snapshot.sameCapture(scene)) PUBLICATION.finishFinal(update.ticket, now);
                        history.finish(update.ticket);
                        if (history.release() != null && history.release().ticket() == update.ticket)
                            CoarseTerrain.released(issuedCelestial, history.release());
                        fullySubmitted = update.ticket;
                    }
                    if (trace != null) {
                        trace.bands = sent.rows();
                        trace.sweep = sent.lastSweep();
                        trace.cells = sent.cells();
                        trace.uploadNs = System.nanoTime() - uploadStart;
                    }
                    if (complete) METER.complete(meterCohort);
                    if (TIMING) {
                        LanternClient.LOGGER.info("GI publish ns={} first={} covered={} cells={} uploadNs={} visibility={} source={}",
                            System.nanoTime(), sent.indirectRows(), PUBLICATION.coverage(), sent.cells(), System.nanoTime() - uploadStart,
                            update.ticket.visibility(), update.ticket.source());
                        if (received) LanternClient.LOGGER.info("GI worker epoch={} sweep={} ns={} rows={} rebuilds={} complete={}",
                            update.ticket.visibility(), update.sweeps, update.elapsedNs, update.bands.size(), update.rebuilds, complete);
                    }
                } else if (TIMING) {
                    LanternClient.LOGGER.info("GI discarded ns={} visibility={} source={}",
                        now, update.ticket.visibility(), update.ticket.source());
                }
                if (!PUBLICATION.accepts(update.ticket) || transfers.complete()) {
                    submitting = null;
                    transfers = null;
                }
            } catch (RuntimeException failure) {
                pending = null;
                submitting = null;
                transfers = null;
                LanternClient.LOGGER.error("Diffuse terrain calculation or publication failed", failure);
                PUBLICATION.invalidate(false);
                revokeMeter();
                solver = null;
                solverScene = null;
                solverTicket = null;
            }
        }
        if (meter) {
            if (PUBLICATION.fresh(solverTicket, now)) METER.meter(meterCohort, ViewCelestial.meter());
            if (TIMING) LanternClient.LOGGER.info("GI meter cohort={} complete={} samples={} ns={}",
                meterCohort, complete, ViewCelestial.meter().acceptedSamples(), System.nanoTime() - meterStart);
        }
        if (submitting != null && trace != null) {
            trace.visibility = submitting.ticket.visibility();
            trace.source = submitting.ticket.source();
        }
        if (pending == null && submitting == null) {
            var ticket = PUBLICATION.solve(complete);
            if (trace != null) {
                trace.visibility = ticket.visibility();
                trace.source = ticket.source();
            }
            if (!complete || ticket != solverTicket) {
                schedule(level, ticket, scene, sun, quality, camera.blockPos, (face, layers) -> {
                    // Rare exhaustion of all four keys: retire actual resident words before reuse.
                    int slot = face / 6;
                    int x = slot % SIZE * TEXELS_PER_CELL + face % 6 * GiDisplayHistory.LAYERS + 2;
                    staging.clear();
                    staging.asShortBuffer().put(layers);
                    staging.limit(16);
                    TextureUpload.write(encoder, field, staging, x, slot / SIZE, 2, 1);
                    if (trace != null) {
                        trace.radianceBytes += 16;
                        trace.radianceWrites++;
                        TRACE.detailPatch(face, layers);
                    }
                });
            }
        }
        mask.clear();
        if (PUBLICATION.writeMask(mask, history)) {
            TextureUpload.write(encoder, validity, mask, 0, 0, SIZE, SIZE * SIZE);
            if (trace != null) {
                trace.maskBytes = SIZE * SIZE * SIZE;
                TRACE.mask(mask);
            }
        }

        if (trace != null) {
            trace.collar = history.collarFrame();
            trace.complete = complete;
            trace.changing = history.transitioning();
            trace.sunReuses = history.sunKeyReuses();
            trace.clearedSunFaces = history.clearedSunFaces();
            trace.clearedSunWords = history.clearedSunWords();
            trace.historyDetailBytes = history.detailBufferBytes();
            for (int key = 0; key < SunDetail.KEYS; key++) {
                trace.detailSuns[key] = history.detailSun(key);
                trace.detailRegions[key] = history.detailRegion(key);
            }
            for (int g = 0; g < GiDisplayHistory.SUN_GROUPS; g++) {
                trace.tags[g] = history.sunTag(g);
                trace.weights[g] = history.sunWeight(g);
            }
        }
        CoarseTerrain.prepare(level, camera.pos, issuedSun, quality, history.displayClock());
        prepared = CoarseTerrain.ready();
    }

    public static boolean metering() { return prepared && InspectionLayer.current() == InspectionLayer.COLOR; }

    public static void begin(LevelRenderState state) {
        if (!prepared) return;
        var camera = state.cameraRenderState;
        var device = RenderSystem.getDevice();
        var encoder = device.createCommandEncoder();
        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.malloc(160 + CelestialUniforms.PRIMARY_BYTES + SunDetail.UNIFORM_BYTES + 2 * 16 * PRIOR_SUNS);
            // The solved light is kept for sources of strength one: the frame's own Sun gives the strength.
            Sun now = ViewCelestial.active() ? ViewCelestial.state().transport() : issuedSun;
            bytes.putFloat((float) (camera.pos.x - domain.x())).putFloat((float) (camera.pos.y - domain.y()))
                .putFloat((float) (camera.pos.z - domain.z())).putFloat(history.shaderPhase());
            int atlasOrigin = (domain.x() & 31) | (domain.y() & 31) << 5 | (domain.z() & 31) << 10;
            bytes.putInt(SIZE).putInt(InspectionLayer.current().ordinal()).putInt(atlasOrigin).putInt(skylitCamera ? 1 : 0);
            var shown = CoarseTerrain.displayedSource();
            CelestialUniforms.primary(bytes, shown.sun(), now, ViewCelestial.gain());
            for (int g = 0; g < GiDisplayHistory.SUN_GROUPS; g++) {
                // A release that has just begun fades from the Sun shown before the one it brings in.
                if (history.sunTag(g) != releaseTags[g]) { releaseTags[g] = history.sunTag(g); priorSuns[g] = beforeIssuedSun; }
                bytes.putFloat(history.sunTag(g));
            }
            priorSuns[PRIOR_SUNS - 1] = beforeIssuedSun;
            for (int g = 0; g < GiDisplayHistory.SUN_GROUPS; g++) bytes.putFloat(history.sunWeight(g));
            for (int g = 0; g < PRIOR_SUNS; g++) CelestialUniforms.beamStrength(bytes, priorSuns[g] == null ? issuedSun : priorSuns[g]);
            for (int g = 0; g < PRIOR_SUNS; g++) CelestialUniforms.skyStrength(bytes, priorSuns[g] == null ? issuedSun : priorSuns[g]);
            for (int key = 0; key < SunDetail.KEYS; key++) {
                CelestialUniforms.detailSun(bytes, history.detailSun(key), now, history.detailRegion(key), domain);
            }
            var collar = history.collarFrame();
            var beforeDomain = collar.before();
            var afterDomain = collar.after();
            bytes.putFloat(beforeDomain.x() - domain.x()).putFloat(beforeDomain.y() - domain.y())
                .putFloat(beforeDomain.z() - domain.z()).putFloat(0);
            bytes.putFloat(afterDomain.x() - domain.x()).putFloat(afterDomain.y() - domain.y())
                .putFloat(afterDomain.z() - domain.z()).putFloat(collar.progress());
            // The blocks the live beam is traced through are the solver's own, as they stand in this frame.
            var origin = LIVE_BEAM && ViewCelestial.active() ? ShadowClient.volumeOrigin() : null;
            liveBlocks = origin == null ? null : ShadowRenderer.prepareWorldBlocks(encoder);
            if (liveBlocks == null) {
                for (int i = 0; i < 16; i++) bytes.putInt(0);
            } else {
                var live = ViewCelestial.state();
                bytes.putFloat((float) (camera.pos.x - (origin.x() << 4))).putFloat((float) (camera.pos.y - (origin.y() << 4)))
                    .putFloat((float) (camera.pos.z - (origin.z() << 4))).putFloat(1);
                ShadowRenderer.writeAtlasOffset(bytes, origin);
                bytes.putInt(origin.x() << 4).putInt(origin.y() << 4).putInt(origin.z() << 4).putInt(0);
                bytes.putFloat((float) live.primaryX()).putFloat((float) live.primaryY())
                    .putFloat((float) live.primaryZ()).putFloat(shown.generation() == issuedCelestial ? 0 : 1);
            }
            bytes.flip();
            frame = encoder.transientMemory().uploadGpu(bytes, device.getDeviceInfo().limits().minUniformOffsetAlignment(),
                GpuBuffer.USAGE_UNIFORM);
        }
    }

    private static void schedule(ClientLevel level, Ticket ticket, GiScene captured, Sun lighting, Quality preset,
                                 BlockPos camera, BiConsumer<Integer, short[]> retireDetail) {
        var previous = solverWorld == level && preset == solverQuality ? solver : null;
        var priorScene = solverScene;
        var priorTicket = solverTicket;
        BitSet evidenceRows = null, early = null;
        if (priorTicket != ticket) {
            if (issuedSun != null && !issuedSun.equals(lighting)) beforeIssuedSun = issuedSun;
            issuedSun = lighting; issuedCelestial = celestialGeneration;
            workerPasses = PUBLICATION.needsEarlyLight() ? PublicationPasses.COLD : PublicationPasses.WARM;
            if (workerPasses == PublicationPasses.WARM && ticket.selective() && priorTicket != null
                && priorTicket == fullySubmitted && priorTicket.source() == ticket.source()
                && priorTicket.visibility() + 1 == ticket.visibility() && priorTicket.domain().equals(ticket.domain())) {
                evidenceRows = METER.selectedRows();
            }
            if (workerPasses == PublicationPasses.WARM && ticket.selective() && lastReopening != null
                && !lastReopening.isEmpty()) {
                early = PUBLICATION.beginReopening(ticket, lastReopening, preset.finalSweep(), history);
                if (!early.isEmpty()) {
                    workerPasses = PublicationPasses.REOPEN;
                    if (TIMING || TRACE != null) LanternClient.LOGGER.info("GI reopening visibility={} earlyCells={}",
                        ticket.visibility(), early.cardinality());
                }
            }
            boolean solar = workerPasses == PublicationPasses.WARM && priorTicket != null
                && priorTicket == sunPredecessor && priorTicket == fullySubmitted && !ticket.selective()
                && priorTicket.visibility() == ticket.visibility() && priorTicket.source() + 1 == ticket.source()
                && priorTicket.domain().equals(ticket.domain());
            var detailRegion = new SunDetail.Region(camera.getX(), camera.getY(), camera.getZ(), preset == Quality.FAST ? 8 : 12);
            workerDetailKey = history.sunKey(lighting, detailRegion, PUBLICATION, retireDetail);
            history.issue(lighting);
            history.begin(ticket, workerPasses != PublicationPasses.COLD, solar);
            complete = false;
            revokeMeter();
            captured.rememberColumns(CAPTURED_COLUMNS);
            // Sections arrive over several frames after a teleport. This solve reads the Sun as
            // blocked wherever its ray enters one that is still missing; those cells wait.
            var unread = captured.unreadSun(ticket.domain(), lighting);
            PUBLICATION.withhold(ticket, unread);
            if (TIMING) LanternClient.LOGGER.info("GI solve ns={} visibility={} source={} withheld={}",
                System.nanoTime(), ticket.visibility(), ticket.source(), unread.cardinality());
        }
        var passes = workerPasses;
        // The worker has its own thread: it works through most of the time to the next frame, which
        // takes what is finished. With a fixed half millisecond a frame an edit's solve of a tenth
        // of a second took two hundred frames, three seconds at sixty frames a second.
        long slice = Math.max(passes.sliceBudgetNs(preset), Math.min(MAX_SLICE_NS, (long) (SLICE_SHARE * frameNs)));
        var editEvidence = evidenceRows;
        // Capture the mask for this immutable ticket; a subsequent edit assigns a different BitSet.
        var editRefresh = lastEditMask;
        var earlyCells = early;
        int detailKey = workerDetailKey, detailX = camera.getX(), detailY = camera.getY(), detailZ = camera.getZ();
        pending = CompletableFuture.supplyAsync(() -> {
            long start = System.nanoTime();
            var task = previous;
            GiScene prepared = priorScene;
            if (priorTicket != ticket || task == null) {
                prepared = captured.prepare(previous == null ? null : priorScene);
                if (task == null) {
                    task = new DiffuseField(prepared, ticket.domain(), lighting, preset);
                } else {
                    task.recenter(prepared, ticket.domain(), lighting, captured.dirtySince(priorScene));
                    if (editEvidence != null) task.restrictEditOutput(editRefresh, editEvidence);
                }
                task.sunDetail(detailX, detailY, detailZ, detailKey);
                if (passes == PublicationPasses.REOPEN) task.enableReopening(earlyCells);
            }
            long rebuilds = task.visibilityRebuilds();
            var bands = task.advanceSparse(Math.max(0, slice - (System.nanoTime() - start)), passes);
            long elapsed = System.nanoTime() - start;
            long memoryStart = System.nanoTime();
            long coreBytes = TRACE != null && task.complete() ? task.bufferBytes() : -1;
            long memoryNs = coreBytes < 0 ? 0 : System.nanoTime() - memoryStart;
            return new Update(level, ticket, task, prepared, preset, bands, passes, elapsed,
                task.visibilityRebuilds() - rebuilds, task.completedSweeps(), task.sunDetailRays(),
                task.sunDetailCandidates(), task.sunDetailCertified(), task.mixedSunFaces(), coreBytes, memoryNs);
        }, WORKER);
    }

    public static void end() {
        CoarseTerrain.end();
        if (TRACE != null) TRACE.end(bound);
        frame = null;
        farShadows = null;
        bound = false;
        prepared = false;
    }

    private static void revokeMeter() {
        METER.revoke(++meterCohort);
    }

    private static void discardCache() {
        CoarseTerrain.clear();
        submitting = null;
        transfers = null;
        if (pending != null) {
            pending.cancel(false);
            pending = null;
        }
        world = null;
        domain = null;
        scene = null;
        sun = issuedSun = beforeIssuedSun = null; celestialGeneration = issuedCelestial = 0;
        java.util.Arrays.fill(priorSuns, null); java.util.Arrays.fill(releaseTags, 0);
        chunkLost = false;
        EDITS.clear();
        EDIT_HEIGHTS.clear();
        fullySubmitted = null;
        complete = false;
        solver = null;
        solverScene = null;
        solverTicket = null;
        solverWorld = null;
        GiScene.clearCapture();
        CAPTURED_COLUMNS.clear();
        PUBLICATION.invalidate(false);
        revokeMeter();
    }

    static void close() {
        end();
        CoarseTerrain.close();
        if (TRACE != null) TRACE.close();
        revokeMeter();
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
