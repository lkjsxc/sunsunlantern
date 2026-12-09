package io.github.lkjsxc.sunsunlantern.water;

import io.github.lkjsxc.sunsunlantern.view.BackgroundPipelines;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import io.github.lkjsxc.sunsunlantern.atmosphere.AtmosphereRenderer;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.Consumer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.resources.Identifier;

public final class WaterPipelines extends RenderPipeline {
    public static final Identifier STOCK = Identifier.fromNamespaceAndPath("sunsunlantern", "core/water_terrain");
    public static final Identifier SODIUM = Identifier.fromNamespaceAndPath("sunsunlantern", "core/water_sodium");
    public static final Identifier STOCK_SOURCE = Identifier.withDefaultNamespace("core/terrain");
    public static final Identifier SODIUM_SOURCE = Identifier.fromNamespaceAndPath("sodium", "blocks/block_layer_opaque");
    private static final Map<RenderPipeline, WaterPipelines> VARIANTS = new IdentityHashMap<>();
    private static final BindGroupLayout MATERIAL_LAYOUT = BindGroupLayout.builder()
        .withUniform("LanternWater", UniformType.UNIFORM_BUFFER)
        .withUniform("LanternOpaqueDepth", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LanternRainCover", UniformType.COMBINED_IMAGE_SAMPLER)
        .build();
    private static final BindGroupLayout COLOR_LAYOUT = BindGroupLayout.builder()
        .withUniform("LanternOpaqueColor", UniformType.COMBINED_IMAGE_SAMPLER)
        .build();

    private final boolean alphaOnly;

    private WaterPipelines(RenderPipeline original, Identifier shader, boolean alphaOnly) {
        super(Identifier.fromNamespaceAndPath("sunsunlantern",
                (shader == SODIUM ? "sodium/" : "stock/") + original.getLocation().getPath()),
            Map.of(ShaderType.VERTEX, shader, ShaderType.FRAGMENT, shader), original.getShaderDefines(),
            layouts(original, alphaOnly), original.getColorTargetStates().toArray(ColorTargetState[]::new),
            original.getDepthStencilState(), original.getPolygonMode(), original.isCull(),
            original.getVertexFormatBindings().toArray(VertexFormat[]::new), original.getPrimitiveTopology(),
            original.pushConstantSize(), original.getSortKey());
        this.alphaOnly = alphaOnly;
    }

    public static void registerStock(Consumer<RenderPipeline> register) {
        register.accept(stock(RenderPipelines.TRANSLUCENT_TERRAIN, false));
        register.accept(stock(RenderPipelines.TRANSLUCENT_TERRAIN_MULTIDRAW, false));
        for (var stage : OitStage.values()) {
            boolean alphaOnly = stage != OitStage.ACCUMULATE;
            register.accept(stock(RenderPipelines.OIT_TERRAIN.getPipeline(stage), alphaOnly));
            register.accept(stock(RenderPipelines.OIT_TERRAIN_MULTIDRAW.getPipeline(stage), alphaOnly));
        }
    }

    private static WaterPipelines stock(RenderPipeline original, boolean alphaOnly) {
        var water = new WaterPipelines(original, STOCK, alphaOnly);
        VARIANTS.put(original, water);
        return water;
    }

    public static boolean bindStock(RenderPass pass, RenderPipeline original) {
        return WaterRenderer.active() && bind(pass, VARIANTS.get(original));
    }

    public static boolean bindSodium(RenderPass pass, RenderPipeline original, OitStage stage) {
        if (!WaterRenderer.active()) {
            return false;
        }
        return bind(pass, VARIANTS.computeIfAbsent(original,
            pipeline -> new WaterPipelines(pipeline, SODIUM, stage != null && stage != OitStage.ACCUMULATE)));
    }

    private static boolean bind(RenderPass pass, WaterPipelines water) {
        if (water == null) {
            return false;
        }
        var compiled = BackgroundPipelines.get(water);
        if (compiled == null) {
            return false;
        }
        pass.setPipeline(compiled);
        WaterRenderer.bind(pass, water.alphaOnly);
        return true;
    }

    private static ArrayList<BindGroupLayout> layouts(RenderPipeline original, boolean alphaOnly) {
        var layouts = new ArrayList<>(original.getBindGroupLayouts());
        layouts.add(AtmosphereRenderer.FRAME_LAYOUT);
        layouts.add(MATERIAL_LAYOUT);
        if (!alphaOnly) {
            layouts.add(COLOR_LAYOUT);
        }
        return layouts;
    }
}
