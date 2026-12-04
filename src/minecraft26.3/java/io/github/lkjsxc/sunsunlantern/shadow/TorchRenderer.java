package io.github.lkjsxc.sunsunlantern.shadow;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFactor;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.SectionPos;
import net.minecraft.resources.Identifier;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

final class TorchRenderer {
    static final int FRAME_BYTES = 16;
    static final BindGroupLayout TERRAIN_LAYOUT = BindGroupLayout.builder()
        .withUniform("LanternTorchGrid", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LanternLightmap", UniformType.COMBINED_IMAGE_SAMPLER)
        .build();

    private static final int XZ = ShadowVolume.WIDTH * 16 / BlockLightGrid.CELL_SIZE;
    private static final int Y = ShadowVolume.HEIGHT * 16 / BlockLightGrid.CELL_SIZE;
    private static final int GRID_WIDTH = XZ * BlockLightGrid.LIGHTS_PER_CELL;
    private static final int GRID_HEIGHT = XZ * Y;
    private static final int HALO_COUNT = 64;
    private static final Identifier HALO_SHADER = Identifier.fromNamespaceAndPath("sunsunlantern", "core/torch_halo");
    static final RenderPipeline HALO = RenderPipeline.builder()
        .withLocation(Identifier.fromNamespaceAndPath("sunsunlantern", "pipeline/torch_halo"))
        .withVertexShader(HALO_SHADER)
        .withFragmentShader(HALO_SHADER)
        .withShaderDefine("LANTERN_TORCH")
        .withBindGroupLayout(BindGroupLayout.builder()
            .withUniform("Projection", UniformType.UNIFORM_BUFFER)
            .withUniform("ShadowFrame", UniformType.UNIFORM_BUFFER)
            .withUniform("TorchHalos", UniformType.UNIFORM_BUFFER)
            .withUniform("SceneDepth", UniformType.COMBINED_IMAGE_SAMPLER)
            .build())
        .withColorTargetState(new ColorTargetState(Optional.of(
            new BlendFunction(BlendFactor.ONE, BlendFactor.ONE)), GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_COLOR))
        .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
        .withCull(false)
        .build();

    private static GpuTexture grid;
    private static GpuTextureView gridView;
    private static List<Source> flames = List.of();

    private TorchRenderer() {}

    static GpuTextureView prepare(CommandEncoder encoder, ShadowVolume volume) {
        boolean dirty = volume.takeLightGridUpdate();
        if (grid == null) {
            var device = RenderSystem.getDevice();
            grid = device.createTexture("Sunsun Lantern torch grid",
                GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
                GpuFormat.RGBA16_UNORM, GRID_WIDTH, GRID_HEIGHT, 1, 1);
            gridView = device.createTextureView(grid);
            dirty = true;
        }
        if (dirty) {
            var origin = volume.origin();
            var sources = volume.sources();
            int x = origin.minBlockX(), y = origin.minBlockY(), z = origin.minBlockZ();
            var bytes = MemoryUtil.memCalloc(GRID_WIDTH * GRID_HEIGHT * BlockLightGrid.BYTES_PER_LIGHT);
            try {
                BlockLightGrid.pack(sources, x, y, z, XZ, Y, XZ, bytes);
                encoder.writeToTexture(grid, bytes, 0, 0, 0, 0, GRID_WIDTH, GRID_HEIGHT);
            } finally {
                MemoryUtil.memFree(bytes);
            }
            // The order stays stable as the camera turns. Only nearby flames need screen-space quads.
            flames = sources.stream().filter(Source::flame)
                .sorted(Comparator.comparingDouble(source -> distanceSquared(source,
                    x + 8 * ShadowVolume.WIDTH + 8, y + 8 * ShadowVolume.HEIGHT + 8, z + 8 * ShadowVolume.WIDTH + 8)))
                .toList();
        }
        return gridView;
    }

    static void drawHalos(CommandEncoder encoder, RenderTarget target, GpuBufferSlice frame,
                          SectionPos origin, LevelRenderState state) {
        var pipeline = RenderSystem.getCompiledPipelineNullable(HALO);
        if (pipeline == null || flames.isEmpty()) {
            return;
        }
        var camera = state.cameraRenderState.pos;
        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.calloc(HALO_COUNT * 16);
            int instances = 0;
            for (var source : flames) {
                if (distanceSquared(source, camera.x, camera.y, camera.z) > 32 * 32) {
                    continue;
                }
                bytes.putFloat((float) (source.centerX() - origin.minBlockX()))
                    .putFloat((float) (source.centerY() - origin.minBlockY()))
                    .putFloat((float) (source.centerZ() - origin.minBlockZ()))
                    .putFloat(source.emission() | (source.palette() << 4) | 128);
                if (++instances == HALO_COUNT) {
                    break;
                }
            }
            if (instances == 0) {
                return;
            }
            bytes.rewind();
            var device = RenderSystem.getDevice();
            var data = encoder.transientMemory().uploadGpu(bytes,
                device.getDeviceInfo().limits().minUniformOffsetAlignment(), GpuBuffer.USAGE_UNIFORM);
            try (var pass = encoder.createRenderPass(() -> "Sunsun Lantern flame halos",
                target.getColorTextureView(), Optional.empty())) {
                pass.setPipeline(pipeline);
                pass.setUniform("Projection", RenderSystem.getProjectionMatrixBuffer());
                pass.setUniform("ShadowFrame", frame);
                pass.setUniform("TorchHalos", data);
                pass.setUniform("SceneDepth", target.getDepthTextureView(),
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
                pass.draw(6, instances, 0, 0);
            }
        }
    }

    private static double distanceSquared(Source source, double x, double y, double z) {
        double dx = source.centerX() - x, dy = source.centerY() - y, dz = source.centerZ() - z;
        return dx * dx + dy * dy + dz * dz;
    }

    static void close() {
        if (grid != null) {
            gridView.close();
            grid.close();
            gridView = null;
            grid = null;
        }
        flames = List.of();
    }
}
