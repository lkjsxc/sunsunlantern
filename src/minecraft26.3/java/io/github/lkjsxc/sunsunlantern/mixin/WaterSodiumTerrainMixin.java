package io.github.lkjsxc.sunsunlantern.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import io.github.lkjsxc.sunsunlantern.view.SodiumPipelineWarmup;
import io.github.lkjsxc.sunsunlantern.water.WaterPipelines;
import io.github.lkjsxc.sunsunlantern.shadow.GiTerrain;
import io.github.lkjsxc.sunsunlantern.SodiumCompactTint;
import net.caffeinemc.mods.sodium.client.render.chunk.DefaultChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.impl.CompactChunkVertex;
import net.caffeinemc.mods.sodium.client.render.chunk.ShaderChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.oit.OitStage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = DefaultChunkRenderer.class, remap = false)
abstract class WaterSodiumTerrainMixin extends ShaderChunkRenderer {
    private WaterSodiumTerrainMixin(ChunkVertexType vertexType) {
        super(vertexType);
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void lantern$prepareTerrain(CallbackInfo callback) {
        if (!RenderSystem.isOnRenderThread() || !(PipelineCachesAccessor.lantern$current() instanceof SodiumPipelineWarmup.Owner owner)
            || vertexType.getClass() != CompactChunkVertex.class) return;
        var client = Minecraft.getInstance();
        if (client == null || client.options == null || !"Vulkan".equals(RenderSystem.getDevice().getDeviceInfo().backendName())) return;

        // compileProgram returns Sodium's own cached descriptor. PipelineCache keys it by identity.
        // The OIT passes have separate shaders and never request the classic translucent descriptor.
        owner.lantern$prepareTerrain(compileProgram(DefaultTerrainRenderPasses.SOLID, null),
            compileProgram(DefaultTerrainRenderPasses.CUTOUT, null),
            client.options.improvedTransparency().get() ? null : compileProgram(DefaultTerrainRenderPasses.TRANSLUCENT, null));
    }

    @WrapOperation(method = "render", at = @At(value = "INVOKE", target =
        "Lcom/mojang/renderpearl/api/commands/RenderPass;setPipeline(Lcom/mojang/renderpearl/api/pipeline/CompiledRenderPipeline;)V"))
    private void lantern$waterPipeline(RenderPass pass, CompiledRenderPipeline compiled, Operation<Void> original,
        @Local(argsOnly = true) TerrainRenderPass terrain, @Local(argsOnly = true) OitStage stage) {
        boolean bound = terrain.isTranslucent()
            ? WaterPipelines.bindSodium(pass, activeProgram, stage) : GiTerrain.bind(pass, activeProgram,
                SodiumCompactTint.SUPPORTED && vertexType.getClass() == CompactChunkVertex.class
                    ? GiTerrain.SODIUM_TINT : GiTerrain.SODIUM);
        if (!bound) {
            original.call(pass, compiled);
        }
    }
}
