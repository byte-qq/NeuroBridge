package com.neurobridge.combat;

final class WeaponChoice {
    private WeaponChoice() {}

    static int best(double[] damage, int current) {
        int best = current;
        for (int i = 0; i < damage.length; i++) {
            if (damage[i] > damage[best]) best = i;
        }
        return best;
    }
}
