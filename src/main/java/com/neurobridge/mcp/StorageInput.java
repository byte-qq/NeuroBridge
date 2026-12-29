package com.neurobridge.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Pure JSON argument parsers and validators for storage MCP actions.
 * Intentionally free of Minecraft, Forge, registry, or logging dependencies.
 */
final class StorageInput {
    static final int INSPECT_DEFAULT_RADIUS = 24;
    static final int INSPECT_MAX_RADIUS = 64;
    static final int INSPECT_DEFAULT_LIMIT = 24;
    static final int INSPECT_MAX_LIMIT = 64;
    static final int INSPECT_DEFAULT_TIMEOUT = 60;
    static final int TAKE_DEFAULT_TIMEOUT = 90;
    static final int MAX_TIMEOUT = 280;
    static final int MAX_TAKE_ITEM_COUNT = 2304;
    static final int MAX_COORD_XZ = 30_000_000;
    static final int MAX_COORD_Y = 2048;

    static final Set<String> FIND_KEYS = Set.of("action", "item", "items", "limit", "compact");
    static final Set<String> INSPECT_KEYS = Set.of(
            "action", "radius", "limit", "timeout", "seconds", "walk", "summary", "x", "y", "z");
    static final Set<String> TAKE_KEYS = Set.of(
            "action", "scanId", "items", "runId", "timeout", "seconds");

    record InspectArgs(int radius, int limit, int timeout, boolean walk, boolean summary,
                       Integer x, Integer y, Integer z) {}

    record TakeArgs(String scanId, Map<String, Integer> rawItems, UUID runId, int timeout) {}

    private StorageInput() {}

    static void rejectUnknownKeys(JsonObject args, Set<String> allowed, String action) {
        if (args == null) throw new IllegalArgumentException("Arguments must be an object");
        for (String key : args.keySet()) {
            if (!allowed.contains(key)) {
                throw new IllegalArgumentException("Unexpected parameter '" + key + "' for storage " + action);
            }
        }
    }

    static void checkActionIfPresent(JsonObject args, Set<String> expectedActions, String label) {
        if (!args.has("action")) return;
        String action = requiredString(args, "action", 32);
        if (!expectedActions.contains(action)) {
            throw new IllegalArgumentException("Unexpected storage action '" + action + "' for " + label);
        }
    }

    static InspectArgs parseInspect(JsonObject args) {
        rejectUnknownKeys(args, INSPECT_KEYS, "inspect");
        checkActionIfPresent(args, Set.of("inspect", "scan"), "inspect");
        int radius = args.has("radius")
                ? exactInt(args, "radius", 1, INSPECT_MAX_RADIUS)
                : INSPECT_DEFAULT_RADIUS;
        int limit = args.has("limit")
                ? exactInt(args, "limit", 1, INSPECT_MAX_LIMIT)
                : INSPECT_DEFAULT_LIMIT;
        int timeout = parseTimeout(args, INSPECT_DEFAULT_TIMEOUT);
        boolean walk = !args.has("walk") || exactBoolean(args, "walk");
        boolean summary = args.has("summary") && exactBoolean(args, "summary");

        Integer cx = null;
        Integer cy = null;
        Integer cz = null;
        if (args.has("x") || args.has("y") || args.has("z")) {
            if (!args.has("x") || !args.has("y") || !args.has("z")) {
                throw new IllegalArgumentException("Provide x, y and z together");
            }
            cx = exactInt(args, "x", -MAX_COORD_XZ, MAX_COORD_XZ);
            cy = exactInt(args, "y", -MAX_COORD_Y, MAX_COORD_Y);
            cz = exactInt(args, "z", -MAX_COORD_XZ, MAX_COORD_XZ);
        }
        return new InspectArgs(radius, limit, timeout, walk, summary, cx, cy, cz);
    }

    static TakeArgs parseTake(JsonObject args) {
        rejectUnknownKeys(args, TAKE_KEYS, "take");
        checkActionIfPresent(args, Set.of("take"), "take");
        String scanId = requiredString(args, "scanId", 32);
        Map<String, Integer> rawItems = parseTakeRawItems(args);
        UUID runId = null;
        if (args.has("runId") && !args.get("runId").isJsonNull()) {
            String rawUuid = requiredString(args, "runId", 36);
            try {
                runId = UUID.fromString(rawUuid);
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("runId must be a UUID");
            }
        }
        int timeout = parseTimeout(args, TAKE_DEFAULT_TIMEOUT);
        return new TakeArgs(scanId, rawItems, runId, timeout);
    }

    static Map<String, Integer> parseTakeRawItems(JsonObject args) {
        if (!args.has("items") || !args.get("items").isJsonObject()) {
            throw new IllegalArgumentException("Expected items object");
        }
        JsonObject raw = args.getAsJsonObject("items");
        if (raw.size() == 0 || raw.size() > StorageQuery.MAX_ITEMS) {
            throw new IllegalArgumentException("Expected 1-" + StorageQuery.MAX_ITEMS + " items");
        }
        Map<String, Integer> out = new LinkedHashMap<>();
        for (var entry : raw.entrySet()) {
            String key = nonEmptyText(entry.getKey(), "item ID", 160);
            int count = exactIntValue(entry.getValue(), "item count", 1, MAX_TAKE_ITEM_COUNT);
            out.merge(key, count, Integer::sum);
        }
        return Map.copyOf(out);
    }

    static boolean parseCompact(JsonObject args) {
        if (!args.has("compact")) return false;
        return exactBoolean(args, "compact");
    }

    private static int parseTimeout(JsonObject args, int defaultSeconds) {
        Integer timeout = args.has("timeout") ? exactInt(args, "timeout", 1, MAX_TIMEOUT) : null;
        Integer seconds = args.has("seconds") ? exactInt(args, "seconds", 1, MAX_TIMEOUT) : null;
        return timeout != null ? timeout : (seconds != null ? seconds : defaultSeconds);
    }

    static String requiredString(JsonObject args, String key, int maxLen) {
        JsonElement value = args.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException(key + " must be a string");
        }
        return nonEmptyText(value.getAsString(), key, maxLen);
    }

    static String nonEmptyText(String raw, String label, int maxLen) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(label + " cannot be empty");
        }
        String trimmed = raw.strip();
        if (trimmed.length() > maxLen) {
            throw new IllegalArgumentException(label + " exceeds " + maxLen + " characters");
        }
        return trimmed;
    }

    static boolean exactBoolean(JsonObject args, String key) {
        JsonElement el = args.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException(key + " must be a boolean");
        }
        return el.getAsBoolean();
    }

    static int exactInt(JsonObject args, String key, int min, int max) {
        return exactIntValue(args.get(key), key, min, max);
    }

    static int exactIntValue(JsonElement el, String label, int min, int max) {
        if (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) {
            try {
                if (Double.isFinite(el.getAsDouble())) {
                    int value = el.getAsBigDecimal().intValueExact();
                    if (value >= min && value <= max) return value;
                }
            } catch (ArithmeticException | NumberFormatException ignored) {}
        }
        throw new IllegalArgumentException(label + " must be an integer from " + min + " to " + max);
    }
}
