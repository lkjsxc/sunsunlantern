package io.github.lkjsxc.sunsunlantern.shadow;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import io.github.lkjsxc.sunsunlantern.TextureUpload;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField;
import io.github.lkjsxc.sunsunlantern.core.RetainedRadiance;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import java.nio.ByteBuffer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import static io.github.lkjsxc.sunsunlantern.core.RetainedRadiance.*;

/** Distant receivers consume a compact copy of completed bands from the shared solver. */
final class RetainedDiffuseAtlas {
    static final BindGroupLayout LAYOUT = BindGroupLayout.builder()
        .withUniform("LanternRetained", UniformType.UNIFORM_BUFFER)
        .withUniform("LanternRetainedTags", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LanternRetainedLight", UniformType.COMBINED_IMAGE_SAMPLER)
        .build();

    private static final int TEXELS_PER_CELL = 6 * 2;
    private static final int TAG_BYTES = 4 * Integer.BYTES;
    private final RetainedRadiance residency;
    private final GpuTexture light, tags;
    private final GpuTextureView lightView, tagsView;
    private final ByteBuffer lightStage, tagStage;
    private GpuBufferSlice frame;

    RetainedDiffuseAtlas(boolean supported, int nearSize) {
        residency = supported ? new RetainedRadiance() : null;
        var device = RenderSystem.getDevice();
        int usage = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING;
        light = device.createTexture("Sunsun Lantern retained diffuse", usage, GpuFormat.RGBA16_FLOAT,
            supported ? WIDTH * TEXELS_PER_CELL : 1, supported ? ROWS : 1, 1, 1);
        tags = device.createTexture("Sunsun Lantern retained addresses", usage, GpuFormat.RGBA32_SINT,
            supported ? COLUMNS : 1, supported ? ROWS : 1, 1, 1);
        lightView = device.createTextureView(light);
        tagsView = device.createTextureView(tags);
        lightStage = supported ? MemoryUtil.memAlloc(nearSize * TEXELS_PER_CELL * 8) : null;
        tagStage = supported ? MemoryUtil.memAlloc(COLUMNS * TAG_BYTES) : null;
        if (supported) clearTags();
    }

    private void clearTags() {
        var zeros = MemoryUtil.memCalloc(COLUMNS * ROWS * TAG_BYTES);
        try {
            TextureUpload.write(RenderSystem.getDevice().createCommandEncoder(), tags, zeros, 0, 0, COLUMNS, ROWS);
        } finally {
            MemoryUtil.memFree(zeros);
        }
    }

    void invalidate() {
        if (residency != null && residency.invalidate()) clearTags();
    }

    void publish(CommandEncoder encoder, Domain domain, DiffuseField.Band band, int source) {
        if (residency == null) return;
        int y = domain.y() + band.y(), z = domain.z() + band.z();
        int row = RetainedRadiance.row(y, z);
        int start = domain.x(), end = start + domain.size();
        boolean tagsChanged = false;
        long writes = 0;
        lightStage.clear();
        var packed = lightStage.asShortBuffer();
        short[] input = band.texels();
        for (int first = start; first < end;) {
            int bit = first & (SPAN - 1);
            int count = Math.min(SPAN - bit, end - first);
            int present = 0;
            for (int i = 0; i < count; i++) {
                int base = (first + i - start) * 6 * DiffuseField.LAYERS * 4;
                for (int face = 0; face < 6; face++) {
                    int at = base + face * DiffuseField.LAYERS * 4;
                    if (input[at + 3] != 0) present |= 1 << (bit + i);
                    packed.put(input, at, 4);
                    packed.put(input, at + (DiffuseField.LAYERS - 1) * 4, 4);
                }
            }
            int scanned = ((1 << count) - 1) << bit;
            tagsChanged |= residency.write(first, y, z, source, scanned, present);
            // A blank alias must not overwrite a different world span still
            // named by the resident tag. Merge adjacent occupied spans below.
            if (present != 0) writes |= ((1L << count) - 1) << (first - start);
            first += count;
        }
        while (writes != 0) {
            int offset = Long.numberOfTrailingZeros(writes);
            int x = (start + offset) & (WIDTH - 1);
            int count = Math.min(Long.numberOfTrailingZeros(~(writes >>> offset)), WIDTH - x);
            lightStage.clear().limit((offset + count) * TEXELS_PER_CELL * 8).position(offset * TEXELS_PER_CELL * 8);
            TextureUpload.write(encoder, light, lightStage, x * TEXELS_PER_CELL, row, count * TEXELS_PER_CELL, 1);
            writes &= ~(((1L << count) - 1) << offset);
        }
        if (tagsChanged) {
            tagStage.clear();
            residency.copyRow(row, tagStage.asIntBuffer());
            TextureUpload.write(encoder, tags, tagStage, 0, row, COLUMNS, 1);
        }
    }

    void begin(CameraRenderState camera, int source) {
        var pos = camera.blockPos;
        var device = RenderSystem.getDevice();
        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.malloc(48);
            bytes.putInt(pos.getX()).putInt(pos.getY()).putInt(pos.getZ());
            bytes.putInt(residency == null ? 0 : residency.generation());
            bytes.putFloat((float) (camera.pos.x - pos.getX())).putFloat((float) (camera.pos.y - pos.getY()));
            bytes.putFloat((float) (camera.pos.z - pos.getZ())).putFloat(0);
            bytes.putInt(source).putInt(0).putInt(0).putInt(0).flip();
            frame = device.createCommandEncoder().transientMemory().uploadGpu(bytes,
                device.getDeviceInfo().limits().minUniformOffsetAlignment(), GpuBuffer.USAGE_UNIFORM);
        }
    }

    boolean ready() { return frame != null; }

    void bind(RenderPass pass) {
        var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        pass.setUniform("LanternRetained", frame);
        pass.setUniform("LanternRetainedTags", tagsView, nearest);
        pass.setUniform("LanternRetainedLight", lightView, nearest);
    }

    void end() { frame = null; }

    void close() {
        end();
        lightView.close();
        tagsView.close();
        light.close();
        tags.close();
        if (residency != null) {
            MemoryUtil.memFree(lightStage);
            MemoryUtil.memFree(tagStage);
        }
    }
}
