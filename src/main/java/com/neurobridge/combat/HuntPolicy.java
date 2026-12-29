package com.neurobridge.combat;

final class HuntPolicy {
    private HuntPolicy() {}

    static int radius(double slider) {
        return 4 + (int)Math.round(28 * Math.max(0, Math.min(1, slider)));
    }

    static boolean accepts(boolean all, boolean enemy, double distanceSquared, int radius) {
        return (all || enemy) && distanceSquared <= radius * radius;
    }
}
