package com.neurobridge.mixin;

import com.neurobridge.mcp.StorageObserver;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Captures the last safely observable state of an already-confirmed chest menu before
 * {@code LocalPlayer.clientSideCloseContainer()} clears {@code player.containerMenu}
 * and closes the screen. Covers ESC/inventory close, scripted close, portal close,
 * and server-initiated {@code ClientboundContainerClosePacket}.
 */
@Mixin(LocalPlayer.class)
abstract class StorageCloseMixin {
    @Inject(method = "clientSideCloseContainer", at = @At("HEAD"))
    private void neurobridge$beforeClose(CallbackInfo callback) {
        var mc = Minecraft.getInstance();
        if (mc.isSameThread() && mc.player == (Object) this) {
            StorageObserver.beforeClose();
        }
    }
}
