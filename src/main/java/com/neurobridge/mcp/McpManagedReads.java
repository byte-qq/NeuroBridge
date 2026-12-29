package com.neurobridge.mcp;

import com.google.gson.JsonObject;

import java.util.function.Supplier;

/**
 * Narrow helpers for the two read-only MCP tools moved onto ScriptEngine.action():
 * inv/furnaceStatus and player/canInteract.
 *
 * Preserves existing validation order, Gson getAsInt() coordinate conversion, and explicit JSON nulls
 * via JsonObject.toString() (McpServer.GSON omits JsonNull entries).
 */
final class McpManagedReads {
    @FunctionalInterface
    interface Runner {
        JsonObject run(String name, Supplier<JsonObject> work) throws Exception;
    }

    private McpManagedReads() {}

    static Object[] canInteractCoords(JsonObject args) {
        if (!args.has("x") || !args.has("y") || !args.has("z")) {
            throw new IllegalArgumentException("player/canInteract requires x, y and z.");
        }
        return new Object[]{args.get("x").getAsInt(), args.get("y").getAsInt(), args.get("z").getAsInt()};
    }

    static String furnaceStatus(Runner runner, Supplier<JsonObject> work) throws Exception {
        return runner.run("inv.furnaceStatus", work).toString();
    }

    static String canInteract(Runner runner, Supplier<JsonObject> work) throws Exception {
        return runner.run("player.canInteract", work).toString();
    }
}
