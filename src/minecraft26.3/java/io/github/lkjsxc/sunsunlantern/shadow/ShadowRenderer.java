package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import java.util.Arrays;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.TextureUpload;
import io.github.lkjsxc.sunsunlantern.atmosphere.AtmosphereRenderer;
import io.github.lkjsxc.sunsunlantern.atmosphere.ViewCelestial;
import io.github.lkjsxc.sunsunlantern.rain.RainCover;
import io.github.lkjsxc.sunsunlantern.settings.LanternOptions;
import io.github.lkjsxc.sunsunlantern.settings.TorchLightMode;
import io.github.lkjsxc.sunsunlantern.settings.WaterMode;
import io.github.lkjsxc.sunsunlantern.water.UnderwaterRenderer;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.material.FogType;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryStack;

public final class ShadowRenderer {
    private enum TorchPass {
        OFF(TorchLightMode.OFF, false),
        FAST(TorchLightMode.FAST, false),
        FULL(TorchLightMode.FULL, false),
        HELD_FAST(TorchLightMode.FAST, true),
        HELD_FULL(TorchLightMode.FULL, true);

        final TorchLightMode mode;
        final boolean held;

        TorchPass(TorchLightMode mode, boolean held) {
            this.mode = mode;
            this.held = held;
        }
    }

    private static final RenderPipeline[][][] PIPELINES = new RenderPipeline[3][2][TorchPass.values().length];
    private static final RenderPipeline[][] UNDERWATER = new RenderPipeline[2][TorchPass.values().length];

    static {
        for (int wet = 0; wet < 3; wet++) {
            for (int haze = 0; haze < 2; haze++) {
                for (var torch : TorchPass.values()) {
                    String name = switch (wet) {
                        case 1 -> "wet_ground";
                        case 2 -> "wet_ground_reflections";
                        default -> "sun_shadow";
                    };
                    if (haze != 0) name += "_haze";
                    if (torch.mode != TorchLightMode.OFF) name += "_torch_" + torch.mode.key();
                    if (torch.held) name += "_held";
                    PIPELINES[wet][haze][torch.ordinal()] = pipeline(name, haze != 0, wet != 0, wet == 2, torch, WaterMode.OFF);
                }
            }
        }
        for (var torch : TorchPass.values()) {
            if (torch.mode == TorchLightMode.FULL) {
                continue;
            }
            String suffix = "_" + torch.name().toLowerCase(Locale.ROOT);
            UNDERWATER[0][torch.ordinal()] = pipeline("underwater_fast" + suffix, false, false, false, torch, WaterMode.FAST);
            UNDERWATER[1][torch.ordinal()] = pipeline("underwater_full" + suffix, false, false, false, torch, WaterMode.FULL);
        }
    }

    public static void register(Consumer<RenderPipeline> register) {
        for (var wet : PIPELINES) {
            for (var haze : wet) {
                for (var pipeline : haze) {
                    register.accept(pipeline);
                }
            }
        }
        for (var tier : UNDERWATER) {
            for (var pipeline : tier) {
                if (pipeline != null) {
                    register.accept(pipeline);
                }
            }
        }
        register.accept(TorchRenderer.HALO);
    }

    private static final int FRAME_BYTES = 160;
    private static final int WET_FRAME_BYTES = FRAME_BYTES + 32;
    private static GpuTexture sceneColor;
    private static GpuTextureView sceneColorView;
    private static GpuTexture atlas;
    private static GpuTextureView atlasView;
    // Below the occupancy tiles and the column masks: a tile of shape numbers for each section, then the
    // shapes' boxes. live_beam.glsl reads both at these rows.
    private static final int SHAPE_TILES_Y = ShadowVolume.ATLAS_HEIGHT + 16 * ShadowVolume.SLOT_COUNT / ShadowVolume.MASK_COLUMNS;
    private static final int SHAPE_TABLE_Y = SHAPE_TILES_Y + ShadowVolume.ATLAS_HEIGHT;
    private static final int SHAPE_TEXELS = 32;
    private static final int SHAPES_PER_ROW = ShadowVolume.TILE_SIZE * ShadowVolume.ATLAS_COLUMNS / SHAPE_TEXELS;
    private static final boolean[] shapeTiles = new boolean[ShadowVolume.SLOT_COUNT];
    private static int shapesWritten;
    private static final BounceAtlas BOUNCE = new BounceAtlas();
    private static boolean loggedWet;
    private static boolean loggedTorch;
    private static boolean loggedHeldTorch;
    private static boolean loggedUnderwater;

