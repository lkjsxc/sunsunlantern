package io.github.lkjsxc.sunsunlantern.shadow;

import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import java.util.Optional;
import net.minecraft.resources.Identifier;

/** Keep the renderer's own vertex motion, sampling and alpha test, including Sodium's cutouts. */
final class TerrainDepth extends RenderPipeline {
    TerrainDepth(RenderPipeline terrain) {
        super(Identifier.fromNamespaceAndPath("sunsunlantern", "depth/" + terrain.getLocation().getNamespace()
                + "/" + terrain.getLocation().getPath()),
            terrain.getShaders(), terrain.getShaderDefines(), terrain.getBindGroupLayouts(),
            new ColorTargetState[] {new ColorTargetState(Optional.empty(),
                terrain.getColorTargetStates().getFirst().format(), ColorTargetState.WRITE_NONE)},
            terrain.getDepthStencilState(), terrain.getPolygonMode(), terrain.isCull(),
            terrain.getVertexFormatBindings().toArray(VertexFormat[]::new), terrain.getPrimitiveTopology(),
            terrain.pushConstantSize(), terrain.getSortKey());
    }
}
