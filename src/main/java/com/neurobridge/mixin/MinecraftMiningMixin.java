package com.neurobridge.mixin;

import com.neurobridge.control.PlayerController;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class MinecraftMiningMixin {
    @Inject(method = "continueAttack(Z)V", at = @At("HEAD"), cancellable = true)
    private void neurobridge$preserveScriptedMining(boolean attackHeld, CallbackInfo callback) {
        // The idle vanilla input handler would otherwise send ABORT every tick.
        if (!attackHeld && PlayerController.get().ownsBreakingInput()) callback.cancel();
    }
}
