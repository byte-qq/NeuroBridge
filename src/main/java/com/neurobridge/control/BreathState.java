package com.neurobridge.control;

/** Tick policy kept independent of the client. Never latch a movement key. */
final class BreathState {
    boolean active;
    String reason = "idle";
    private int manualTicks, breathingTicks, lastAir;

    void manual() {
        manualTicks = 40;
        if (active) stop("manual_input");
    }

    void stop(String why) {
        active = false;
        reason = why;
        breathingTicks = 0;
    }

    void tick(boolean submerged, int air, int maximum) {
        if (manualTicks > 0) {
            manualTicks--;
            return;
        }
        if (!active && submerged && air <= Math.min(180, maximum * 3 / 5)) {
            active = true;
            reason = "low_air";
            lastAir = air;
        }
        if (!active) return;
        if (submerged) {
            breathingTicks = 0;
        } else if (air >= maximum || air > lastAir) {
            if (++breathingTicks >= 3) stop("breathing_restored");
        } else breathingTicks = 0;
        lastAir = air;
    }
}
