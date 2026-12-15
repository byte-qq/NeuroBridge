package com.neurobridge.api;

public final class BatchFuel {
    // SmokerBlockEntity and BlastFurnaceBlockEntity halve Forge's burn time per item.
    static int duration(int forgeTicks, boolean fast) {
        return fast ? forgeTicks / 2 : forgeTicks;
    }

    // Use whole items only. Menu flames are scaled, so never credit unverified burn ticks.
    public static int required(int count, int cook, int stored, int burn) {
        long need = (long) count * cook - stored;
        if (need <= 0) return 0;
        if (burn <= 0 || need > (long)burn * 64) return -1;
        return (int)((need + burn - 1) / burn);
    }
}
