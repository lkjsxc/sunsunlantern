package io.github.lkjsxc.sunsunlantern.mixin;

import io.github.lkjsxc.sunsunlantern.LanternClient;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientLevel.class)
abstract class ClientLevelMixin {
    // Level dispatches this for server-verified changes as well as local predictions.
    @Inject(method = "setBlocksDirty", at = @At("RETURN"))
    private void lantern$onBlockChanged(BlockPos pos, BlockState before, BlockState after, CallbackInfo callback) {
        LanternClient.blockChanged((ClientLevel) (Object) this, pos, before, after);
    }
}
