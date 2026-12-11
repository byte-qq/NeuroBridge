package com.neurobridge.mcp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.neurobridge.api.ApiFailure;

import java.util.List;

/**
 * The MCP tool catalog.
 *
 * <p>It is built once and never varies: a client may cache the list as a prefix, and any change to
 * it - even hiding a tool that is useless right now - invalidates that cache for the whole session.
 * Definitions are kept terse because every client pays for them on every request; the README carries
 * the long form.
 */
final class ToolCatalog {

    static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private ToolCatalog() {}

    /** Tools that replaced a family of single-verb tools with one selector argument. */
    private enum ToolGroup {
        COMBAT("combat", "mode", "on", "off", "advisory"),
        BARITONE("baritone/control", "action", "stop", "pause", "resume"),
        SIMULATE("simulate", "action", "click", "mouseDrag", "scroll", "pressKey", "hotkey", "typeText", "pasteText"),
        GUI("gui", "action", "openInventory", "close", "enumerateWidgets", "clickButton", "selectListItem"),
        STORAGE("storage", "action", "scan", "find"),
        TASK("task", "action", "get", "save", "clear"),
        SMELT("procedure/smeltIron", "action", "start", "status", "advance", "reconcile"),
        COLLECT("procedure/collect", "action", "start", "status", "advance", "reconcile"),
        FISHING("player/fish", "action", "start", "status", "cancel", "watch");

        final String name;
        final String selector;
        final List<String> choices;

        ToolGroup(String name, String selector, String... choices) {
            this.name = name;
            this.selector = selector;
            this.choices = List.of(choices);
        }

        /** Internal handler name for one choice, which is what the dispatcher switches on. */
        String verb(String choice) {
            return (this == BARITONE ? "baritone" : name) + "/" + choice;
        }

        JsonObject definition(String description, PropSpec... fields) {
            PropSpec[] props = new PropSpec[fields.length + 1];
            props[0] = prop(selector, "string", true);
            System.arraycopy(fields, 0, props, 1, fields.length);
            JsonObject input = schema(props);
            input.getAsJsonObject("properties").getAsJsonObject(selector)
                    .add("enum", GSON.toJsonTree(choices));
            return tool(name, description, input);
        }
    }

    /**
     * The handler name for a call: a grouped tool is expanded to the verb the dispatcher knows.
     * Everything else is returned unchanged, so the caller can tell an unknown name apart.
     */
    static String resolveToolName(String name, JsonObject args) {
        for (ToolGroup group : ToolGroup.values()) {
            if (!group.name.equals(name)) continue;
            if (args == null || !args.has(group.selector)) {
                throw new ApiFailure("invalid_argument", "missing required parameter '" + group.selector + "'");
            }
            String choice = args.get(group.selector).getAsString();
            if (!group.choices.contains(choice)) {
                throw new ApiFailure("invalid_argument",
                        group.selector + " must be one of " + group.choices);
            }
            return group.verb(choice);
        }
        return name;
    }

