package com.neurobridge.mixin;

import com.neurobridge.script.BaritoneBridge;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(MultiPlayerGameMode.class)
abstract class GrassMiningMixin {
    @Inject(method = {"startDestroyBlock", "continueDestroyBlock"}, at = @At("HEAD"), cancellable = true)
    private void neurobridge$grassOnly(BlockPos pos, Direction face, CallbackInfoReturnable<Boolean> result) {
        if (!BaritoneBridge.allowGrassBreak(pos)) result.setReturnValue(false);
    }
}
