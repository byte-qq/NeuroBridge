package com.neurobridge.api;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;

/** Client thread only. Callers own the level and chunk checks. A clear key does not imply success. */
public final class BlockPrediction {
    private BlockPrediction() {}

    public static boolean isPending(ClientLevel level, BlockPos pos) {
        return isPending(level, pos.getX(), pos.getY(), pos.getZ());
    }

    static boolean isPending(ClientLevel level, int x, int y, int z) {
        return level.getBlockStatePredictionHandler().serverVerifiedStates.containsKey(BlockPos.asLong(x, y, z));
    }
}
