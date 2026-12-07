package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.core.FarOptics;
import net.minecraft.client.renderer.ShaderDefines;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;

/** Coarse and local diffuse shaders share the retained quantized primary/sky source.
 * Only provider-independent spatial handoff constants are compile-time defines. */
public final class DiffuseShaderDefines {
    public static final ShaderDefines LIGHT = ShaderDefines.builder()
        .define("LANTERN_EDGE_BLOCKS", FarOptics.EDGE_BLOCKS)
        .define("LANTERN_FULL_RADIUS", FarOptics.FULL_RADIUS)
        .define("LANTERN_FAR_RADIUS", FarOptics.FAR_RADIUS)
        .build();

    /** Omit the complete transition branch, including previous-face fetches, on settled draws. */
    public static final ShaderDefines SETTLED = LIGHT.withOverrides(
        ShaderDefines.builder().define("LANTERN_GI_SETTLED").build());

    /** The manual OETF must never write into an sRGB or scene-linear HDR target. */
    public static boolean sdrTarget(RenderPipeline pipeline) {
        var targets = pipeline.getColorTargetStates();
        return targets.size() == 1 && targets.getFirst().format() == GpuFormat.RGBA8_UNORM;
    }

    private DiffuseShaderDefines() {}
}
