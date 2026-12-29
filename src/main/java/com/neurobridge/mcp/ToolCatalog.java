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

    static String hash() {
        try {
            var bytes=GSON.toJson(build()).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    public static void main(String[] args) throws java.io.IOException {
        var path=java.nio.file.Path.of(args[0]);
        java.nio.file.Files.createDirectories(path.getParent());
        java.nio.file.Files.writeString(path,GSON.toJson(build()));
    }

    /** Tools that replaced a family of single-verb tools with one selector argument. */
    private enum ToolGroup {
        COMBAT("combat", "mode", "on", "off", "advisory"),
        BARITONE("baritone/control", "action", "stop", "pause", "resume"),
        SIMULATE("simulate", "action", "click", "mouseDrag", "scroll", "pressKey", "hotkey", "typeText", "pasteText"),
        GUI("gui", "action", "openInventory", "close", "enumerateWidgets", "clickButton", "selectListItem"),
        STORAGE("storage", "action", "scan", "find", "inspect", "take"),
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
            var rawChoice = args.get(group.selector);
            if (!rawChoice.isJsonPrimitive() || !rawChoice.getAsJsonPrimitive().isString()) {
                throw new ApiFailure("invalid_argument",
                        group.selector + " must be one of " + group.choices);
            }
            String choice = rawChoice.getAsString();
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
        t.add(tool("script/library","start/list/info/source/save/patch/rollback/run/runAsync/play/playAsync/places/region. playAsync route|boat|travel|build|fit|farm|iron. travel data.args.home=[x,y,z] or $point:name.",schema(
                prop("action","string",true),prop("name","string",false),prop("data","object",false))));
        t.add(tool("script/eval", "JS (mc.*, br.*).", schema(prop("code", "string", true))));
        t.add(tool("script/evalAsync", "Start JS once. Track startedAtMs via script/watch.", schema(prop("code", "string", true))));
        t.add(tool("script/status", "Last script state. Use fullResult for truncated output.", schema(prop("since","string",false),
                prop("compactTelemetry", "boolean", false), prop("warningAfter", "string", false),
                prop("fullResult", "boolean", false, "", false))));
        t.add(tool("script/watch", "Wait for completion or stop. Check startedAtMs and lastResult.", schema(prop("since","string",false),
                prop("timeoutSeconds", "number", false, "", 30),
                prop("stallSeconds", "number", false, "0 disables", 5),
                prop("watchWarnings", "boolean", false, "", true), prop("summary","boolean",false),
                prop("watchDamage", "boolean", false, ">=2 HP", false), prop("compactTelemetry", "boolean", false),
                prop("warningAfter", "string", false))));
        t.add(tool("script/abort", "Cancel startedAtMs or current if omitted.", schema(prop("startedAtMs","integer",false))));
        JsonObject flow = tool("procedure/flow", "run/status/resume/reconcile/retryScript/cancel UUID; plan/wait/verify", schema(
                prop("action", "string", true), prop("runId", "string", false),
                prop("steps", "array", false, "goto|mine_exit|visit|collect|craft|take|wait|verify|script|gather(item gain/until|block count)|travel|smelt|store"),
                prop("delta","string",false), prop("goal", "object", false, "items,position,idle,event,anyOf,allOf"),
                prop("timeout", "integer", false)));
        flow.getAsJsonObject("inputSchema").getAsJsonObject("properties").getAsJsonObject("steps")
                .add("items", GSON.fromJson("{\"type\":\"object\"}", JsonObject.class));
        t.add(flow);
        t.add(tool("status", "Vitals/chat", schema(prop("chatAfterId", "string", false),
                prop("fields", "string", false), prop("since", "string", false))));
        JsonObject stateTool = tool("player/state", "Single-tick snapshot: pos, hp, hunger, selectedSlot, mainHand, offhand, freeSlots, screen, control.", schema(
                prop("items", "array", false, "Up to 32 item IDs for counts and slots"),
                prop("allSlots", "boolean", false, "Include full slot layout", false)));
        JsonObject stateItems = stateTool.getAsJsonObject("inputSchema").getAsJsonObject("properties").getAsJsonObject("items");
        JsonObject stateItemType = new JsonObject();
        stateItemType.addProperty("type", "string");
        stateItems.add("items", stateItemType);
        stateItems.addProperty("maxItems", StorageQuery.MAX_ITEMS);
        t.add(stateTool);
        t.add(tool("health", "Client.", schema(prop("since","string",false),prop("chatAfterId", "string", false))));
        t.add(tool("chat/read", "3; olderAfterId", schema(
                prop("afterId", "string", false), prop("limit", "integer", false, "1-50; default 3"),
                prop("maxTextChars", "integer", false, "4096-204800"))));
        JsonObject screenshot = schema(
                prop("grid", "boolean", false),
                prop("maxWidth", "integer", false),
                prop("maxHeight", "integer", false),
                prop("format", "string", false, "image|base64|jpeg"),
                prop("lookAt", "array", false, "World XYZ"));
        JsonObject lookAt = screenshot.getAsJsonObject("properties").getAsJsonObject("lookAt");
        JsonObject coordinate = new JsonObject();
        coordinate.addProperty("type", "number");
        lookAt.add("items", coordinate);
        lookAt.addProperty("minItems", 3);
        lookAt.addProperty("maxItems", 3);
        t.add(tool("gui/screenshot", "Screen.", screenshot));
        t.add(tool("wait", "Delay only. Prefer script/watch for running jobs.", schema(prop("seconds", "number", false))));
        t.add(tool("player/eat", "Eat.", schema(
                prop("item", "string", false, "ID/name/slot 0-35"),
                prop("allowPullFromInv", "boolean", false, "", true))));
        t.add(tool("player/sleep", "Use bed.", schema(
                prop("radius", "integer", false, "", 32),
                prop("walk", "boolean", false, "", true))));
        t.add(tool("player/attackHostile", "Melee.", schema(
                prop("range", "number", false, "", 4.2))));
        t.add(tool("inv/refill", "Refill a hotbar slot from inventory.", schema(
                prop("slot", "integer", true, "0-8"),
                prop("item", "string", false, "ID or current"),
                prop("expectedId", "string", false, "Full ID; \"\"=empty"),
                prop("exchange", "boolean", false, "Tool swap; needs item+expectedId", false))));
        t.add(tool("baritone/goto", "Raw goal. For verified dry arrival use script/library play route.", schema(
                prop("x", "integer", true),
                prop("y", "integer", true),
                prop("z", "integer", true),
                prop("radius", "integer", false, "", 2),
                prop("timeoutSeconds", "number", false, "< eval timeout", 60),
                prop("stallSeconds", "number", false, "0 disables", 5),
                prop("keepRunning", "boolean", false, "", false))));
        t.add(tool("baritone/status", "Navigation state, pause and ETA.", schema(prop("since","string",false),prop("path","boolean",false,"Goal, processes, planner, 5 nodes, obstacles",false))));
        t.add(tool("baritone/command", "Submit a command. Acceptance does not imply completion.", schema(
                prop("command", "string", true, "Omit #"))));
        t.add(tool("baritone/watch", "Wait until idle, paused or timed out.", schema(
                prop("timeoutSeconds", "number", false, "< eval timeout", 60))));
        t.add(tool("world/snapshot", "Mobs/items/stations.", schema()));
        t.add(tool("world/checkpoint/save", "Save XYZ or here.", schema(
                prop("name", "string", true),
                prop("x", "integer", false),
                prop("y", "integer", false),
                prop("z", "integer", false),
                prop("note", "string", false))));
        t.add(tool("world/checkpoints", "List points.", schema()));
        t.add(tool("container/countItem", "Count in chest.", schema(
                prop("item", "string", true))));
        t.add(tool("container/takeItem", "Take from chest.", schema(
                prop("item", "string", true), prop("count", "integer", true))));
        JsonObject storage = ToolGroup.STORAGE.definition(
                "Local/LAN. find searches remembered contents (may be stale); pass item or items[] (not both). "
                        + "inspect (alias scan) opens containers and returns scanId; summary=true omits items while preserving scanId for take (check complete and failures). "
                        + "take withdraws additional counts from scanId via {id:count} map; reuse runId to resume, never retry uncertain transfers with a new ID. Rejects cross-action fields.",
                prop("radius", "integer", false, "inspect: 1-" + StorageInput.INSPECT_MAX_RADIUS + " (def " + StorageInput.INSPECT_DEFAULT_RADIUS + ")"),
                prop("item", "string", false, "find: item ID (xor items)"),
                prop("items", "array", false, "find: 1-" + StorageQuery.MAX_ITEMS + " IDs[]; take: {id:1-" + StorageInput.MAX_TAKE_ITEM_COUNT + "} map"),
                prop("limit", "integer", false, "find: 1-" + StorageQuery.MAX_MATCHES + "; inspect: 1-" + StorageInput.INSPECT_MAX_LIMIT + " (def " + StorageInput.INSPECT_DEFAULT_LIMIT + ")"),
                prop("compact", "boolean", false, "find: group by container"),
                prop("summary", "boolean", false, "inspect: omit items, keep counts/failures"),
                prop("scanId", "string", false, "take: required scanId from inspect"),
                prop("runId", "string", false, "take: UUID to create/resume order"),
                prop("timeout", "integer", false, "1-" + StorageInput.MAX_TIMEOUT + "s (inspect 60, take 90)"),
                prop("seconds", "integer", false, "Legacy timeout alias (1-" + StorageInput.MAX_TIMEOUT + "s)"),
                prop("walk", "boolean", false, "inspect: Baritone walk (no break/place)", true),
                prop("x", "integer", false, "inspect: X (with y,z)"),
                prop("y", "integer", false, "inspect: Y (with x,z)"),
                prop("z", "integer", false, "inspect: Z (with x,y)"));
        JsonObject storageSchema = storage.getAsJsonObject("inputSchema");
        JsonObject itemList = storageSchema.getAsJsonObject("properties").getAsJsonObject("items");
        JsonArray itemTypes = new JsonArray();
        itemTypes.add("array");
        itemTypes.add("object");
        itemList.add("type", itemTypes);
        JsonObject itemType = new JsonObject();
        itemType.addProperty("type", "string");
        itemList.add("items", itemType);
        itemList.addProperty("maxItems", StorageQuery.MAX_ITEMS);
        String storageVariants = """
                [
                  {
                    "properties": {
                      "action": {"const": "find"},
                      "items": {"type": "array", "minItems": 1},
                      "limit": {"type": "integer", "minimum": 1, "maximum": %d}
                    },
                    "oneOf": [{"required": ["item"]}, {"required": ["items"]}]
                  },
                  {
                    "properties": {
                      "action": {"enum": ["inspect", "scan"]},
                      "radius": {"type": "integer", "minimum": 1, "maximum": %d},
                      "limit": {"type": "integer", "minimum": 1, "maximum": %d}
                    },
                    "dependentRequired": {"x": ["y", "z"], "y": ["x", "z"], "z": ["x", "y"]}
                  },
                  {
                    "properties": {
                      "action": {"const": "take"},
                      "items": {"type": "object", "minProperties": 1, "maxProperties": %d, "additionalProperties": {"type": "integer", "minimum": 1, "maximum": %d}}
                    },
                    "required": ["scanId", "items"]
                  }
                ]
                """.formatted(
                StorageQuery.MAX_MATCHES,
                StorageInput.INSPECT_MAX_RADIUS,
                StorageInput.INSPECT_MAX_LIMIT,
                StorageQuery.MAX_ITEMS,
                StorageInput.MAX_TAKE_ITEM_COUNT);
        storageSchema.add("oneOf", GSON.fromJson(storageVariants, JsonArray.class));
        t.add(storage);
        t.add(ToolGroup.SMELT.definition("Iron. Reconcile checks only.",
                prop("runId", "string", true, ""),
                prop("source", "object", false, "XYZ chest/barrel"),
                prop("furnace", "object", false, ""),
                prop("destination", "object", false, "XYZ chest/barrel"),
                prop("count", "integer", false, "Raw iron, 1-64"),
                prop("waitSeconds", "integer", false, "1-15s")));
        JsonObject collect = ToolGroup.COLLECT.definition("Local pickup.",
                prop("runId", "string", true, ""),
                prop("steps", "array", false, "item,count,source XYZ"),
                prop("maxTransfers", "integer", false, "1-32"));
        JsonObject stepType = new JsonObject();
        stepType.addProperty("type", "object");
        collect.getAsJsonObject("inputSchema").getAsJsonObject("properties").getAsJsonObject("steps").add("items", stepType);
        t.add(collect);
        t.add(ToolGroup.TASK.definition("Task memory.",
                prop("goal", "string", false), prop("done", "string", false),
                prop("next", "string", false), prop("checkpoint", "string", false), prop("saveHere","boolean",false)));
        t.add(tool("inv/craft", "Craft item up to target total count from inventory via 2x2/3x3 chains and open or in-reach table.", schema(
                prop("item", "string", true),
                prop("count", "integer", false, "Target total in inventory", 1),
                prop("details", "boolean", false, "Include craft plan and tag alternatives", false))));
        t.add(tool("inv/craftRecipe", "Craft requested additional batches. Check available grid and ingredients.", schema(
                prop("item", "string", true),
                prop("count", "integer", false, "", 1),
                prop("autoIntermediate", "boolean", false, "Craft planks/sticks", false))));
        t.add(tool("inv/furnaceLoad", "Load open furnace. Without fuel, add input only.", schema(
                prop("input", "string", true),
                prop("count", "integer", false, "", 1),
                prop("fuel", "string", false), prop("fuelCount","integer",false,"With fuel, omit to calculate whole batch or set 1-64 to load exactly"))));
        t.add(tool("inv/furnaceTake", "Take available output from the open furnace.", schema()));
        t.add(tool("inv/furnaceStatus", "Open furnace input, fuel, output, lit and progress.", schema()));
        t.add(tool("player/placeNear", "Place.", schema(
                prop("item", "string", false, "ID or held item"),
                prop("radius", "integer", false, "1-5 blocks", 3))));
        t.add(tool("player/canInteract", "Reach check.", schema(
                prop("x", "integer", true),
                prop("y", "integer", true),
                prop("z", "integer", true))));
        t.add(tool("player/lookForward", "Level view.", schema()));
        t.add(ToolGroup.FISHING.definition("Fish.",
                prop("item", "string", false), prop("count", "integer", false),
                prop("timeoutSeconds", "integer", false), prop("runId", "string", false),
                prop("waitSeconds", "integer", false, "Watch, 1-15s")));
        t.add(tool("combat/status", "Threats.", schema(prop("since","string",false), prop("trace","boolean",false))));
        t.add(ToolGroup.COMBAT.definition("Guard."));
        t.add(ToolGroup.BARITONE.definition("Pathing."));
        t.add(ToolGroup.SIMULATE.definition("Input. Mouse coords are framebuffer px; scroll omits x,y to use cursor.",
                prop("x", "integer", false),
                prop("y", "integer", false),
                prop("xStart", "integer", false),
                prop("yStart", "integer", false),
                prop("xEnd", "integer", false),
                prop("yEnd", "integer", false),
                prop("button", "string", false, "left|right|middle", "left"),
                prop("clicks", "number", false, "Scroll delta; pair x,y"),
                prop("key", "string", false),
                prop("holdSeconds", "number", false),
                prop("keys", "string", false, "CSV"),
                prop("text", "string", false),
                prop("pressEnter", "boolean", false, "", false)));
        t.add(ToolGroup.GUI.definition("Screen.",
                prop("compact", "boolean", false, "", false),
                prop("target", "string", false, "Text/class/filter"),
                prop("widgetKind", "string", false, "button|field|slot"),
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
