package com.neurobridge.mixin;

import com.neurobridge.NeuroBridgeMod;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MouseHandler.class)
abstract class MouseHandlerMixin {
    // Prevent the GLFW warp itself, including when a container closes.
    @Inject(method = "grabMouse()V", at = @At("HEAD"), cancellable = true)
    private void neurobridge$keepCursorFree(CallbackInfo callback) {
        if (NeuroBridgeMod.freeCursor()) callback.cancel();
    }
}
