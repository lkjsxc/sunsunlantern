package io.github.lkjsxc.sunsunlantern.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import java.util.List;
import net.minecraft.client.renderer.RenderPipelines;
import org.junit.jupiter.api.Test;

class TerrainDepthTest {
    @Test void replayKeepsTheAlphaAndDepthTestsAndLeavesColourUntouched() {
        for (var original : List.of(RenderPipelines.SOLID_TERRAIN, RenderPipelines.SOLID_TERRAIN_MULTIDRAW,
            RenderPipelines.CUTOUT_TERRAIN, RenderPipelines.CUTOUT_TERRAIN_MULTIDRAW)) {
            var depth = new TerrainDepth(original);
            assertNotEquals(original.getLocation(), depth.getLocation());
            assertEquals(original.getShaders(), depth.getShaders());
            assertEquals(original.getShaderDefines(), depth.getShaderDefines());
            assertEquals(original.getBindGroupLayouts(), depth.getBindGroupLayouts());
            assertEquals(original.getVertexFormatBindings(), depth.getVertexFormatBindings());
            assertEquals(original.getPrimitiveTopology(), depth.getPrimitiveTopology());
            assertEquals(original.isCull(), depth.isCull());
            assertEquals(original.getDepthStencilState(), depth.getDepthStencilState());
            assertTrue(depth.getDepthStencilState().writeDepth());
            assertEquals(CompareOp.GREATER_THAN_OR_EQUAL, depth.getDepthStencilState().depthTest());
            assertEquals(ColorTargetState.WRITE_NONE, depth.getColorTargetStates().getFirst().writeMask());
            assertEquals(original.getColorTargetStates().getFirst().format(), depth.getColorTargetStates().getFirst().format());
        }
    }
}