    private ShadowRenderer() {}

    private static RenderPipeline pipeline(String name, boolean haze, boolean wet, boolean reflections,
        TorchPass torch, WaterMode underwater) {
        var shader = Identifier.fromNamespaceAndPath("sunsunlantern", "core/sun_shadow");
        var scene = BindGroupLayout.builder()
            .withUniform("Projection", UniformType.UNIFORM_BUFFER)
            .withUniform("ShadowFrame", UniformType.UNIFORM_BUFFER)
            .withUniform("SceneColor", UniformType.COMBINED_IMAGE_SAMPLER)
            .withUniform("SceneDepth", UniformType.COMBINED_IMAGE_SAMPLER)
            .withUniform("WorldBlocks", UniformType.COMBINED_IMAGE_SAMPLER);
        if (underwater == WaterMode.OFF) {
            scene.withUniform("BounceColorField", UniformType.COMBINED_IMAGE_SAMPLER);
        }
        var builder = RenderPipeline.builder()
            .withLocation(Identifier.fromNamespaceAndPath("sunsunlantern", "pipeline/" + name))
            .withVertexShader(shader)
            .withFragmentShader(shader)
            .withBindGroupLayout(scene.build())
            .withColorTargetState(new ColorTargetState(Optional.empty(),
                GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_COLOR))
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .withCull(false);
        if (haze || wet) {
            builder.withBindGroupLayout(AtmosphereRenderer.FRAME_LAYOUT);
        }
        if (haze) {
            builder.withShaderDefine("LANTERN_HAZE");
        }
        if (wet) {
            builder.withShaderDefine("LANTERN_WET")
                .withBindGroupLayout(BindGroupLayout.builder()
                    .withUniform("LanternRainCover", UniformType.COMBINED_IMAGE_SAMPLER)
                    .build());
        }
        if (torch.mode != TorchLightMode.OFF) {
            builder.withShaderDefine("LANTERN_TORCH").withBindGroupLayout(
                torch.held ? HeldTorchLights.TERRAIN_LAYOUT : TorchRenderer.TERRAIN_LAYOUT);
        }
        if (torch.held) {
            builder.withShaderDefine("LANTERN_HELD_LIGHT");
        }
        if (torch.mode == TorchLightMode.FULL) {
            builder.withShaderDefine("LANTERN_TORCH_FULL");
        }
        if (reflections) {
            builder.withShaderDefine("LANTERN_PUDDLE_REFLECTIONS");
        }
        if (underwater != WaterMode.OFF) {
            builder.withShaderDefine("LANTERN_UNDERWATER")
                .withBindGroupLayout(BindGroupLayout.builder()
                    .withUniform("LanternUnderwater", UniformType.UNIFORM_BUFFER)
                    .build());
            if (underwater == WaterMode.FULL) {
                builder.withShaderDefine("LANTERN_UNDERWATER_FULL");
            }
        }
        return builder.build();
    }

    public static boolean supportsUnderwater(WaterMode mode) {
        var volume = ShadowClient.activeVolume();
        return volume != null && RenderSystem.getCompiledPipelineNullable(
            UNDERWATER[mode == WaterMode.FULL ? 1 : 0][torchPass(volume, true).ordinal()]) != null;
    }

