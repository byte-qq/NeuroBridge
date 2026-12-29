package com.neurobridge.mixin;

import com.neurobridge.mcp.StorageObserver;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
abstract class StorageMenuMixin {
    private boolean neurobridge$current() {
        var mc = Minecraft.getInstance();
        return mc.isSameThread() && mc.getConnection() == (Object) this;
    }

    @Inject(method = "handleOpenScreen", at = @At("HEAD"))
    private void neurobridge$beforeOpen(ClientboundOpenScreenPacket packet, CallbackInfo callback) {
        if (neurobridge$current()) StorageObserver.beforeOpen();
    }

    @Inject(method = "handleOpenScreen", at = @At("RETURN"))
    private void neurobridge$open(ClientboundOpenScreenPacket packet, CallbackInfo callback) {
        if (neurobridge$current()) StorageObserver.opened(packet);
    }

    @Inject(method = "handleContainerContent", at = @At("RETURN"))
    private void neurobridge$content(ClientboundContainerSetContentPacket packet, CallbackInfo callback) {
        if (neurobridge$current()) StorageObserver.content(packet);
    }

    @Inject(method = "handleBlockChangedAck", at = @At("RETURN"))
    private void neurobridge$ack(ClientboundBlockChangedAckPacket packet, CallbackInfo callback) {
        if (neurobridge$current()) StorageObserver.acknowledge(packet.sequence());
    }

    // HEAD can run first on Netty. Record only the game-thread dispatch, before Forge Clone.
    @Inject(method = "handleRespawn", at = @At("HEAD"))
    private void neurobridge$respawn(ClientboundRespawnPacket packet, CallbackInfo callback) {
        if (neurobridge$current()) ScriptEngine.get().beforeRespawn(packet);
    }
}
