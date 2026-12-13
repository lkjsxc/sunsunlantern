package io.github.lkjsxc.sunsunlantern.shadow;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import java.util.Optional;
import java.util.function.Consumer;
import net.minecraft.resources.Identifier;

public final class ContinuousGiPipelines {
    record Pair(GpuFormat format, RenderPipeline primary, RenderPipeline transfer) {
        Pair(GpuFormat format) {
            this(format, build(format, false), build(format, true));
        }
    }

    static final Pair HALF = new Pair(GpuFormat.RGBA16_FLOAT);
    static final Pair FULL = new Pair(GpuFormat.RGBA32_FLOAT);

    private ContinuousGiPipelines() {}

    public static void register(Consumer<RenderPipeline> register) {
        for (var pair : new Pair[]{HALF, FULL}) {
            register.accept(pair.primary);
            register.accept(pair.transfer);
        }
    }

    private static RenderPipeline build(GpuFormat format, boolean transfer) {
        String shader = transfer ? "gi_transfer" : "gi_primary";
        var layout = BindGroupLayout.builder()
            .withUniform("GiFrame", UniformType.UNIFORM_BUFFER)
            .withUniform("GiPatches", UniformType.COMBINED_IMAGE_SAMPLER);
        if (transfer) {
            layout.withUniform("GiEdges", UniformType.COMBINED_IMAGE_SAMPLER)
                .withUniform("GiPrimary", UniformType.COMBINED_IMAGE_SAMPLER)
                .withUniform("GiPrevious", UniformType.COMBINED_IMAGE_SAMPLER);
        } else {
            layout.withUniform("GiFrozenPrimary", UniformType.COMBINED_IMAGE_SAMPLER);
        }
        return RenderPipeline.builder()
            .withLocation(Identifier.fromNamespaceAndPath("sunsunlantern", "pipeline/" + shader + "_" + format.blockSize()))
            .withVertexShader(Identifier.fromNamespaceAndPath("sunsunlantern", "core/gi_eval"))
            .withFragmentShader(Identifier.fromNamespaceAndPath("sunsunlantern", "core/" + shader))
            .withBindGroupLayout(layout.build())
            .withColorTargetState(new ColorTargetState(Optional.empty(), format, ColorTargetState.WRITE_ALL))
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .withCull(false)
            .build();
    }
}
