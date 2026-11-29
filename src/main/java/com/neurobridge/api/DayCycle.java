package com.neurobridge.api;

public final class DayCycle {
    private static final int DAY_LENGTH = 24_000;

    private DayCycle() {}

    static int timeOfDay(long dayTime) {
        return Math.floorMod(dayTime, DAY_LENGTH);
    }

    public static boolean isDay(long dayTime) {
        return "day".equals(phase(dayTime));
    }

    static int skyDarkening(float angle, float rain, float thunder) {
        double sun = Math.max(0, Math.min(1, Math.cos(angle * Math.PI * 2) * 2 + 0.2));
        sun *= 1 - rain * 5.0 / 16;
        sun *= 1 - thunder * 5.0 / 16;
        return (int) ((1 - sun) * 11);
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
