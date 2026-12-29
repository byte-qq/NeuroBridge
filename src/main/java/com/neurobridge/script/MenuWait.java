package com.neurobridge.script;

import java.util.function.Supplier;

final class MenuWait {
    private MenuWait() {}

    /** A null sample is pending. Cancellation exceptions must propagate to owned cleanup. */
    static String await(int ticks, Supplier<String> sample, Runnable nextTick) {
        for (int i = 0; i <= ticks; i++) {
            String result = sample.get();
            if (result != null) return result;
            if (i < ticks) nextTick.run();
        }
        return "open_timeout";
    }
}
