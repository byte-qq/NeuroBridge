package com.neurobridge.mcp;

import com.google.gson.JsonElement;

record ScreenshotTarget(double x, double y, double z) {
    static ScreenshotTarget parse(JsonElement value) {
        if (value == null) return null;
        if (!value.isJsonArray() || value.getAsJsonArray().size() != 3) throw invalid();
        var xyz = value.getAsJsonArray();
        return new ScreenshotTarget(coordinate(xyz.get(0)), coordinate(xyz.get(1)), coordinate(xyz.get(2)));
    }

    private static double coordinate(JsonElement value) {
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) throw invalid();
        double result = value.getAsDouble();
        if (!Double.isFinite(result)) throw invalid();
        return result;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("lookAt must be an array of three finite world coordinates [x, y, z].");
    }

    Angles from(double originX, double originY, double originZ, float fallbackYaw) {
        double dx = x - originX;
        double dy = y - originY;
        double dz = z - originZ;
        if (dx == 0 && dy == 0 && dz == 0) {
            throw new IllegalArgumentException("lookAt must differ from the camera position.");
        }
        double horizontal = Math.hypot(dx, dz);
        float yaw = horizontal == 0 ? fallbackYaw : (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, horizontal));
        return new Angles(yaw, pitch);
    }

    record Angles(float yaw, float pitch) {}
}
