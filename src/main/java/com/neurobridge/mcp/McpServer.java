package com.neurobridge.mcp;

import com.neurobridge.api.StatusNumbers;
import com.neurobridge.api.WorldApi;

import com.google.gson.*;
import com.mojang.logging.LogUtils;
import com.neurobridge.NeuroBridgeMod;
import com.neurobridge.api.GuiApi;
import com.neurobridge.api.DayCycle;
import com.neurobridge.combat.CombatGuard;
import com.neurobridge.config.NeuroConfig;
import com.neurobridge.control.InputInjector;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
import com.neurobridge.script.TelemetryTracker;
import net.minecraft.client.Minecraft;
import net.minecraftforge.fml.ModList;
import org.slf4j.Logger;

import java.io.*;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.stream.StreamSupport;
import java.util.Set;
import java.util.concurrent.*;

/**
 * Loopback TCP transport for newline-delimited MCP JSON-RPC.
 */
public final class McpServer {
    private static final String MCP_PROTOCOL_VERSION = "2024-11-05";
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final JsonArray TOOL_LIST = buildToolsList();
    private static final List<String> TOOL_NAMES = StreamSupport.stream(TOOL_LIST.spliterator(), false)
            .map(tool -> tool.getAsJsonObject().get("name").getAsString())
            .toList();
    private static final McpServer INSTANCE = new McpServer();

    private final ScreenshotCapture screenshots = ScreenshotCapture.get();
    private final Set<Socket> clients = new HashSet<>();
    private volatile ServerSocket serverSocket;
    private volatile String activeHost;
    private volatile int activePort;
    private ExecutorService clientPool;
    private long lifecycleVersion;

    private McpServer() {}

    public static McpServer get() {
        return INSTANCE;
    }

    public boolean isRunning() {
        return serverSocket != null;
    }

    public int getPort() {
        return activePort;
    }

    public String getHost() {
        return activeHost;
    }

    public synchronized boolean isListeningOn(String host, int port) {
        return serverSocket != null && port == activePort && host.equals(activeHost);
    }

    public void onRenderFrame() {
        screenshots.onRenderFrame();
    }

    private static String modVersion() {
        return ModList.get().getModContainerById(NeuroBridgeMod.MOD_ID)
                .map(c -> c.getModInfo().getVersion().toString())
                .orElse("1.0.1");
    }

    public synchronized CompletableFuture<Boolean> start(String host, int port) {
        long version = ++lifecycleVersion;
        return CompletableFuture.supplyAsync(() -> {
            try {
                InetAddress addr = InetAddress.getByName(host);
                return startListener(host, addr, port, version);
            } catch (IOException e) {
                LOGGER.error("Failed to start NeuroBridge MCP on {}:{}: {}", host, port, e.getMessage());
                return false;
            }
        });
    }

