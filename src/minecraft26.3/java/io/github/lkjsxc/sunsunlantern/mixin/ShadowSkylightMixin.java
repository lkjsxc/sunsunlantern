package io.github.lkjsxc.sunsunlantern.mixin;

import io.github.lkjsxc.sunsunlantern.shadow.ShadowClient;
import io.github.lkjsxc.sunsunlantern.settings.LanternOptions;
import io.github.lkjsxc.sunsunlantern.settings.TorchLightMode;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientChunkCache.class)
abstract class ShadowSkylightMixin {
    @Shadow @Final private ClientLevel level;

    @Inject(method = "onLightUpdate", at = @At("RETURN"))
    private void lantern$dirtyShadowSkylight(LightLayer layer, SectionPos pos, CallbackInfo callback) {
        if (layer == LightLayer.SKY || LanternOptions.torchLight() != TorchLightMode.OFF) {
            ShadowClient.lightChanged(level, pos);
        }
    }
}
