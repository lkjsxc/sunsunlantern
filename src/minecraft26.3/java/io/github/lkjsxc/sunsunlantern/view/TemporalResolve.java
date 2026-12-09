package io.github.lkjsxc.sunsunlantern.view;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.settings.LanternOptions;
import java.util.Optional;
import java.util.function.Consumer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;

/**
 * Temporal anti-aliasing of the level view. Each frame the whole view is drawn a part of a pixel
 * aside, and the frames are gathered into one image: what a pixel showed before is found again from
 * its depth and the camera's move, held to what its neighbours show now, and mixed with the new frame.
 * The hand and the interface are drawn after it and are not touched.
 */
public final class TemporalResolve {
    /** Development switch over the saved setting. */
    private static final boolean ALLOWED = !"false".equals(System.getProperty("sunsunlantern.antiAliasing"));
    /** Development probe: a fixed shift in pixels, "x,y". Every level pass must move by it together. */
    private static final float[] PROBE = probe();
    /** Offsets of the sample in the pixel, a Halton sequence in bases 2 and 3. */
    private static final float[] OFFSETS = offsets(8);
    /** A camera jump of more than this many blocks starts the gathering again. */
    private static final double JUMP = 32;
    private static final long STALE_NS = 500_000_000L;

    private static final Identifier RESOLVE_SHADER = Identifier.fromNamespaceAndPath("sunsunlantern", "core/temporal_resolve");
    private static final Identifier PRESENT_SHADER = Identifier.fromNamespaceAndPath("sunsunlantern", "core/temporal_present");
    private static final RenderPipeline RESOLVE = RenderPipeline.builder()
        .withLocation(Identifier.fromNamespaceAndPath("sunsunlantern", "pipeline/temporal_resolve"))
        .withVertexShader(RESOLVE_SHADER)
        .withFragmentShader(RESOLVE_SHADER)
        .withBindGroupLayout(BindGroupLayout.builder()
            .withUniform("TemporalFrame", UniformType.UNIFORM_BUFFER)
            .withUniform("FrameColor", UniformType.COMBINED_IMAGE_SAMPLER)
            .withUniform("FrameDepth", UniformType.COMBINED_IMAGE_SAMPLER)
            .withUniform("History", UniformType.COMBINED_IMAGE_SAMPLER)
            .build())
        .withColorTargetState(new ColorTargetState(Optional.empty(), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL))
        .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
        .withCull(false)
        .build();
    private static final RenderPipeline PRESENT = RenderPipeline.builder()
        .withLocation(Identifier.fromNamespaceAndPath("sunsunlantern", "pipeline/temporal_present"))
        .withVertexShader(RESOLVE_SHADER)
        .withFragmentShader(PRESENT_SHADER)
        .withBindGroupLayout(BindGroupLayout.builder()
            .withUniform("Gathered", UniformType.COMBINED_IMAGE_SAMPLER)
            .build())
        .withColorTargetState(new ColorTargetState(Optional.empty(), GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_COLOR))
        .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
        .withCull(false)
        .build();

    private static final Matrix4f CLIP = new Matrix4f(), PREVIOUS_CLIP = new Matrix4f(), REPROJECT = new Matrix4f();
    private static final GpuTexture[] TEXTURES = new GpuTexture[2];
    private static final GpuTextureView[] VIEWS = new GpuTextureView[2];
    private static int width, height, latest, frame;
    private static boolean drawn, gathered, logged;
    private static double previousX, previousY, previousZ;
    private static long previousNs;

    private TemporalResolve() {}

    public static void register(Consumer<RenderPipeline> register) {
        register.accept(RESOLVE);
        register.accept(PRESENT);
    }

    /** Before the frame's projection is handed out: remembers it and moves it by this frame's offset. */
    public static void shift(Matrix4f projection, int targetWidth, int targetHeight) {
        drawn = false;
        if (PROBE != null) {
            projection.translateLocal(2 * PROBE[0] / targetWidth, 2 * PROBE[1] / targetHeight, 0);
            return;
        }
        if (!ALLOWED || !LanternOptions.antiAliasingEnabled() || RenderSystem.getCompiledPipelineNullable(RESOLVE) == null
            || RenderSystem.getCompiledPipelineNullable(PRESENT) == null) return;
        CLIP.set(projection);
        int index = frame++ % (OFFSETS.length / 2);
        projection.translateLocal(2 * OFFSETS[2 * index] / targetWidth, 2 * OFFSETS[2 * index + 1] / targetHeight, 0);
        drawn = true;
    }

