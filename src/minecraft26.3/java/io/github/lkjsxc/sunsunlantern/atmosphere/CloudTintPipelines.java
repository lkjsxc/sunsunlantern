package io.github.lkjsxc.sunsunlantern.atmosphere;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.resources.Identifier;

public final class CloudTintPipelines extends RenderPipeline {
    private static final Map<RenderPipeline, RenderPipeline> TINTED = new HashMap<>();

    private CloudTintPipelines(RenderPipeline original) {
        super(Identifier.fromNamespaceAndPath("sunsunlantern", original.getLocation().getPath()),
            shaders(original), original.getShaderDefines(), layouts(original),
            original.getColorTargetStates().toArray(ColorTargetState[]::new), original.getDepthStencilState(),
            original.getPolygonMode(), original.isCull(), original.getVertexFormatBindings().toArray(VertexFormat[]::new),
            original.getPrimitiveTopology(), original.pushConstantSize(), original.getSortKey());
    }

    public static void register(Consumer<RenderPipeline> register) {
        for (var original : new RenderPipeline[]{RenderPipelines.CLOUDS, RenderPipelines.FLAT_CLOUDS,
            RenderPipelines.OIT_CLOUDS.accumulatePipeline(), RenderPipelines.OIT_FLAT_CLOUDS.accumulatePipeline()}) {
            var tinted = new CloudTintPipelines(original);
            TINTED.put(original, tinted);
            register.accept(tinted);
        }
    }

    public static boolean bindTinted(RenderPass pass, RenderPipeline original) {
        var tinted = TINTED.get(original);
        if (!AtmosphereRenderer.active() || tinted == null) {
            return false;
        }
        var compiled = RenderSystem.getCompiledPipelineNullable(tinted);
        if (compiled == null) {
            return false;
        }
        pass.setPipeline(compiled);
        AtmosphereRenderer.bind(pass);
        return true;
    }

    private static Map<ShaderType, Identifier> shaders(RenderPipeline original) {
        var shaders = new HashMap<>(original.getShaders());
        shaders.put(ShaderType.FRAGMENT, Identifier.fromNamespaceAndPath("sunsunlantern", "core/cloud_tint"));
        return shaders;
    }

    private static ArrayList<BindGroupLayout> layouts(RenderPipeline original) {
        var layouts = new ArrayList<>(original.getBindGroupLayouts());
        layouts.add(AtmosphereRenderer.FRAME_LAYOUT);
        return layouts;
    }
}
