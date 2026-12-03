package io.github.lkjsxc.sunsunlanthanum.mixin;

import io.github.lkjsxc.sunsunlanthanum.LanthanumClient;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ClientLevel.class)
abstract class ClientLevelMixin {
    @Inject(method = "setBlock", at = @At("RETURN"))
    private void lanthanum$onBlockChanged(BlockPos pos, BlockState state, int flags, int recursionLimit,
                                           CallbackInfoReturnable<Boolean> callback) {
        if (callback.getReturnValueZ()) {
            LanthanumClient.blockChanged((ClientLevel) (Object) this, pos);
        }
    }
}