    /** After the level is drawn and before the hand: gathers this frame into the image and shows the image. */
    public static void resolve(CameraRenderState camera, RenderTarget target) {
        if (!drawn) return;
        drawn = false;
        var device = RenderSystem.getDevice();
        if (TEXTURES[0] == null || width != target.width || height != target.height) {
            close();
            width = target.width;
            height = target.height;
            for (int i = 0; i < 2; i++) {
                TEXTURES[i] = device.createTexture("Sunsun Lantern gathered view " + i,
                    GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING,
                    GpuFormat.RGBA16_FLOAT, width, height, 1, 1);
                VIEWS[i] = device.createTextureView(TEXTURES[i]);
            }
        }
        long now = System.nanoTime();
        double dx = camera.pos.x - previousX, dy = camera.pos.y - previousY, dz = camera.pos.z - previousZ;
        boolean held = gathered && now - previousNs < STALE_NS && dx * dx + dy * dy + dz * dz < JUMP * JUMP;
        CLIP.mul(camera.viewRotationMatrix);
        // This frame's clip space to camera-relative world, to the previous camera, to its clip space.
        CLIP.invert(REPROJECT).translateLocal((float) dx, (float) dy, (float) dz).mulLocal(PREVIOUS_CLIP);
        var encoder = device.createCommandEncoder();
        var samplers = RenderSystem.getSamplerCache();
        int next = 1 - latest;
        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.calloc(80);
            REPROJECT.get(bytes);
            bytes.position(64);
            bytes.putFloat(1f / width).putFloat(1f / height).putFloat(held ? 1 : 0).putFloat(0);
            bytes.flip();
            var data = encoder.transientMemory().uploadGpu(bytes,
                device.getDeviceInfo().limits().minUniformOffsetAlignment(), GpuBuffer.USAGE_UNIFORM);
            try (var pass = encoder.createRenderPass(() -> "Sunsun Lantern gather view", VIEWS[next], Optional.empty())) {
                pass.setPipeline(RenderSystem.getCompiledPipeline(RESOLVE));
                pass.setUniform("TemporalFrame", data);
                pass.setUniform("FrameColor", target.getColorTextureView(), samplers.getClampToEdge(FilterMode.NEAREST));
                pass.setUniform("FrameDepth", target.getDepthTextureView(), samplers.getClampToEdge(FilterMode.NEAREST));
                pass.setUniform("History", VIEWS[latest], samplers.getClampToEdge(FilterMode.LINEAR));
                pass.draw(3, 1, 0, 0);
            }
        }
        try (var pass = encoder.createRenderPass(() -> "Sunsun Lantern show gathered view",
            target.getColorTextureView(), Optional.empty())) {
            pass.setPipeline(RenderSystem.getCompiledPipeline(PRESENT));
            pass.setUniform("Gathered", VIEWS[next], samplers.getClampToEdge(FilterMode.NEAREST));
            pass.draw(3, 1, 0, 0);
        }
        latest = next;
        gathered = true;
        PREVIOUS_CLIP.set(CLIP);
        previousX = camera.pos.x;
        previousY = camera.pos.y;
        previousZ = camera.pos.z;
        previousNs = now;
        if (!logged) {
            logged = true;
            LanternClient.LOGGER.info("Temporal anti-aliasing ready ({}x{})", width, height);
        }
    }

    public static void close() {
        for (int i = 0; i < 2; i++) {
            if (TEXTURES[i] != null) {
                VIEWS[i].close();
                TEXTURES[i].close();
                VIEWS[i] = null;
                TEXTURES[i] = null;
            }
        }
        gathered = false;
    }

    private static float[] offsets(int count) {
        float[] offsets = new float[2 * count];
        for (int i = 0; i < count; i++) {
            offsets[2 * i] = radical(i + 1, 2) - 0.5f;
            offsets[2 * i + 1] = radical(i + 1, 3) - 0.5f;
        }
        return offsets;
    }

    private static float radical(int index, int base) {
        float result = 0, fraction = 1f / base;
        for (; index > 0; index /= base, fraction /= base) result += index % base * fraction;
        return result;
    }

    private static float[] probe() {
        String text = System.getProperty("sunsunlantern.viewShiftProbe");
        if (text == null) return null;
        String[] parts = text.split(",");
        return new float[] {Float.parseFloat(parts[0]), Float.parseFloat(parts[1])};
    }
}
