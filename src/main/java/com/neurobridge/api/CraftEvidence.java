package com.neurobridge.api;

import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/** Sample on the game thread. An interrupted session cannot supply even a missing-items hint. */
record CraftEvidence<T>(String interruption, int have, T missing) {
    // A diagnostic can update inventory witnesses only. Never recapture recipes on failure.
    static CraftSnapshot reuse(Supplier<String> live, BooleanSupplier sameUnlocks,
                               Runnable pinInventory, Supplier<CraftSnapshot> snapshot) {
        if (!sameUnlocks.getAsBoolean() || live.get() != null) return null;
        pinInventory.run();
        return live.get() == null ? snapshot.get() : null;
    }

    static <T> CraftEvidence<T> sample(String problem, int lastConfirmed, int target,
                                       IntSupplier count, IntFunction<T> replan) {
        if (problem != null) return new CraftEvidence<>(problem, lastConfirmed, null);
        int have = count.getAsInt();
        if (replan == null || target <= have) return new CraftEvidence<>(null, have, null);
        try {
            return new CraftEvidence<>(null, have, replan.apply(target - have));
        } catch (RuntimeException unavailable) {
            // The count was already confirmed. Losing an optional hint must not roll it back.
            return new CraftEvidence<>("diagnostic_interrupted", have, null);
        }
    }
}
