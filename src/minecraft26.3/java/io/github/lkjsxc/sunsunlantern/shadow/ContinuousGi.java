package io.github.lkjsxc.sunsunlantern.shadow;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.opengl.GlSampler;
import io.github.lkjsxc.sunsunlantern.TextureUpload;
import io.github.lkjsxc.sunsunlantern.core.SurfaceGraph.FrameId;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Optional;
import java.util.OptionalDouble;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/** One immutable fixture and its exclusive P/A/B targets. No live renderer may sample a probe result. */
final class ContinuousGi implements AutoCloseable {
    static final int P = 0, A = 1, B = 2, PATCHES = 3, EDGES = 4, FROZEN = 5;
    private final GpuTexture[] textures = new GpuTexture[6];
    private final GpuTextureView[] views = new GpuTextureView[6];
    private final ContinuousGiPipelines.Pair pipelines;
    final ContinuousGiCodec.Data data;
    final long generation;
    private final int alignment;
    private final GpuSampler integerSampler;
    private GpuBuffer readback;
    private Submission pending;
    private volatile Submission completed;
    private long lastFrame;

    record Submission(ContinuousGi owner, FrameId key, int iterations, int bank) {}

    ContinuousGi(ContinuousGiCodec.Data data, long generation, boolean half, boolean diagnostic) {
        this.data = data;
        this.generation = generation;
        lastFrame = data.id().frame() - 1;
        data.validateRange(half);
        pipelines = half ? ContinuousGiPipelines.HALF : ContinuousGiPipelines.FULL;
        var device = RenderSystem.getDevice();
        var limits = device.getDeviceInfo().limits();
        alignment = limits.minUniformOffsetAlignment();
        if (limits.maxColorAttachments() < 1 || RenderSystem.getCompiledPipelineNullable(pipelines.primary()) == null
            || RenderSystem.getCompiledPipelineNullable(pipelines.transfer()) == null)
            throw new IllegalStateException("continuous GI pipeline unavailable");
        var layout = data.layout();
        integerSampler = device.createSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
            FilterMode.NEAREST, FilterMode.NEAREST, 1, OptionalDouble.of(0));
        try {
            // 26.3 GlSampler maps NEAREST minification to NEAREST_MIPMAP_LINEAR. Integer textures
            // require nearest at both levels, even for texelFetch. Never mutate the shared cache.
            if (integerSampler instanceof GlSampler gl)
                GL33C.glSamplerParameteri(gl.getId(), GL33C.GL_TEXTURE_MIN_FILTER, GL33C.GL_NEAREST);
            var encoder = device.createCommandEncoder();
            create(encoder, PATCHES, GpuFormat.RGBA32_SINT, layout.patchWidth(), layout.height(), data.patches());
            create(encoder, EDGES, GpuFormat.RGBA32_SINT, layout.edgeWidth(), layout.edgeHeight(), data.edges());
            create(encoder, FROZEN, GpuFormat.RGBA32_FLOAT, layout.width(), layout.height(), data.primary());
            if (diagnostic) {
                readback = device.createBuffer(() -> "GI readback", GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_DST,
                    (long) layout.rows() * pipelines.format().blockSize());
            }
            for (int i = P; i <= B; i++)
                create(encoder, i, pipelines.format(), layout.width(), layout.height(), null);
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    private void create(CommandEncoder encoder, int index, GpuFormat format, int w, int h, ByteBuffer input) {
        var device = RenderSystem.getDevice();
        int limit = device.getDeviceInfo().limits().maxTextureSizeForFormat(format);
        if (w > limit || h > limit) throw new IllegalArgumentException("fixture exceeds format limit " + limit);
        int usage = input != null ? GpuTexture.USAGE_COPY_DST : GpuTexture.USAGE_RENDER_ATTACHMENT
            | (readback == null ? 0 : GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_COPY_DST);
        var texture = textures[index] = device.createTexture("GI probe " + index,
            GpuTexture.USAGE_TEXTURE_BINDING | usage, format, w, h, 1, 1);
        views[index] = device.createTextureView(texture);
        if (input != null) {
            var upload = MemoryUtil.memAlloc(input.remaining());
            try {
                TextureUpload.write(encoder, texture, upload.put(input.duplicate()).flip(), 0, 0, w, h);
            } finally {
                MemoryUtil.memFree(upload);
            }
        }
    }

    static int bank(int iteration) {
        if (iteration < 0 || iteration > 8) throw new IllegalArgumentException("iteration");
        return iteration == 0 ? P : (iteration & 1) == 1 ? A : B;
    }

    /** K+2 adjacent timestamps include setup, all draws and inter-pass barriers. Never submit mid-frame. */
    Submission evaluate(long frame, int k, boolean source, GpuQueryPool queries, int first) {
        if (pending != null || frame <= lastFrame) throw new IllegalStateException("stale or pending evaluation");
        lastFrame = frame;
        var key = new FrameId(data.id().root(), source ? data.id().sources() : ~data.id().sources(), frame);
        var result = new Submission(this, key, k, bank(k));
        var device = RenderSystem.getDevice();
        var encoder = device.createCommandEncoder();
        var sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        if (readback != null) {
            for (int i = P; i <= B; i++) encoder.clearColorTexture(textures[i], new Vector4f(17 + i, 31, 63, 0.5f));
        }
        if (queries != null) encoder.writeTimestamp(queries, first);
        for (int step = 0; step <= k; step++) {
            try (var stack = MemoryStack.stackPush()) {
                var bytes = stack.malloc(ContinuousGiCodec.FRAME_BYTES);
                data.uniform(bytes, key, step, source ? 1 : 0);
                var uniform = encoder.transientMemory().uploadGpu(bytes, alignment, GpuBuffer.USAGE_UNIFORM);
                boolean primary = step == 0;
                try (var pass = encoder.createRenderPass(() -> primary ? "GI frozen primary" : "GI transfer",
                    views[bank(step)], Optional.empty())) {
                    pass.setPipeline(RenderSystem.getCompiledPipeline(primary ? pipelines.primary() : pipelines.transfer()));
                    pass.setUniform("GiFrame", uniform);
                    pass.setUniform("GiPatches", views[PATCHES], integerSampler);
                    if (primary) {
                        pass.setUniform("GiFrozenPrimary", views[FROZEN], sampler);
                    } else {
                        pass.setUniform("GiEdges", views[EDGES], integerSampler);
                        pass.setUniform("GiPrimary", views[P], sampler);
                        pass.setUniform("GiPrevious", views[bank(step - 1)], sampler);
                    }
                    pass.draw(3, 1, 0, 0);
                }
            }
            if (queries != null) encoder.writeTimestamp(queries, first + step + 1);
        }
        if (readback != null) {
            pending = result;
            encoder.copyTextureToBuffer(textures[result.bank], readback, 0, () -> completed = result, 0);
        }
        return result;
    }

    byte[] poll(Submission result) {
        if (result != pending || result.owner != this) throw new IllegalStateException("stale readback");
        if (completed == null) return null;
        if (completed != result) throw new IllegalStateException("wrong completion");
        try (var view = readback.map(true, false)) {
            var bytes = view.data().order(ByteOrder.nativeOrder());
            byte[] copy = new byte[Math.toIntExact(readback.size())];
            bytes.get(copy);
            completed = pending = null;
            return copy;
        }
    }

    @Override public void close() {
        integerSampler.close();
        if (readback != null) readback.close();
        for (var view : views) if (view != null) view.close();
        for (var texture : textures) if (texture != null) texture.close();
    }
}
