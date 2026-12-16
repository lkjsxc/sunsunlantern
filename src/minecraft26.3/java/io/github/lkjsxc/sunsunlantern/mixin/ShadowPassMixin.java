package io.github.lkjsxc.sunsunlantern.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import io.github.lkjsxc.sunsunlantern.atmosphere.AtmosphereRenderer;
import io.github.lkjsxc.sunsunlantern.shadow.ShadowRenderer;
import io.github.lkjsxc.sunsunlantern.shadow.GiTerrain;
import io.github.lkjsxc.sunsunlantern.water.WaterRenderer;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Consumer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LevelTargetBundle;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher.PreparedFrame;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
abstract class ShadowPassMixin {
    @Shadow @Final private LevelRenderState levelRenderState;
    @Shadow @Final private LevelTargetBundle targets;

    @Inject(method = "lambda$addMainPass$0", at = @At("HEAD"))
    private void lantern$prepareDiffuseTerrain(CallbackInfo callback) {
        GiTerrain.begin(levelRenderState);
    }

    @WrapOperation(method = "executeSolid", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;renderGroup("
            + "Lnet/minecraft/client/renderer/chunk/ChunkSectionLayerGroup;Lcom/mojang/renderpearl/api/commands/RenderPass;"
            + "Lcom/mojang/renderpearl/api/textures/GpuSampler;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Z)V"))
    private void lantern$lightVisibleTerrain(ChunkSectionsToRender chunks, ChunkSectionLayerGroup group, RenderPass pass,
        GpuSampler sampler, GpuTextureView atlas, boolean wireframe, Operation<Void> original) {
        if (group == ChunkSectionLayerGroup.OPAQUE && !wireframe) {
            GiTerrain.prepareDepth(() -> original.call(chunks, group, pass, sampler, atlas, false));
        }
        original.call(chunks, group, pass, sampler, atlas, wireframe);
    }

    @WrapOperation(method = "lambda$addMainPass$0", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/LevelRenderer;executeClassicTransparency("
            + "Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;"
            + "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;"
            + "Lcom/mojang/renderpearl/api/commands/RenderPass;)V"))
    private void lantern$deferClassicTransparency(LevelRenderer renderer, ChunkSectionsToRender chunks,
        PreparedFrame features, RenderPass pass, Operation<Void> original,
        @Share("lanternClassic") LocalRef<Consumer<RenderPass>> classic) {
        if (AtmosphereRenderer.active() || WaterRenderer.eligible() || ShadowRenderer.shouldDraw(levelRenderState)) {
            // Depth becomes shader-readable when the opaque pass closes.
            classic.set(next -> original.call(renderer, chunks, features, next));
        } else {
            original.call(renderer, chunks, features, pass);
        }
    }

    @Inject(method = "lambda$addMainPass$0", at = @At(value = "INVOKE", ordinal = 0, shift = At.Shift.AFTER,
        target = "Lcom/mojang/renderpearl/api/commands/RenderPass;close()V"))
    private void lantern$drawShadows(GpuBufferSlice fog, boolean oit, ChunkSectionsToRender chunks,
        PreparedFrame features, boolean gizmos, boolean crosshair, CallbackInfo callback,
        @Share("lanternClassic") LocalRef<Consumer<RenderPass>> classic) {
        boolean drawShadows = ShadowRenderer.shouldDraw(levelRenderState);
        if (classic.get() == null && !AtmosphereRenderer.active() && !WaterRenderer.eligible() && !(oit && drawShadows)) {
            return;
        }
        RenderTarget target = targets.main.get();
        boolean shadedHaze = drawShadows && ShadowRenderer.draw(levelRenderState, target);
        if (!shadedHaze && GiTerrain.drawHaze()) {
            AtmosphereRenderer.drawHaze(target.getColorTextureView(), target.getDepthTextureView());
        }
        WaterRenderer.prepare(target, levelRenderState);
        if (classic.get() != null) {
            try (var pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                () -> "Classic terrain transparency", target.getColorTextureView(), Optional.empty(),
                target.getDepthTextureView(), OptionalDouble.empty())) {
                RenderSystem.bindDefaultUniforms(pass);
                classic.get().accept(pass);
            }
        }
    }
}
