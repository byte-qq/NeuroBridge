package com.neurobridge.api;

public final class DayCycle {
    private static final int DAY_LENGTH = 24_000;

    private DayCycle() {}

    public static int timeOfDay(long dayTime) {
        return Math.floorMod(dayTime, DAY_LENGTH);
    }

    public static boolean isDay(long dayTime) {
        return "day".equals(phase(dayTime));
    }

    /**
     * Vanilla's sky darkening in {@code 0..11} for a sun angle in {@code 0..1}, rain and thunder in
     * {@code 0..1}. Copied from {@code Level#updateSkyBrightness} so a reported light level matches
     * what the game itself would use: the sun term is clamped to its two shoulder values, not
     * rescaled, which is what makes dusk land at 5 rather than 8.
     */
    static int skyDarkening(float angle, float rain, float thunder) {
        double sun = 0.5D + 2.0D * Math.max(-0.25D, Math.min(0.25D, Math.cos(angle * Math.PI * 2.0D)));
        sun *= 1.0D - rain * 5.0D / 16.0D;
        sun *= 1.0D - thunder * 5.0D / 16.0D;
        return (int) ((1.0D - sun) * 11.0D);
    }

    static String phase(long dayTime) {
        int time = timeOfDay(dayTime);
        if (time < 12_000) return "day";
        if (time < 13_000) return "sunset";
        if (time < 23_000) return "night";
        return "sunrise";
    }

    static boolean isSleepTime(long dayTime, boolean thundering) {
        int time = timeOfDay(dayTime);
        return thundering || (time >= 12_542 && time < 23_460);
    }

    static boolean reachedMorning(long before, long after) {
        return Math.floorDiv(after, DAY_LENGTH) > Math.floorDiv(before, DAY_LENGTH) && timeOfDay(after) < 1_000;
    }
}