    private synchronized boolean startListener(String host, InetAddress addr, int port, long version) throws IOException {
        if (version != lifecycleVersion) return false;
        if (!addr.isLoopbackAddress()) {
            LOGGER.error("NeuroBridge MCP requires a loopback address, got {}", addr.getHostAddress());
            return false;
        }
        ServerSocket oldListener = serverSocket;
        if (oldListener != null && oldListener.getLocalPort() == port && oldListener.getInetAddress().equals(addr)) {
            closeListener();
        }
        ServerSocket listener = new ServerSocket(port, 50, addr);
        // Keep the old endpoint alive until a different address successfully binds.
        closeListener();
        clientPool = Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, "NeuroBridge-MCP-Client");
            thread.setDaemon(true);
            return thread;
        });
        activePort = listener.getLocalPort();
        activeHost = host;
        serverSocket = listener;
        Thread acceptThread = new Thread(() -> acceptClients(listener), "NeuroBridge-MCP-Accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        LOGGER.info("NeuroBridge MCP server listening on {}:{}", addr.getHostAddress(), activePort);
        return true;
    }

    private void acceptClients(ServerSocket listener) {
        while (!listener.isClosed()) {
            try {
                registerClient(listener, listener.accept());
            } catch (IOException e) {
                if (!listener.isClosed()) LOGGER.warn("MCP accept error: {}", e.getMessage());
            }
        }
    }

    private synchronized void registerClient(ServerSocket listener, Socket socket) throws IOException {
        if (serverSocket != listener) {
            closeQuietly(socket);
            return;
        }
        try {
            socket.setTcpNoDelay(true);
            clients.add(socket);
            clientPool.execute(() -> handleClient(socket));
        } catch (IOException | RejectedExecutionException e) {
            clients.remove(socket);
            closeQuietly(socket);
            throw e;
        }
    }

    public synchronized void stop() {
        lifecycleVersion++;
        closeListener();
    }

    private void closeListener() {
        ServerSocket listener = serverSocket;
        serverSocket = null;
        if (listener != null) closeQuietly(listener);
        for (Socket socket : clients) closeQuietly(socket);
        clients.clear();
        if (clientPool != null) {
            clientPool.shutdownNow();
            clientPool = null;
        }
    }

    private static void closeQuietly(Closeable connection) {
        try { connection.close(); } catch (IOException ignored) {}
    }

    private void handleClient(Socket sock) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
             BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8))) {
            String line;
            while (!sock.isClosed() && (line = reader.readLine()) != null && !sock.isClosed()) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                String reply = dispatchJsonRpc(trimmed);
                if (reply != null) {
                    writer.write(reply);
                    writer.write('\n');
                    writer.flush();
                }
            }
        } catch (IOException ignored) {
        } finally {
            closeQuietly(sock);
            synchronized (this) {
                clients.remove(sock);
            }
        }
    }

    private String dispatchJsonRpc(String rawJson) {
        JsonElement id = JsonNull.INSTANCE;
        try {
            JsonObject req = JsonParser.parseString(rawJson).getAsJsonObject();
            if (req.has("id")) id = req.get("id");

            // JSON-RPC 2.0: a notification is an object without "id" and must not get a response.
            if (!req.has("id")) return null;

            if (!req.has("method") || !req.get("method").isJsonPrimitive()) {
                return errorJson(id, -32600, "Invalid Request: missing method");
            }
            String method = req.get("method").getAsString();
            if (method.isEmpty()) {
                return errorJson(id, -32600, "Invalid Request: empty method");
            }
            JsonObject params = req.has("params") && req.get("params").isJsonObject()
                    ? req.getAsJsonObject("params") : new JsonObject();

            JsonObject resp = new JsonObject();
            resp.addProperty("jsonrpc", "2.0");
            resp.add("id", id);

            switch (method) {
                case "initialize" -> {
                    JsonObject r = new JsonObject();
                    r.addProperty("protocolVersion", MCP_PROTOCOL_VERSION);
                    JsonObject caps = new JsonObject();
                    caps.add("tools", new JsonObject());
                    r.add("capabilities", caps);
                    JsonObject info = new JsonObject();
                    info.addProperty("name", "NeuroBridge");
                    info.addProperty("version", modVersion());
                    r.add("serverInfo", info);
                    resp.add("result", r);
                }
                case "ping" -> {
                    // MCP requires the server to answer ping with an empty result.
                    resp.add("result", new JsonObject());
                }
                case "tools/list" -> {
                    JsonObject r = new JsonObject();
                    r.add("tools", TOOL_LIST);
                    JsonObject meta = new JsonObject();
                    meta.addProperty("neurobridge/protocolVersion", MCP_PROTOCOL_VERSION);
                    r.add("_meta", meta);
                    resp.add("result", r);
                }
                case "tools/call" -> {
                    String name = params.has("name") ? params.get("name").getAsString() : "";
                    JsonObject args = params.has("arguments") && params.get("arguments").isJsonObject()
                            ? params.getAsJsonObject("arguments") : new JsonObject();
                    resp.add("result", callTool(name, args));
                }
                default -> {
                    JsonObject err = new JsonObject();
                    err.addProperty("code", -32601);
                    err.addProperty("message", "Method not found: " + method);
                    resp.add("error", err);
                }
            }
            return GSON.toJson(resp);
        } catch (Exception e) {
            return errorJson(id, -32603, e.getMessage() != null ? e.getMessage() : e.toString());
        }
    }

    private static String errorJson(JsonElement id, int code, String message) {
        JsonObject resp = new JsonObject();
        resp.addProperty("jsonrpc", "2.0");
        resp.add("id", id);
        JsonObject err = new JsonObject();
        err.addProperty("code", code);
        err.addProperty("message", message);
        resp.add("error", err);
        return GSON.toJson(resp);
    }

    private enum ToolGroup {
        COMBAT("combat", "mode", "on", "off", "advisory"),
        BARITONE("baritone/control", "action", "stop", "pause", "resume"),
        SIMULATE("simulate", "action", "click", "mouseDrag", "scroll", "pressKey", "hotkey", "typeText", "pasteText"),
        GUI("gui", "action", "openInventory", "close", "enumerateWidgets", "clickButton", "selectListItem");

        final String name;
        final String selector;
        final List<String> choices;

        ToolGroup(String name, String selector, String... choices) {
            this.name = name;
            this.selector = selector;
            this.choices = List.of(choices);
        }

        String verb(String choice) {
            return (this == BARITONE ? "baritone" : name) + "/" + choice;
        }

        JsonObject definition(String description, PropSpec... fields) {
            PropSpec[] props = new PropSpec[fields.length + 1];
            props[0] = prop(selector, "string", true);
            System.arraycopy(fields, 0, props, 1, fields.length);
            JsonObject input = schema(props);
            input.getAsJsonObject("properties").getAsJsonObject(selector).add("enum", GSON.toJsonTree(choices));
            return tool(name, description, input);
        }

        void addAliases(JsonArray tools) {
            for (String choice : choices) {
                if (this == COMBAT && choice.equals("advisory")) continue;
                JsonObject input = schema();
                input.add("properties", new JsonObject()); // Extra properties are allowed by default.
                tools.add(tool(verb(choice), "Legacy. Use " + name + ".", input));
            }
        }
    }

    static String resolveToolName(String name, JsonObject args) {
        for (ToolGroup group : ToolGroup.values()) {
            if (!group.name.equals(name)) continue;
            String choice = required(args, group.selector);
            if (!group.choices.contains(choice)) {
                throw new IllegalArgumentException(group.selector + " must be one of " + group.choices);
            }
            return group.verb(choice);
        }
        return name;
    }

    static JsonArray buildToolsList() {
        JsonArray t = new JsonArray();
        t.add(tool("script/eval", "Run JS (mc.*, br.*).", schema(prop("code", "string", true))));
        t.add(tool("script/evalAsync", "Start JS in background.", schema(prop("code", "string", true))));
        t.add(tool("script/status", "Script result, logs and telemetry.", schema()));
        t.add(tool("script/watch", "Wait for script or warning, stall or damage.", schema(
                prop("timeoutSeconds", "number", false, "", 30),
                prop("stallSeconds", "number", false, "0 disables", 5),
                prop("watchWarnings", "boolean", false, "", true),
                prop("watchDamage", "boolean", false, "Unexpected >=2 HP", false))));
        t.add(tool("script/abort", "Abort script.", schema()));
        t.add(tool("status", "Quick player, threats, inventory and guard status.", schema()));
        t.add(tool("health", "Client and guard summary.", schema()));
        t.add(tool("gui/screenshot", "PNG and dimensions; base64 is legacy.", schema(
                prop("grid", "boolean", false, "Framebuffer grid", true),
                prop("maxWidth", "integer", false, "1-1920 px", 960),
                prop("format", "string", false, "image|base64", "image"))));
        t.add(tool("wait", "Sleep.", schema(prop("seconds", "number", false))));
        t.add(tool("player/eat", "Eat and restore slot.", schema(
                prop("item", "string", false, "ID, name or slot 0-35"),
                prop("allowPullFromInv", "boolean", false, "Pull from inventory", true))));
        t.add(tool("player/sleep", "Find a bed and sleep.", schema(
                prop("radius", "integer", false, "Blocks", 32),
                prop("walk", "boolean", false, "Walk if needed", true))));
        t.add(tool("player/attackHostile", "Melee nearest hostile.", schema(
                prop("range", "number", false, "Blocks", 4.2))));
        t.add(tool("inv/refill", "Swap inventory item into hotbar.", schema(
                prop("slot", "integer", true, "Hotbar 0-8"),
                prop("item", "string", false, "ID; omit for current"))));
        t.add(tool("baritone/goto", "Walk to block; wait for arrival, timeout or stall.", schema(
                prop("x", "integer", true),
                prop("y", "integer", true),
                prop("z", "integer", true),
                prop("radius", "integer", false, "Blocks", 2),
                prop("timeoutSeconds", "number", false, "Below eval timeout", 60),
                prop("stallSeconds", "number", false, "0 disables", 5),
                prop("keepRunning", "boolean", false, "Return immediately", false))));
        t.add(tool("baritone/status", "Baritone process, state, ETA and warnings.", schema()));
        t.add(tool("baritone/command", "Start a Baritone command; report acceptance.", schema(
                prop("command", "string", true, "Omit #"))));
        t.add(tool("baritone/watch", "Wait for Baritone to stop, fail, pause or time out.", schema(
                prop("timeoutSeconds", "number", false, "Below eval timeout", 60))));
        t.add(tool("world/snapshot", "Player, nearby mobs, stations and inventory.", schema()));
        t.add(tool("inv/craftRecipe", "Craft by item ID using book or grid.", schema(
                prop("item", "string", true, "Item ID"),
                prop("count", "integer", false, "", 1),
                prop("autoIntermediate", "boolean", false, "Craft planks/sticks", false))));
        t.add(tool("inv/furnaceLoad", "Load open furnace.", schema(
                prop("input", "string", true),
                prop("count", "integer", false, "", 1),
                prop("fuel", "string", false, "Fuel item ID"))));
        t.add(tool("inv/furnaceTake", "Collect furnace output.", schema()));
        t.add(tool("inv/furnaceStatus", "Furnace slots and progress.", schema()));
        t.add(tool("player/placeNear", "Place item nearby.", schema(
                prop("item", "string", false, "ID; omit for held item"),
                prop("radius", "integer", false, "1-5 blocks", 3))));
        t.add(tool("player/canInteract", "Check block reach and obstruction.", schema(
                prop("x", "integer", true),
                prop("y", "integer", true),
                prop("z", "integer", true))));
        t.add(tool("player/lookForward", "Level the camera.", schema()));
        t.add(tool("combat/status", "Guard threats and recent events.", schema()));
        t.add(ToolGroup.COMBAT.definition("Set guard mode."));
        t.add(ToolGroup.BARITONE.definition("Stop, pause or resume Baritone."));
        t.add(ToolGroup.SIMULATE.definition("Send mouse or keyboard input.",
                prop("x", "integer", false, "Click/scroll X, px"),
                prop("y", "integer", false, "Click/scroll Y, px"),
                prop("xStart", "integer", false, "Drag start X, px"),
                prop("yStart", "integer", false, "Drag start Y, px"),
                prop("xEnd", "integer", false, "Drag end X, px"),
                prop("yEnd", "integer", false, "Drag end Y, px"),
                prop("button", "string", false, "left|right|middle", "left"),
                prop("clicks", "number", false, "Scroll delta"),
                prop("key", "string", false, "Key name"),
                prop("holdSeconds", "number", false, "Key hold seconds"),
                prop("keys", "string", false, "Comma-separated combo"),
                prop("text", "string", false, "Type/paste text"),
                prop("pressEnter", "boolean", false, "Submit text", false)));
        t.add(ToolGroup.GUI.definition("Read or operate the current screen.",
                prop("compact", "boolean", false, "Text, type, index", false),
                prop("target", "string", false, "Button text/class"),
                prop("text", "string", false, "List entry substring")));
        for (ToolGroup group : ToolGroup.values()) group.addAliases(t);
        return t;
    }

    private JsonObject callTool(String name, JsonObject args) {
        JsonObject res = new JsonObject();
        JsonArray content = new JsonArray();
        boolean isError = false;

        try {
            if (!TOOL_NAMES.contains(name)) {
                JsonObject unknown = new JsonObject();
                unknown.addProperty("ok", false);
                unknown.addProperty("reason", "unknown_tool");
                unknown.addProperty("detail", "Unknown tool: " + name);
                unknown.add("closest", GSON.toJsonTree(ToolNames.closest(name, TOOL_NAMES)));
                res.add("content", content);
                content.add(text(GSON.toJson(unknown)));
                return res;
            }
            name = resolveToolName(name, args);
            switch (name) {
                case "script/eval" -> {
                    String code = required(args, "code");
                    String out = ScriptEngine.get().evalMcpSync(code);
                    content.add(text(out));
                }
                case "script/evalAsync" -> {
                    String code = required(args, "code");
                    ScriptEngine.get().startMcpScript(code);
                    JsonObject o = new JsonObject();
                    o.addProperty("started", true);
                    content.add(text(GSON.toJson(o)));
                }
                case "script/status" -> {
                    content.add(text(GSON.toJson(buildStatusJson())));
                }
                case "script/watch" -> {
                    double timeoutSec = args.has("timeoutSeconds") ? args.get("timeoutSeconds").getAsDouble() : 30.0;
                    double stallSec = args.has("stallSeconds") ? args.get("stallSeconds").getAsDouble() : 5.0;
                    boolean watchWarn = !args.has("watchWarnings") || args.get("watchWarnings").getAsBoolean();
                    boolean watchDmg = args.has("watchDamage") && args.get("watchDamage").getAsBoolean();
                    String ev = TelemetryTracker.get().awaitWatch(
                            (long) (Math.max(0.2, timeoutSec) * 1000.0),
                            (long) (Math.max(0.0, stallSec) * 1000.0),
                            watchWarn,
                            watchDmg
                    );
                    JsonObject o = buildStatusJson();
                    o.addProperty("event", ev);
                    content.add(text(GSON.toJson(o)));
                }
                case "script/abort" -> {
                    boolean stopped = ScriptEngine.get().abort();
                    JsonObject o = new JsonObject();
                    o.addProperty("aborted", stopped);
                    content.add(text(GSON.toJson(o)));
                }
                case "status" -> content.add(text(GSON.toJson(WorldApi.agentStatusForMcp(
                        () -> CombatGuard.get().lineJson()))));
                case "health" -> content.add(text(buildHealthJson()));
                case "gui/screenshot" -> {
                    if (args.has("path")) {
                        isError = true;
                        content.add(text("gui/screenshot returns base64. Omit path."));
                        break;
                    }
                    boolean grid = !args.has("grid") || args.get("grid").getAsBoolean();
                    int maxWidth = ScreenshotCapture.DEFAULT_MAX_WIDTH;
                    if (args.has("maxWidth")) {
                        maxWidth = args.get("maxWidth").getAsBigDecimal().intValueExact();
                        if (maxWidth < 1 || maxWidth > ScreenshotCapture.MAX_WIDTH) {
                            throw new IllegalArgumentException("maxWidth must be between 1 and 1920.");
                        }
                    }
                    String format = args.has("format") ? required(args, "format") : "image";
                    if (!format.equals("image") && !format.equals("base64")) {
                        throw new IllegalArgumentException("format must be 'image' or 'base64'.");
                    }
                    ScreenshotCapture.Screenshot capture = screenshots.capture(maxWidth, grid);
                    String encoded = Base64.getEncoder().encodeToString(capture.png());
                    JsonObject meta = new JsonObject();
                    meta.addProperty("bytes", capture.png().length);
                    meta.addProperty("width", capture.width());
                    meta.addProperty("height", capture.height());
                    meta.addProperty("sourceWidth", capture.sourceWidth());
                    meta.addProperty("sourceHeight", capture.sourceHeight());
                    meta.addProperty("scale", (double) capture.sourceWidth() / capture.width());
                    meta.addProperty("inputWidth", capture.inputWidth());
                    meta.addProperty("inputHeight", capture.inputHeight());
                    if (format.equals("base64")) {
                        // Legacy shape: the image travels inside the JSON text block.
                        meta.addProperty("base64", encoded);
                        content.add(text(GSON.toJson(meta)));
                    } else {
                        // Standard MCP content blocks: clients render the image natively.
                        content.add(image(encoded, "image/png"));
                        content.add(text(GSON.toJson(meta)));
                    }
                }
                case "gui/openInventory", "gui/close", "gui/clickButton", "gui/selectListItem" -> {
                    JsonObject outcome = switch (name) {
                        case "gui/openInventory" -> GuiApi.openPlayerInventory();
                        case "gui/close" -> GuiApi.closeScreen();
                        case "gui/clickButton" -> GuiApi.clickButtonByMatch(required(args, "target"));
                        default -> GuiApi.selectListItemByMatch(required(args, "text"));
                    };
                    isError = !outcome.get("ok").getAsBoolean();
                    content.add(text(GSON.toJson(outcome)));
                }
                case "gui/enumerateWidgets" -> content.add(text(GSON.toJson(GuiApi.enumerateWidgetsJson(
                        args.has("compact") && args.get("compact").getAsBoolean()))));
                case "simulate/click" -> {
                    int x = args.get("x").getAsInt();
                    int y = args.get("y").getAsInt();
                    int btn = args.has("button") ? InputInjector.parseMouseButton(args.get("button").getAsString()) : 0;
                    InputInjector.clickAtPixels(x, y, btn);
                    content.add(text("{\"clicked\":true}"));
                }
                case "simulate/mouseDrag" -> {
                    int x1 = args.get("xStart").getAsInt();
                    int y1 = args.get("yStart").getAsInt();
                    int x2 = args.get("xEnd").getAsInt();
                    int y2 = args.get("yEnd").getAsInt();
                    int btn = args.has("button") ? InputInjector.parseMouseButton(args.get("button").getAsString()) : 0;
                    InputInjector.dragPixels(x1, y1, x2, y2, btn);
                    content.add(text("{\"dragged\":true}"));
                }
                case "simulate/scroll" -> {
                    double clicks = args.get("clicks").getAsDouble();
                    int x = args.has("x") ? args.get("x").getAsInt() : 500;
                    int y = args.has("y") ? args.get("y").getAsInt() : 500;
                    InputInjector.scrollAtPixels(x, y, clicks);
                    content.add(text("{\"scrolled\":" + clicks + "}"));
                }
                case "simulate/pressKey" -> {
                    String key = required(args, "key");
                    double hold = args.has("holdSeconds") ? args.get("holdSeconds").getAsDouble() : 0.0;
                    InputInjector.pressKey(key, hold);
                    content.add(text("{\"key\":\"" + key + "\"}"));
                }
                case "simulate/hotkey" -> {
                    String keys = required(args, "keys");
                    InputInjector.hotkey(keys);
                    content.add(text("{\"hotkey\":\"" + keys + "\"}"));
                }
                case "simulate/typeText", "simulate/pasteText" -> {
                    String txt = required(args, "text");
                    boolean enter = args.has("pressEnter") && args.get("pressEnter").getAsBoolean();
                    InputInjector.typeText(txt, enter);
                    content.add(text("{\"typed\":" + txt.length() + "}"));
                }
                case "wait" -> {
                    double secs = args.has("seconds") ? args.get("seconds").getAsDouble() : 1.0;
                    Thread.sleep((long) Math.max(0, secs * 1000.0));
                    content.add(text("{\"waited\":" + secs + "}"));
                }
                case "player/eat" -> {
                    String itemArg = args.has("item") ? args.get("item").getAsString() : "";
                    boolean pull = !args.has("allowPullFromInv") || args.get("allowPullFromInv").getAsBoolean();
                    String argJs = itemArg.isEmpty() ? "null"
                            : (itemArg.matches("\\d+") ? itemArg : GSON.toJson(itemArg));
                    String out = ScriptEngine.get().evalMcpSync(
                            "JSON.stringify(mc.player.eatSmart(" + argJs + ", " + pull + "))");
                    content.add(text(out));
                }
                case "player/sleep" -> {
                    int radius = args.has("radius") ? args.get("radius").getAsInt() : 32;
                    boolean walk = !args.has("walk") || args.get("walk").getAsBoolean();
                    String out = ScriptEngine.get().evalMcpSync(
                            "JSON.stringify(mc.player.sleepNearestBed(" + radius + ", " + walk + "))");
                    content.add(text(out));
                }
                case "player/attackHostile" -> {
                    double range = args.has("range") ? args.get("range").getAsDouble() : 4.2;
                    String out = ScriptEngine.get().evalMcpSync(
                            "JSON.stringify(mc.player.attackNearestHostile(" + range + "))");
                    content.add(text(out));
                }
                case "inv/refill" -> {
                    int slot = args.get("slot").getAsInt();
                    String item = args.has("item") ? GSON.toJson(args.get("item").getAsString()) : "null";
                    String out = ScriptEngine.get().evalMcpSync(
                            "JSON.stringify({refilled: mc.inv.refillSlot(" + slot + ", " + item + ")})");
                    content.add(text(out));
                }
                case "baritone/goto" -> {
                    if (!args.has("x") || !args.has("y") || !args.has("z")) {
                        throw new IllegalArgumentException("baritone/goto requires x, y and z.");
                    }
                    int x = args.get("x").getAsInt();
                    int y = args.get("y").getAsInt();
                    int z = args.get("z").getAsInt();
                    int radius = args.has("radius") ? args.get("radius").getAsInt() : 2;
                    double timeoutSec = args.has("timeoutSeconds") ? args.get("timeoutSeconds").getAsDouble() : 60.0;
                    double stallSec = args.has("stallSeconds") ? args.get("stallSeconds").getAsDouble() : 5.0;
                    boolean keepRunning = args.has("keepRunning") && args.get("keepRunning").getAsBoolean();
                    if (radius < 0) throw new IllegalArgumentException("radius must be 0 or greater.");
                    if (timeoutSec < 1 || timeoutSec > 600) {
                        throw new IllegalArgumentException("timeoutSeconds must be between 1 and 600.");
                    }
                    if (stallSec < 0) throw new IllegalArgumentException("stallSeconds must be 0 or greater.");
                    int evalLimit = Math.max(1, NeuroConfig.get().mcpEvalTimeoutSeconds);
                    if (timeoutSec >= evalLimit) {
                        throw new IllegalArgumentException("timeoutSeconds (" + timeoutSec
                                + ") must stay below mcpEvalTimeoutSeconds (" + evalLimit
                                + ") in config/neurobridge.json, otherwise the MCP eval aborts the path first."
                                + " Raise the config value, or use script/evalAsync with script/watch for longer routes.");
                    }
                    // Blocking on purpose: the wait is the tool result, so a caller never has to poll.
                    String out = ScriptEngine.get().evalMcpSync(
                            "JSON.stringify((function(){"
                                    + "if (br.mode() === \"none\") return {ok:false, reason:\"baritone_unavailable\", detail:\"Baritone is not installed\", elapsedMs:0};"
                                    + "if (!br.gotoNear(" + x + ", " + y + ", " + z + ", " + radius + ")) return {ok:false, reason:\"baritone_not_started\", detail:\"pathing did not start\", elapsedMs:0};"
                                    + (keepRunning ? "return {ok:true, reason:\"started\", stopped:false};" : "var result = br.waitUntil(" + timeoutSec + ", " + stallSec + "); if (!result.ok) { br.cancel(); result.stopped = br.isIdle(); } return result;")
                                    + "})())");
                    content.add(text(out));
                }
                case "baritone/status" -> {
                    JsonObject status = BaritoneBridge.buildStatusReport();
                    status.addProperty("etaSeconds", StatusNumbers.oneDecimal(status.get("etaSeconds").getAsDouble()));
                    content.add(text(GSON.toJson(status)));
                }
                case "baritone/stop" -> {
                    JsonObject report = BaritoneBridge.runCommandReport("stop");
                    report.addProperty("stopped", report.has("ok") && report.get("ok").getAsBoolean());
                    content.add(text(GSON.toJson(report)));
                }
                case "baritone/command" -> {
                    String argJs = GSON.toJson(required(args, "command"));
                    content.add(text(ScriptEngine.get().evalMcpSync("br.commandReport(" + argJs + ")")));
                }
                case "baritone/watch" -> {
                    double timeoutSec = args.has("timeoutSeconds") ? args.get("timeoutSeconds").getAsDouble() : 60.0;
                    if (timeoutSec < 1 || timeoutSec > 600) {
                        throw new IllegalArgumentException("timeoutSeconds must be between 1 and 600.");
                    }
                    int evalLimit = Math.max(1, NeuroConfig.get().mcpEvalTimeoutSeconds);
                    if (timeoutSec >= evalLimit) {
                        throw new IllegalArgumentException("timeoutSeconds (" + timeoutSec
                                + ") must stay below mcpEvalTimeoutSeconds (" + evalLimit
                                + ") in config/neurobridge.json, otherwise the MCP eval aborts the watch first.");
                    }
                    content.add(text(ScriptEngine.get().evalMcpSync("br.watchReport(" + timeoutSec + ")")));
                }
                case "baritone/pause" -> {
                    JsonObject report = BaritoneBridge.runCommandReport("pause");
                    report.addProperty("paused", BaritoneBridge.isPausedNow());
                    content.add(text(GSON.toJson(report)));
                }
                case "baritone/resume" -> {
                    JsonObject report = BaritoneBridge.runCommandReport("resume");
                    report.addProperty("paused", BaritoneBridge.isPausedNow());
                    content.add(text(GSON.toJson(report)));
                }
                case "world/snapshot" -> {
                    try {
                        content.add(text(GSON.toJson(WorldApi.snapshotForMcp())));
                    } catch (Exception e) {
                        var failure = com.neurobridge.api.ApiFailure.find(e);
                        if (failure == null) throw e;
                        JsonObject out = new JsonObject();
                        out.addProperty("ok", false);
                        out.addProperty("reason", failure.reason());
                        out.addProperty("detail", failure.getMessage());
                        content.add(text(GSON.toJson(out)));
                    }
                }
                case "inv/craftRecipe" -> {
                    String itemJson = GSON.toJson(required(args, "item"));
                    String countJs = args.has("count") ? String.valueOf(args.get("count").getAsInt()) : "null";
                    boolean auto = args.has("autoIntermediate") && args.get("autoIntermediate").getAsBoolean();
                    content.add(text(ScriptEngine.get().evalMcpSync(
                            "JSON.stringify(mc.inv.craftRecipe(" + itemJson + ", " + countJs + ", " + auto + "))")));
                }
                case "inv/furnaceLoad" -> {
                    String inputJson = GSON.toJson(required(args, "input"));
                    String countJs = args.has("count") ? String.valueOf(args.get("count").getAsInt()) : "null";
                    String fuelJs = args.has("fuel") ? GSON.toJson(args.get("fuel").getAsString()) : "null";
                    content.add(text(ScriptEngine.get().evalMcpSync(
                            "JSON.stringify(mc.inv.furnaceLoad(" + inputJson + ", " + countJs + ", " + fuelJs + "))")));
                }
                case "inv/furnaceTake" -> content.add(text(
                        ScriptEngine.get().evalMcpSync("JSON.stringify(mc.inv.furnaceTake())")));
                case "inv/furnaceStatus" -> content.add(text(
                        ScriptEngine.get().evalMcpSync("JSON.stringify(mc.inv.furnaceStatus())")));
                case "player/placeNear" -> {
                    String itemJs = args.has("item") ? GSON.toJson(args.get("item").getAsString()) : "null";
                    String optionsJs = args.has("radius")
                            ? "{radius:" + args.get("radius").getAsInt() + "}" : "null";
                    content.add(text(ScriptEngine.get().evalMcpSync(
                            "JSON.stringify(mc.player.placeNear(" + itemJs + ", " + optionsJs + "))")));
                }
                case "player/canInteract" -> {
                    if (!args.has("x") || !args.has("y") || !args.has("z")) {
                        throw new IllegalArgumentException("player/canInteract requires x, y and z.");
                    }
                    content.add(text(ScriptEngine.get().evalMcpSync(
                            "JSON.stringify(mc.player.canInteract(" + args.get("x").getAsInt() + ", "
                                    + args.get("y").getAsInt() + ", " + args.get("z").getAsInt() + "))")));
                }
                case "player/lookForward" -> content.add(text(
                        ScriptEngine.get().evalMcpSync("JSON.stringify(mc.player.lookForward())")));
                case "combat/status" -> content.add(text(GSON.toJson(CombatGuard.get().statusJson(true))));
                case "combat/on", "combat/off", "combat/advisory" -> {
                    NeuroConfig config = NeuroConfig.get();
                    config.combatMode = name.equals("combat/on") ? "auto" : name.substring("combat/".length());
                    boolean saved = NeuroConfig.save();
                    JsonObject status = CombatGuard.get().statusJson(false);
                    status.addProperty("saved", saved);
                    content.add(text(GSON.toJson(status)));
                }
                default -> throw new IllegalStateException("Unmapped tool: " + name);
            }
        } catch (ScriptEngine.BusyException busy) {
            // A busy engine is a normal condition, not a broken call: answer in the same shape as
            // every other action so the caller can decide between waiting and aborting.
            content.add(text(GSON.toJson(busyPayload(busy))));
        } catch (IllegalArgumentException e) {
            // Missing or malformed tool arguments are the caller's mistake, so name the problem
            // in the same {ok, reason, detail} shape instead of a bare stack-trace message.
            isError = true;
            JsonObject invalid = new JsonObject();
            invalid.addProperty("ok", false);
            invalid.addProperty("reason", "invalid_argument");
            invalid.addProperty("detail", e.getMessage() != null ? e.getMessage() : e.toString());
            content.add(text(GSON.toJson(invalid)));
        } catch (Exception e) {
            isError = true;
            var failure = com.neurobridge.api.ApiFailure.find(e);
            if (failure == null) content.add(text("Error: " + (e.getMessage() != null ? e.getMessage() : e.toString())));
            else {
                JsonObject result = new JsonObject();
                result.addProperty("ok", false);
                result.addProperty("reason", failure.reason());
                result.addProperty("detail", failure.getMessage());
                content.add(text(GSON.toJson(result)));
            }
        }

        res.add("content", content);
        if (isError) res.addProperty("isError", true);
        return res;
    }

    private JsonObject buildStatusJson() {
        ScriptEngine eng = ScriptEngine.get();
        JsonObject o = new JsonObject();
        o.addProperty("running", eng.isRunning());
        o.addProperty("lastResult", eng.getLastResult());
        o.addProperty("lastError", eng.getLastError());
        o.addProperty("startedAtMs", eng.getStartedAtMs());
        o.addProperty("finishedAtMs", eng.getFinishedAtMs());
        o.add("telemetry", TelemetryTracker.get().buildSnapshot(eng.getStartedAtMs()));
        return o;
    }

    private static JsonObject busyPayload(ScriptEngine.BusyException busy) {
        JsonObject running = new JsonObject();
        running.addProperty("source", busy.source());
        running.addProperty("script", busy.scriptPreview());
        running.addProperty("startedAtMs", busy.startedAtMs());
        running.addProperty("elapsedMs", busy.elapsedMs());
        running.addProperty("progress", TelemetryTracker.get().getProgressLabel());

        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("reason", "engine_busy");
        o.add("running", running);
        o.addProperty("hint", "Wait for it to finish, or call script/abort and retry with a fresh look at the world.");
        return o;
    }

    private String buildHealthJson() {
        return ScriptEngine.submitToGameThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            JsonObject h = new JsonObject();
            h.addProperty("mod", "NeuroBridge");
            h.addProperty("version", modVersion());
            h.addProperty("port", activePort);
            h.addProperty("inWorld", mc.level != null && mc.player != null);
            h.addProperty("screen", mc.screen != null ? mc.screen.getClass().getSimpleName() : "none");
            h.addProperty("screenPaused", mc.screen != null && mc.screen.isPauseScreen());
            h.addProperty("windowFocused", mc.isWindowActive());
            h.addProperty("clientTicks", ScriptEngine.get().getClientTicks());
            h.add("combat", CombatGuard.get().summaryJson());
            h.addProperty("baritoneNative", BaritoneBridge.isNativeAvailable());
            h.addProperty("baritoneAvailable", BaritoneBridge.isAnyAvailable());
            h.addProperty("scriptRunning", ScriptEngine.get().isRunning());
            if (mc.player != null && mc.level != null) {
                h.addProperty("hp", StatusNumbers.oneDecimal(mc.player.getHealth()));
                h.addProperty("isDay", DayCycle.isDay(mc.level.getDayTime()));
                h.addProperty("dayTime", mc.level.getDayTime() % 24000L);
            }
            return GSON.toJson(h);
        });
    }

    private static JsonObject text(String s) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "text");
        o.addProperty("text", s);
        return o;
    }

    /** An MCP image content block, which clients render natively instead of parsing base64. */
    private static JsonObject image(String base64, String mimeType) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "image");
        o.addProperty("data", base64);
        o.addProperty("mimeType", mimeType);
        return o;
    }

    /**
     * Reads a required string argument, or explains which one is missing. Without this a call
     * that forgot {@code code} reached {@code JsonElement.getAsString()} and answered with a
     * raw NullPointerException.
     */
    private static String required(JsonObject args, String name) {
        JsonElement value = args.get(name);
        if (value == null || value.isJsonNull() || !value.isJsonPrimitive()
                || value.getAsString().isBlank()) {
            throw new IllegalArgumentException("missing required parameter '" + name + "'");
        }
        return value.getAsString();
    }

    private static JsonObject tool(String name, String desc, JsonObject inputSchema) {
        JsonObject o = new JsonObject();
        o.addProperty("name", name);
        o.addProperty("description", desc);
        o.add("inputSchema", inputSchema);
        return o;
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