    static JsonArray build() {
        JsonArray t = new JsonArray();
        t.add(tool("script/eval", "Run JS (mc.*, mc.build.*, br.*).", schema(prop("code", "string", true))));
        t.add(tool("script/evalAsync", "Start async JS.", schema(prop("code", "string", true))));
        t.add(tool("script/status", "Result, logs, telemetry.", schema(
                prop("compactTelemetry", "boolean", false), prop("warningAfter", "string", false),
                prop("fullResult", "boolean", false, "", false))));
        t.add(tool("script/watch", "Wait for script or trigger.", schema(
                prop("timeoutSeconds", "number", false, "", 30),
                prop("stallSeconds", "number", false, "0 disables", 5),
                prop("watchWarnings", "boolean", false, "", true),
                prop("watchDamage", "boolean", false, ">=2 HP", false), prop("compactTelemetry", "boolean", false),
                prop("warningAfter", "string", false))));
        t.add(tool("script/abort", "Abort script.", schema()));
        t.add(tool("status", "Player, threats, items, guard, chat.", schema(prop("chatAfterId", "string", false))));
        t.add(tool("health", "Client, guard, chat.", schema(prop("chatAfterId", "string", false))));
        t.add(tool("chat/read", "Latest 3 by default; use olderAfterId for earlier messages.", schema(
                prop("afterId", "string", false), prop("limit", "integer", false, "1-50; default 3"),
                prop("maxTextChars", "integer", false, "Page message text, 4096-204800"))));
        JsonObject screenshot = schema(
                prop("grid", "boolean", false),
                prop("maxWidth", "integer", false),
                prop("maxHeight", "integer", false),
                prop("format", "string", false, "image|base64|jpeg"),
                prop("lookAt", "array", false, "Aim at world [x,y,z]."));
        JsonObject lookAt = screenshot.getAsJsonObject("properties").getAsJsonObject("lookAt");
        JsonObject coordinate = new JsonObject();
        coordinate.addProperty("type", "number");
        lookAt.add("items", coordinate);
        lookAt.addProperty("minItems", 3);
        lookAt.addProperty("maxItems", 3);
        t.add(tool("gui/screenshot", "Screenshot.", screenshot));
        t.add(tool("wait", "Sleep.", schema(prop("seconds", "number", false))));
        t.add(tool("player/eat", "Eat; restore slot.", schema(
                prop("item", "string", false, "ID/name/slot 0-35"),
                prop("allowPullFromInv", "boolean", false, "", true))));
        t.add(tool("player/sleep", "Sleep in bed.", schema(
                prop("radius", "integer", false, "", 32),
                prop("walk", "boolean", false, "", true))));
        t.add(tool("player/attackHostile", "Melee hostile.", schema(
                prop("range", "number", false, "", 4.2))));
        t.add(tool("inv/refill", "Refill hotbar.", schema(
                prop("slot", "integer", true, "0-8"),
                prop("item", "string", false, "ID or current"))));
        t.add(tool("baritone/goto", "Walk to block and report arrival.", schema(
                prop("x", "integer", true),
                prop("y", "integer", true),
                prop("z", "integer", true),
                prop("radius", "integer", false, "", 2),
                prop("timeoutSeconds", "number", false, "Below eval timeout", 60),
                prop("stallSeconds", "number", false, "0 disables", 5),
                prop("keepRunning", "boolean", false, "", false))));
        t.add(tool("baritone/status", "Process, state, ETA, warnings.", schema()));
        t.add(tool("baritone/command", "Dispatch; report acceptance.", schema(
                prop("command", "string", true, "Omit #"))));
        t.add(tool("baritone/watch", "Wait for exit, failure, pause or timeout.", schema(
                prop("timeoutSeconds", "number", false, "Below eval timeout", 60))));
        t.add(tool("world/snapshot", "Player, mobs, stations, items.", schema()));
        t.add(tool("world/checkpoint/save", "Save point; XYZ together or player block.", schema(
                prop("name", "string", true),
                prop("x", "integer", false),
                prop("y", "integer", false),
                prop("z", "integer", false),
                prop("note", "string", false))));
        t.add(tool("world/checkpoints", "List saved points in this world.", schema()));
        t.add(tool("container/countItem", "Count item ID in open chest.", schema(
                prop("item", "string", true))));
        t.add(tool("container/takeItem", "Take item ID from open chest.", schema(
                prop("item", "string", true), prop("count", "integer", true))));
        JsonObject storage = ToolGroup.STORAGE.definition("Scan/find supplies.",
                prop("radius", "integer", false), prop("item", "string", false),
                prop("items", "array", false), prop("limit", "integer", false), prop("compact", "boolean", false));
        JsonObject itemList = storage.getAsJsonObject("inputSchema").getAsJsonObject("properties").getAsJsonObject("items");
        JsonObject itemType = new JsonObject();
        itemType.addProperty("type", "string");
        itemList.add("items", itemType);
        itemList.addProperty("maxItems", StorageQuery.MAX_ITEMS);
        t.add(storage);
        t.add(ToolGroup.SMELT.definition("Checkpointed iron smelting. Reconcile checks pending transfers without moving items.",
                prop("runId", "string", true, "Stable UUID per run"),
                prop("source", "object", false, "XYZ chest/barrel"),
                prop("furnace", "object", false, "XYZ furnace"),
                prop("destination", "object", false, "XYZ chest/barrel"),
                prop("count", "integer", false, "Raw iron, 1-64"),
                prop("waitSeconds", "integer", false, "Advance wait, 1-15s")));
        JsonObject collect = ToolGroup.COLLECT.definition("Collect items from nearby containers using saved checkpoints.",
                prop("runId", "string", true, "Stable UUID per run"),
                prop("steps", "array", false, "Ordered item, count and source XYZ"),
                prop("maxTransfers", "integer", false, "Transfers per advance, 1-32"));
        JsonObject stepType = new JsonObject();
        stepType.addProperty("type", "object");
        collect.getAsJsonObject("inputSchema").getAsJsonObject("properties").getAsJsonObject("steps").add("items", stepType);
        t.add(collect);
        t.add(ToolGroup.TASK.definition("Task memory.",
                prop("goal", "string", false), prop("done", "string", false),
                prop("next", "string", false), prop("checkpoint", "string", false)));
        t.add(tool("inv/craftRecipe", "Craft via book or grid.", schema(
                prop("item", "string", true),
                prop("count", "integer", false, "", 1),
                prop("autoIntermediate", "boolean", false, "Craft planks/sticks", false))));
        t.add(tool("inv/furnaceLoad", "Load open furnace.", schema(
                prop("input", "string", true),
                prop("count", "integer", false, "", 1),
                prop("fuel", "string", false))));
        t.add(tool("inv/furnaceTake", "Collect output.", schema()));
        t.add(tool("inv/furnaceStatus", "Slots and progress.", schema()));
        t.add(tool("player/placeNear", "Place item nearby.", schema(
                prop("item", "string", false, "ID or held item"),
                prop("radius", "integer", false, "1-5 blocks", 3))));
        t.add(tool("player/canInteract", "Block reach and obstruction.", schema(
                prop("x", "integer", true),
                prop("y", "integer", true),
                prop("z", "integer", true))));
        t.add(tool("player/lookForward", "Level the camera.", schema()));
        t.add(ToolGroup.FISHING.definition("Fish from here with a held rod.",
                prop("item", "string", false), prop("count", "integer", false),
                prop("timeoutSeconds", "integer", false), prop("runId", "string", false),
                prop("waitSeconds", "integer", false, "Watch, 1-15s")));
        t.add(tool("combat/status", "Threats and events.", schema()));
        t.add(ToolGroup.COMBAT.definition("Set guard mode."));
        t.add(ToolGroup.BARITONE.definition("Control pathing."));
        t.add(ToolGroup.SIMULATE.definition("Mouse and keyboard.",
                prop("x", "integer", false),
                prop("y", "integer", false),
                prop("xStart", "integer", false),
                prop("yStart", "integer", false),
                prop("xEnd", "integer", false),
                prop("yEnd", "integer", false),
                prop("button", "string", false, "left|right|middle", "left"),
                prop("clicks", "number", false, "Scroll delta"),
                prop("key", "string", false),
                prop("holdSeconds", "number", false),
                prop("keys", "string", false, "Comma separated"),
                prop("text", "string", false),
                prop("pressEnter", "boolean", false, "", false)));
        t.add(ToolGroup.GUI.definition("Read or operate screen.",
                prop("compact", "boolean", false, "", false),
                prop("target", "string", false, "Button text/class or widget filter"),
                prop("widgetKind", "string", false, "button, field or slot"),
                prop("text", "string", false, "Entry substring")));
        return t;
    }