    public static boolean shouldDraw(LevelRenderState state) {
        var volume = ShadowClient.activeVolume();
        return volume != null && !GiTerrain.inspecting() && state.cameraRenderState.fogType == FogType.NONE
            && !state.renderWireframeTerrain
            && (torchPass(volume, false) != TorchPass.OFF || wetness(state) > 0.0f
                || (strength(state) > 0.0f || bounceStrength(state) > 0.0f)
                    && RenderSystem.getCompiledPipelineNullable(PIPELINES[0][0][0]) != null);
    }

    public static boolean draw(LevelRenderState state, RenderTarget target) {
        var volume = ShadowClient.activeVolume();
        var origin = volume.origin();
        var camera = state.cameraRenderState;
        var device = RenderSystem.getDevice();
        var encoder = device.createCommandEncoder();
        boolean underwater = UnderwaterRenderer.active();
        float wetness = underwater ? 0.0f : wetness(state);
        boolean wet = wetness > 0.0f;
        var torchPass = torchPass(volume, underwater);
        int torch = torchPass.ordinal();
        boolean reflections = wet && LanternOptions.water() == WaterMode.FULL
            && RenderSystem.getCompiledPipelineNullable(PIPELINES[2][0][torch]) != null;
        int wetVariant = reflections ? 2 : wet ? 1 : 0;
        var terrainPipeline = underwater
            ? UNDERWATER[UnderwaterRenderer.mode() == WaterMode.FULL ? 1 : 0][torch] : PIPELINES[wetVariant][0][torch];
        var hazePipeline = PIPELINES[wetVariant][1][torch];
        var atmosphere = AtmosphereRenderer.active() && GiTerrain.drawHaze()
            ? RenderSystem.getCompiledPipelineNullable(hazePipeline) : null;
        var client = Minecraft.getInstance();
        var level = client.level;
        if (wet) {
            RainCover.SHARED.prepare(encoder, level, camera.blockPos);
            if (!loggedWet) {
                loggedWet = true;
                LanternClient.LOGGER.info("Wet ground pass ready on {}", device.getDeviceInfo().backendName());
            }
        }
        prepareWorldBlocks(encoder, volume);
        float bounce = underwater ? 0.0f : bounceStrength(state);
        var color = bounce > 0.0f ? LanternClient.bounceColor() : null;
        var colorView = underwater ? null : BOUNCE.prepare(encoder, color);
        var grid = torch == 0 ? null : TorchRenderer.prepare(encoder, volume);
        if (grid != null && !loggedTorch) {
            loggedTorch = true;
            LanternClient.LOGGER.info("Torch light pass ready on {}", device.getDeviceInfo().backendName());
        }
        var heldLights = torchPass.held
            ? ShadowClient.heldLights().upload(encoder, origin, client.player, state.worldPartialTicks) : null;
        if (heldLights != null && !loggedHeldTorch) {
            loggedHeldTorch = true;
            LanternClient.LOGGER.info("Held torch light pass ready on {}", device.getDeviceInfo().backendName());
        }
        copySceneColor(encoder, target);

        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.malloc((wet ? WET_FRAME_BYTES : FRAME_BYTES) + (grid == null ? 0 : TorchRenderer.FRAME_BYTES));
            camera.viewRotationMatrix.get(bytes);
            bytes.position(64);
            bytes.putFloat((float) (camera.pos.x - (origin.x() << 4)))
                .putFloat((float) (camera.pos.y - (origin.y() << 4)))
                .putFloat((float) (camera.pos.z - (origin.z() << 4))).putFloat(bounce);
            writeAtlasOffset(bytes, origin);
            bytes.putInt(origin.x() << 4).putInt(origin.y() << 4).putInt(origin.z() << 4).putInt(0);
            boolean shared = !underwater && ViewCelestial.bridged();
            var celestial = shared ? ViewCelestial.state() : null;
            float angle = shared ? 0 : state.skyRenderState.sunAngle;
            bytes.putFloat(shared ? (float) celestial.primaryX() : -Mth.sin(angle))
                .putFloat(shared ? (float) celestial.primaryY() : Mth.cos(angle))
                .putFloat(shared ? (float) celestial.primaryZ() : 0)
                .putFloat(underwater ? 0.0f : strength(state));
            var colorOrigin = color == null ? BlockPos.ZERO : color.origin();
            bytes.putInt(colorOrigin.getX()).putInt(colorOrigin.getY()).putInt(colorOrigin.getZ()).putInt(0);
            bytes.putFloat(shared ? celestial.primaryRed() : 0).putFloat(shared ? celestial.primaryGreen() : 0)
                .putFloat(shared ? celestial.primaryBlue() : 0).putFloat(shared ? 1 : 0);
            if (torch != 0) {
                float tick = (level.getGameTime() & 1023) + (level.tickRateManager().runsNormally() ? state.worldPartialTicks : 0);
                float daylight = level.dimension() == Level.OVERWORLD
                    ? (shared ? celestial.daylight() : Mth.smoothstep(Mth.clamp((Mth.cos(angle) + 0.06f) / 0.35f, 0.0f, 1.0f))
                        * state.skyRenderState.rainBrightness)
                    : 0.0f;
                bytes.putFloat(tick * (Mth.TWO_PI / 1024.0f)).putFloat(0)
                    .putFloat(daylight).putFloat(0);
            }
            if (wet) {
                bytes.putFloat(RainCover.atlasCoordinate(camera.pos.x))
                    .putFloat(RainCover.atlasCoordinate(camera.pos.z)).putFloat(wetness)
                    .putFloat(level.getRainLevel(state.worldPartialTicks));
                double ticks = level.getGameTime() + state.worldPartialTicks;
                bytes.putFloat((origin.x() << 4) & 255).putFloat((origin.z() << 4) & 255)
                    .putFloat((float) (ticks % 4096.0) / 4096.0f)
                    .putFloat(level.getThunderLevel(state.worldPartialTicks));
            }
            bytes.flip();
            var frame = encoder.transientMemory().uploadGpu(bytes, device.getDeviceInfo().limits().minUniformOffsetAlignment(),
                GpuBuffer.USAGE_UNIFORM);
            var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
            try (var pass = encoder.createRenderPass(() -> "Sunsun Lantern opaque terrain lighting",
                target.getColorTextureView(), Optional.empty())) {
                if (atmosphere == null) {
                    pass.setPipeline(RenderSystem.getCompiledPipeline(terrainPipeline));
                } else {
                    pass.setPipeline(atmosphere);
                }
                if (atmosphere != null || wet) {
                    AtmosphereRenderer.bind(pass);
                }
                pass.setUniform("Projection", RenderSystem.getProjectionMatrixBuffer());
                pass.setUniform("ShadowFrame", frame);
                pass.setUniform("SceneColor", sceneColorView, reflections
                    ? RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR) : nearest);
                pass.setUniform("SceneDepth", target.getDepthTextureView(), nearest);
                pass.setUniform("WorldBlocks", atlasView, nearest);
                if (!underwater) {
                    pass.setUniform("BounceColorField", colorView, nearest);
                }
                if (underwater) {
                    pass.setUniform("LanternUnderwater", UnderwaterRenderer.frame());
                }
                if (grid != null) {
                    pass.setUniform("LanternTorchGrid", grid, nearest);
                }
                if (heldLights != null) {
                    pass.setUniform("LanternHeldTorches", heldLights);
                    pass.setUniform("LanternHeldLightmap", client.gameRenderer.levelLightmap(), nearest);
                }
                if (wet) {
                    pass.setUniform("LanternRainCover", RainCover.SHARED.view(), nearest);
                }
                pass.draw(3, 1, 0, 0);
            }
            if (!underwater && torchPass.mode == TorchLightMode.FULL) {
                TorchRenderer.drawHalos(encoder, target, frame, origin, state);
            }
        }
        if (underwater && !loggedUnderwater) {
            loggedUnderwater = true;
            LanternClient.LOGGER.info("Underwater pass ready on {}", device.getDeviceInfo().backendName());
        }
        return atmosphere != null;
    }

    private static void copySceneColor(CommandEncoder encoder, RenderTarget target) {
        var source = target.getColorTexture();
        if (sceneColor == null || sceneColor.getWidth(0) != target.width || sceneColor.getHeight(0) != target.height) {
            closeSceneColor();
            var device = RenderSystem.getDevice();
            sceneColor = device.createTexture("Sunsun Lantern opaque scene",
                GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING, source.getFormat(),
                target.width, target.height, 1, 1);
            sceneColorView = device.createTextureView(sceneColor);
        }
        encoder.copyTextureToTexture(source, sceneColor, 0, 0, 0, 0, 0, target.width, target.height);
    }

    public static GpuTextureView prepareWorldBlocks(CommandEncoder encoder) {
        var volume = ShadowClient.activeVolume();
        return volume == null ? null : prepareWorldBlocks(encoder, volume);
    }

    public static void writeAtlasOffset(ByteBuffer bytes, SectionPos origin) {
        bytes.putInt(Math.floorMod(origin.x(), ShadowVolume.WIDTH))
            .putInt(Math.floorMod(origin.y(), ShadowVolume.HEIGHT))
            .putInt(Math.floorMod(origin.z(), ShadowVolume.WIDTH)).putInt(0);
    }

    private static GpuTextureView prepareWorldBlocks(CommandEncoder encoder, ShadowVolume volume) {
        int tile = ShadowVolume.TILE_SIZE;
        if (atlas == null) {
            var device = RenderSystem.getDevice();
            atlas = device.createTexture("Sunsun Lantern world occupancy",
                GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT,
                GpuFormat.RG8_UNORM, tile * ShadowVolume.ATLAS_COLUMNS,
                SHAPE_TABLE_Y + ShadowVolume.LIVE_SHAPES / SHAPES_PER_ROW, 1, 1);
            Arrays.fill(shapeTiles, false);
            shapesWritten = 0;
            atlasView = device.createTextureView(atlas);
            encoder.clearColorTexture(atlas, new Vector4f());
            var info = device.getDeviceInfo();
            LanternClient.LOGGER.info("World occupancy atlas ready on {} ({}, {})",
                info.backendName(), info.name(), info.driverInfo());
        }
        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.malloc(tile * tile * 2);
            var masks = bytes.slice(0, 16 * 16 * 2);
            for (int slot = 0; slot < ShadowVolume.SLOT_COUNT; slot++) {
                if (!volume.takeUpload(slot)) {
                    continue;
                }
                byte[] data = volume.data(slot);
                if (data == null) {
                    org.lwjgl.system.MemoryUtil.memSet(bytes, 0);
                } else {
                    bytes.put(0, data, 0, data.length);
                }
                int x = (slot % ShadowVolume.ATLAS_COLUMNS) * tile;
                int y = (slot / ShadowVolume.ATLAS_COLUMNS) * tile;
                TextureUpload.write(encoder, atlas, bytes, x, y, tile, tile);
                if (data != null) {
                    masks.put(0, volume.columnMasks(slot), 0, masks.capacity());
                }
                int maskX = (slot % ShadowVolume.MASK_COLUMNS) * 16;
                int maskY = ShadowVolume.ATLAS_HEIGHT + (slot / ShadowVolume.MASK_COLUMNS) * 16;
                TextureUpload.write(encoder, atlas, masks, maskX, maskY, 16, 16);
                byte[] shapes = volume.shapes(slot);
                if (shapes != null || shapeTiles[slot]) {
                    if (shapes == null) {
                        org.lwjgl.system.MemoryUtil.memSet(bytes, 0);
                    } else {
                        bytes.put(0, shapes, 0, shapes.length);
                    }
                    TextureUpload.write(encoder, atlas, bytes, x, SHAPE_TILES_Y + y, tile, tile);
                    shapeTiles[slot] = shapes != null;
                }
            }
            // A shape's row: how many boxes, then each box's least and greatest corner, in 240ths of a block.
            int count = Math.min(VoxelTransport.shapeCount(), ShadowVolume.LIVE_SHAPES);
            var row = bytes.slice(0, SHAPE_TEXELS * 2);
            for (; shapesWritten < count; shapesWritten++) {
                float[] boxes = VoxelTransport.shapeBoxes(shapesWritten);
                org.lwjgl.system.MemoryUtil.memSet(row, 0);
                row.put(0, (byte) (boxes.length / 6));
                for (int i = 0; i < boxes.length && i < 48; i++) row.put(2 + i, (byte) Math.round(240 * boxes[i]));
                TextureUpload.write(encoder, atlas, row, (shapesWritten % SHAPES_PER_ROW) * SHAPE_TEXELS,
                    SHAPE_TABLE_Y + shapesWritten / SHAPES_PER_ROW, SHAPE_TEXELS, 1);
            }
        }
        return atlasView;
    }

    private static TorchPass torchPass(ShadowVolume volume, boolean underwater) {
        var mode = LanternOptions.torchLight();
        if (mode == TorchLightMode.OFF || !underwater && GiTerrain.active()) {
            return TorchPass.OFF;
        }
        // Water already scatters the local lighting. Preserve its diffuse colour without hard lamp shadows.
        boolean full = !underwater && mode == TorchLightMode.FULL;
        if (ShadowClient.heldLights().active() && Minecraft.getInstance().player != null) {
            var hand = full ? TorchPass.HELD_FULL : TorchPass.HELD_FAST;
            if (RenderSystem.getCompiledPipelineNullable(PIPELINES[0][0][hand.ordinal()]) != null) {
                return hand;
            }
        }
        var placed = full ? TorchPass.FULL : TorchPass.FAST;
        return volume.hasSources() && RenderSystem.getCompiledPipelineNullable(PIPELINES[0][0][placed.ordinal()]) != null
            ? placed : TorchPass.OFF;
    }

    private static float strength(LevelRenderState state) {
        return !GiTerrain.active() && LanternOptions.directEnabled()
            ? (ViewCelestial.bridged() ? ViewCelestial.state().primaryPower() : daylight(state)) : 0.0f;
    }

    private static float bounceStrength(LevelRenderState state) {
        return LanternOptions.coloredBounceEnabled() && LanternClient.bounceColor() != null
            ? daylight(state) : 0.0f;
    }

    private static float daylight(LevelRenderState state) {
        var level = Minecraft.getInstance().level;
        if (level.dimension() != Level.OVERWORLD) {
            return 0.0f;
        }
        if (ViewCelestial.bridged()) return ViewCelestial.state().daylight();
        float height = Mth.cos(state.skyRenderState.sunAngle);
        float thunder = level.getThunderLevel(state.worldPartialTicks);
        return Mth.smoothstep(Mth.clamp(height / 0.18f, 0.0f, 1.0f))
            * state.skyRenderState.rainBrightness * (1.0f - 0.7f * thunder);
    }

    private static float wetness(LevelRenderState state) {
        float wetness = ShadowClient.wetness(state.worldPartialTicks);
        return wetness > 0.0f && AtmosphereRenderer.frame() != null
            && RenderSystem.getCompiledPipelineNullable(PIPELINES[1][0][0]) != null ? wetness : 0.0f;
    }

    private static void closeSceneColor() {
        if (sceneColor != null) {
            sceneColorView.close();
            sceneColor.close();
            sceneColorView = null;
            sceneColor = null;
        }
    }

    static void close() {
        TorchRenderer.close();
        BOUNCE.close();
        closeSceneColor();
        if (atlas != null) {
            atlasView.close();
            atlas.close();
            atlas = null;
            atlasView = null;
        }
    }
}
