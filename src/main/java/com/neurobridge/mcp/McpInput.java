package com.neurobridge.mcp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.function.BiPredicate;

/**
 * Pure JSON input validators for MCP tools that do not depend on client/logging initialization.
 */
final class McpInput {
    private static final Gson JS_GSON = new GsonBuilder().disableHtmlEscaping().create();

    private McpInput() {}

    record GotoArgs(int x, int y, int z, int radius, double timeoutSeconds, double stallSeconds, boolean keepRunning) {}

    record ScrollArgs(double clicks, Integer x, Integer y) {}

    record ScriptWatch(long timeoutMs, long stallMs) {}

    record RefillArgs(int slot, String item, String expectedId, boolean exchange) {}

    static ScriptWatch scriptWatch(JsonObject args) {
        double timeout = seconds(args, "timeoutSeconds", 30, 0.2, 120);
        double stall = seconds(args, "stallSeconds", 5, 0, 120);
        return new ScriptWatch((long) (timeout * 1000), (long) (stall * 1000));
    }

    static double baritoneWatch(JsonObject args, int evalLimit) {
        double timeout = seconds(args, "timeoutSeconds", 60, 1, 600);
        if (timeout >= Math.max(1, evalLimit)) {
            throw new IllegalArgumentException("timeoutSeconds (" + timeout
                    + ") must stay below mcpEvalTimeoutSeconds (" + evalLimit
                    + ") in config/neurobridge.json, otherwise the MCP eval aborts the watch first.");
        }
        return timeout;
    }

    static int fishWait(JsonObject args) {
        return args.has("waitSeconds") ? exactInteger(args, "waitSeconds", 1, 15) : 10;
    }

    static double seconds(JsonObject args, String key, double fallback, double min, double max) {
        double value = args.has(key) ? finiteNumber(args, key) : fallback;
        if (value < min || value > max) throw new IllegalArgumentException(key + " must be between " + min + " and " + max);
        return value;
    }

    static GotoArgs parseGotoArgs(JsonObject args, int mcpEvalTimeoutSeconds) {
        if (!args.has("x") || !args.has("y") || !args.has("z")) {
            throw new IllegalArgumentException("baritone/goto requires x, y and z.");
        }
        int x = exactInteger(args, "x", Integer.MIN_VALUE, Integer.MAX_VALUE);
        int y = exactInteger(args, "y", Integer.MIN_VALUE, Integer.MAX_VALUE);
        int z = exactInteger(args, "z", Integer.MIN_VALUE, Integer.MAX_VALUE);
        int radius = args.has("radius") ? exactInteger(args, "radius", 0, Integer.MAX_VALUE) : 2;
        double timeoutSec = args.has("timeoutSeconds") ? finiteNumber(args, "timeoutSeconds") : 60.0;
        double stallSec = args.has("stallSeconds") ? finiteNumber(args, "stallSeconds") : 5.0;
        boolean keepRunning = optionalBoolean(args, "keepRunning");
        if (timeoutSec < 1 || timeoutSec > 600) {
            throw new IllegalArgumentException("timeoutSeconds must be between 1 and 600.");
        }
        if (stallSec < 0) throw new IllegalArgumentException("stallSeconds must be 0 or greater.");
        int evalLimit = Math.max(1, mcpEvalTimeoutSeconds);
        if (timeoutSec >= evalLimit) {
            throw new IllegalArgumentException("timeoutSeconds (" + timeoutSec
                    + ") must stay below mcpEvalTimeoutSeconds (" + evalLimit
                    + ") in config/neurobridge.json, otherwise the MCP eval aborts the path first."
                    + " Raise the config value, or use script/evalAsync with script/watch for longer routes.");
        }
        return new GotoArgs(x, y, z, radius, timeoutSec, stallSec, keepRunning);
    }

    static ScrollArgs parseScrollArgs(JsonObject args, BiPredicate<Integer, Integer> validPixel) {
        double clicks = finiteNumber(args, "clicks");
        boolean hasX = args.has("x");
        boolean hasY = args.has("y");
        if (hasX != hasY) {
            throw new IllegalArgumentException("simulate/scroll requires x and y together or neither.");
        }
        if (!hasX) return new ScrollArgs(clicks, null, null);
        int x = exactInteger(args, "x", 0, Integer.MAX_VALUE);
        int y = exactInteger(args, "y", 0, Integer.MAX_VALUE);
        if (!validPixel.test(x, y)) {
            throw new IllegalArgumentException("Scroll coordinates are outside the framebuffer.");
        }
        return new ScrollArgs(clicks, x, y);
    }

    static RefillArgs parseRefillArgs(JsonObject args) {
        if (!args.has("slot")) {
            throw new IllegalArgumentException("inv/refill requires slot (0..8).");
        }
        int slot = exactInteger(args, "slot", 0, 8);
        String item = null;
        if (args.has("item")) {
            item = stringField(args, "item");
            if (item.trim().isEmpty()) {
                throw new IllegalArgumentException("item must be a non-empty string.");
            }
        }
        String expectedId = args.has("expectedId") ? stringField(args, "expectedId") : null;
        boolean exchange = optionalBoolean(args, "exchange");
        if (exchange && (item == null || expectedId == null)) {
            throw new IllegalArgumentException("exchange=true requires explicit item and expectedId.");
        }
        return new RefillArgs(slot, item, expectedId, exchange);
    }

    static String refillCall(RefillArgs args) {
        String itemJs = args.item() == null ? "null" : jsString(args.item());
        if (args.expectedId() == null) {
            return "mc.inv.refillSlot(" + args.slot() + ", " + itemJs + ")";
        }
        String expectedJs = jsString(args.expectedId());
        if (!args.exchange()) {
            return "mc.inv.refillSlot(" + args.slot() + ", " + itemJs + ", " + expectedJs + ")";
        }
        return "mc.inv.refillSlot(" + args.slot() + ", " + itemJs + ", " + expectedJs + ", true)";
    }

    private static String jsString(String value) {
        return JS_GSON.toJson(value).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
    }

    private static String stringField(JsonObject args, String name) {
        JsonElement value = args.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException(name + " must be a string.");
        }
        return value.getAsString();
    }

    static int exactInteger(JsonObject args, String name, int min, int max) {
        JsonElement value = args.get(name);
        if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try {
                if (Double.isFinite(value.getAsDouble())) {
                    int n = value.getAsBigDecimal().intValueExact();
                    if (n >= min && n <= max) return n;
                }
            } catch (ArithmeticException | NumberFormatException ignored) {}
        }
        throw new IllegalArgumentException(name + " must be an integer from " + min + " to " + max + ".");
    }

    static double finiteNumber(JsonObject args, String name) {
        JsonElement value = args.get(name);
        if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try {
                double n = value.getAsDouble();
                if (Double.isFinite(n)) return n == 0.0 ? 0.0 : n;
            } catch (NumberFormatException ignored) {}
        }
        throw new IllegalArgumentException(name + " must be a finite number.");
    }

    private static boolean optionalBoolean(JsonObject args, String name) {
        if (!args.has(name)) return false;
        JsonElement value = args.get(name);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException(name + " must be a boolean.");
        }
        return value.getAsBoolean();
    }
}