    private record PropSpec(String name, String type, boolean req, String desc, Object defaultValue) {}

    private static PropSpec prop(String name, String type, boolean req) {
        return prop(name, type, req, "");
    }

    private static PropSpec prop(String name, String type, boolean req, String desc) {
        return prop(name, type, req, desc, null);
    }

    private static PropSpec prop(String name, String type, boolean req, String desc, Object defaultValue) {
        return new PropSpec(name, type, req, desc, defaultValue);
    }

    private static JsonObject tool(String name, String desc, JsonObject inputSchema) {
        JsonObject o = new JsonObject();
        o.addProperty("name", name);
        o.addProperty("description", desc);
        o.add("inputSchema", inputSchema);
        return o;
    }

    private static JsonObject schema(PropSpec... specs) {
        JsonObject s = new JsonObject();
        s.addProperty("type", "object");
        JsonObject props = new JsonObject();
        JsonArray req = new JsonArray();
        for (PropSpec sp : specs) {
            JsonObject p = new JsonObject();
            p.addProperty("type", sp.type);
            if (!sp.desc.isEmpty()) p.addProperty("description", sp.desc);
            if (sp.defaultValue != null) p.add("default", GSON.toJsonTree(sp.defaultValue));
            props.add(sp.name, p);
            if (sp.req) req.add(sp.name);
        }
        if (!props.entrySet().isEmpty()) s.add("properties", props);
        if (req.size() > 0) s.add("required", req);
        return s;
    }
}
