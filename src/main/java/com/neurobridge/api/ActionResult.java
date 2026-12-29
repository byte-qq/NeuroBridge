package com.neurobridge.api;

import com.google.gson.JsonObject;

final class ActionResult {
    static final String OK = "";
    static final String NO_WORLD = "no_world";
    static final String CHUNK_NOT_LOADED = "chunk_not_loaded";
    static final String UNKNOWN_ID = "unknown_id";
    static final String OUT_OF_REACH = "out_of_reach";
    static final String BLOCKED = "blocked";
    static final String CONFIG_DISABLED = "config_disabled";
    static final String TIMEOUT = "timeout";
    static final String NOT_VERIFIED = "not_verified";
    static final String INVALID_ARGUMENT = "invalid_argument";

    private ActionResult() {}

    static JsonObject jsonResult(String reason, Object... payload) {
        JsonObject obj = new JsonObject();
        obj.addProperty("ok", reason.isEmpty());
        obj.addProperty("reason", reason);
        for (int i = 0; i < payload.length; i += 2) {
            String key = (String) payload[i];
            Object value = payload[i + 1];
            if (value == null || value instanceof com.google.gson.JsonElement) obj.add(key, (com.google.gson.JsonElement) value);
            else if (value instanceof Number n) obj.addProperty(key, n);
            else if (value instanceof Boolean b) obj.addProperty(key, b);
            else if (value instanceof String text) obj.addProperty(key, text);
            else throw new IllegalArgumentException("Invalid action result field: " + key);
        }
        return obj;
    }

    static String verified(boolean observed) {
        return observed ? OK : NOT_VERIFIED;
    }

    static boolean integer(Object value) {
        return value instanceof Number n && n.intValue() == n.doubleValue();
    }

    static boolean finiteNumber(Object value) {
        return value instanceof Number n && Double.isFinite(n.doubleValue());
    }
}
