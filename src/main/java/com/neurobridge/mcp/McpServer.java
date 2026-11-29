package com.neurobridge.mcp;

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
import java.util.Set;
import java.util.concurrent.*;

/**
 * Loopback TCP transport for newline-delimited MCP JSON-RPC.
 */
public final class McpServer {
    private static final String MCP_PROTOCOL_VERSION = "2024-11-05";
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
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
                    r.add("tools", buildToolsList());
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

    private JsonArray buildToolsList() {
        JsonArray t = new JsonArray();
        t.add(tool("script/eval", "Execute JS synchronously (mc.*, br.*).", schema(prop("code", "string", "JS code", true))));
        t.add(tool("script/evalAsync", "Execute JS asynchronously; poll with script/status.", schema(prop("code", "string", "JS code", true))));
        t.add(tool("script/status", "Get current/last script execution status, live logs, and telemetry.", schema(prop("_", "string", "Unused", false))));
        t.add(tool("script/watch", "Wait reactively for async script completion; returns early on Baritone warning, movement stall, or damage without aborting.", schema(
                prop("timeoutSeconds", "number", "Max wait seconds (default 30)", false),
                prop("stallSeconds", "number", "Stall threshold during Baritone pathing (default 5; 0 disables)", false),
                prop("watchWarnings", "boolean", "Return early on Baritone warnings (default true)", false),
                prop("watchDamage", "boolean", "Return early on >=2 HP unexpected damage (default false)", false))));
        t.add(tool("script/abort", "Abort running JS script.", schema(prop("_", "string", "Unused", false))));
        t.add(tool("health", "Report game, player, screen, and Baritone status.", schema(prop("_", "string", "Unused", false))));
        t.add(tool("gui/screenshot", "Capture a PNG screenshot. Returns an image content block plus a text block with width, height and scale; format \"base64\" returns the legacy single JSON block instead.", schema(
                prop("grid", "boolean", "Label a 100-image-pixel grid in framebuffer pixels (default true)", false),
                prop("maxWidth", "integer", "Maximum image width, 1 to 1920 (default 960)", false),
                prop("format", "string", "\"image\" (default) or \"base64\" for the pre-2.1.2 shape", false))));
        t.add(tool("gui/openInventory", "Open the player's inventory screen.", schema(prop("_", "string", "Unused", false))));
        t.add(tool("gui/close", "Close current GUI screen/container.", schema(prop("_", "string", "Unused", false))));
        t.add(tool("gui/enumerateWidgets", "List visible GUI widgets recursively.", schema(prop("_", "string", "Unused", false))));
        t.add(tool("gui/clickButton", "Click GUI button by text or class substring.", schema(prop("target", "string", "Match string", true))));
        t.add(tool("gui/selectListItem", "Select item in a list widget by text substring.", schema(prop("text", "string", "Match string", true))));
        t.add(tool("simulate/click", "Click at pixel coordinates.", schema(
                prop("x", "integer", "Framebuffer pixel X", true),
                prop("y", "integer", "Framebuffer pixel Y", true),
                prop("button", "string", "left|right|middle", false))));
        t.add(tool("simulate/mouseDrag", "Drag the mouse between points in framebuffer pixels.", schema(
                prop("xStart", "integer", "Start X in framebuffer pixels", true),
                prop("yStart", "integer", "Start Y in framebuffer pixels", true),
                prop("xEnd", "integer", "End X in framebuffer pixels", true),
                prop("yEnd", "integer", "End Y in framebuffer pixels", true),
                prop("button", "string", "left|right|middle", false))));
        t.add(tool("simulate/scroll", "Scroll the mouse wheel at an optional position in framebuffer pixels.", schema(
                prop("clicks", "number", "Scroll delta", true),
                prop("x", "integer", "Optional X in framebuffer pixels", false),
                prop("y", "integer", "Optional Y in framebuffer pixels", false))));
        t.add(tool("simulate/pressKey", "Press keyboard key (e.g. T, E, ESC, SPACE, F3).", schema(
                prop("key", "string", "Key name", true),
                prop("holdSeconds", "number", "Optional hold seconds", false))));
        t.add(tool("simulate/hotkey", "Press comma-separated key combo (e.g. shift,f3).", schema(prop("keys", "string", "Comma-separated keys", true))));
        t.add(tool("simulate/typeText", "Type text into current input.", schema(
                prop("text", "string", "Text", true),
                prop("pressEnter", "boolean", "Press Enter after typing", false))));
        t.add(tool("simulate/pasteText", "Paste/type text into current input.", schema(
                prop("text", "string", "Text", true),
                prop("pressEnter", "boolean", "Press Enter after typing", false))));
        t.add(tool("wait", "Sleep N seconds.", schema(prop("seconds", "number", "Seconds", false))));
        t.add(tool("player/eat", "Eat food reliably (best food by default, pulls from inventory if needed, restores slot).", schema(
                prop("item", "string", "Optional item id/name or slot index (0-35)", false),
                prop("allowPullFromInv", "boolean", "Pull food from main inventory if not in hotbar (default true)", false))));
        t.add(tool("player/sleep", "Find nearest bed (or walk to it) and sleep until morning.", schema(
                prop("radius", "integer", "Search radius in blocks (default 32)", false),
                prop("walk", "boolean", "Walk via Baritone to the bed if out of reach (default true)", false))));
        t.add(tool("player/attackHostile", "Attack nearest hostile mob in melee range with cooldown wait.", schema(
                prop("range", "number", "Melee reach (default 4.2)", false))));
        t.add(tool("inv/refill", "Packet-swap matching item from main inventory (9-35) into a hotbar slot (0-8) without opening GUI.", schema(
                prop("slot", "integer", "Hotbar slot (0-8)", true),
                prop("item", "string", "Optional item id/name (defaults to item currently in slot)", false))));
        t.add(tool("baritone/goto", "Walk to coordinates and block until Baritone arrives, times out, or stalls. Returns {ok, reason, detail, elapsedMs}.", schema(
                prop("x", "integer", "Target block X", true),
                prop("y", "integer", "Target block Y", true),
                prop("z", "integer", "Target block Z", true),
                prop("radius", "integer", "Arrival radius in blocks (default 2)", false),
                prop("timeoutSeconds", "number", "Give up after this long (default 60; must stay below mcpEvalTimeoutSeconds)", false),
                prop("stallSeconds", "number", "Fail if the player stops moving for this long (default 5; 0 disables)", false),
                prop("keepRunning", "boolean", "Start the path and return immediately (default false)", false))));
        t.add(tool("baritone/status", "Report Baritone mode, state, current process (and whether it paused itself), ETA, and the last warning or error.", schema(prop("_", "string", "Unused", false))));
        t.add(tool("baritone/stop", "Cancel active Baritone pathing.", schema(prop("_", "string", "Unused", false))));
        t.add(tool("baritone/command", "Run any Baritone verb, including ones with no verifiable end (mine, farm, explore, build, tunnel, follow, ...). Returns {ok, reason, detail, accepted, active, etaSeconds}. ok means a process took control within a few ticks, never that the task finished.", schema(
                prop("command", "string", "Baritone command without the leading #", true))));
        t.add(tool("baritone/watch", "Block until the running Baritone task stops, fails, pauses itself, or the timeout expires. Returns {ok, reason, detail, elapsedMs}. 'ended' means the process stopped, not that it succeeded.", schema(
                prop("timeoutSeconds", "number", "Give up after this long (default 60; must stay below mcpEvalTimeoutSeconds)", false))));
        t.add(tool("baritone/pause", "Pause the active Baritone path.", schema(prop("_", "string", "Unused", false))));
        t.add(tool("baritone/resume", "Resume a paused Baritone path.", schema(prop("_", "string", "Unused", false))));
        t.add(tool("world/snapshot", "One compact read-only snapshot: position, health, light, time phase, nearby mobs, points of interest and an inventory summary.", schema(prop("_", "string", "Unused", false))));
        t.add(tool("inv/craftRecipe", "Craft an item by its id from registered recipes, preferring the recipe book and falling back to manual grid placement.", schema(
                prop("item", "string", "Item id to craft, e.g. minecraft:iron_pickaxe", true),
                prop("count", "integer", "How many to craft (default 1)", false),
                prop("autoIntermediate", "boolean", "Also craft intermediate planks and sticks (default false)", false))));
        t.add(tool("inv/furnaceLoad", "Move smeltable input and fuel into an open furnace.", schema(
                prop("input", "string", "Item id to smelt", true),
                prop("count", "integer", "How many to load (default 1)", false),
                prop("fuel", "string", "Fuel item id; omit to leave the fuel slot alone", false))));
        t.add(tool("inv/furnaceTake", "Take the furnace output and report what was collected.", schema(prop("_", "string", "Unused", false))));
        t.add(tool("inv/furnaceStatus", "Report furnace input, fuel, output and cook progress.", schema(prop("_", "string", "Unused", false))));
        t.add(tool("player/placeNear", "Place a held or inventory item in a suitable nearby position.", schema(
                prop("item", "string", "Item id to place; omit to use the held item", false),
                prop("radius", "integer", "Search radius from 1 to 5 (default 3)", false))));
        t.add(tool("player/canInteract", "Report whether a block can be reached and clicked, including what obstructs it.", schema(
                prop("x", "integer", "Block x", true),
                prop("y", "integer", "Block y", true),
                prop("z", "integer", "Block z", true))));
        t.add(tool("player/lookForward", "Reset the view pitch to the horizon so screenshots are informative.", schema(prop("_", "string", "Unused", false))));
        t.add(tool("combat/status", "Report the automatic self-defence state: mode, state, target, kills and the last events.", schema(prop("_", "string", "Unused", false))));
        t.add(tool("combat/on", "Enable automatic self-defence (mode auto).", schema(prop("_", "string", "Unused", false))));
        t.add(tool("combat/off", "Disable automatic self-defence; scripts keep full control.", schema(prop("_", "string", "Unused", false))));
        return t;
    }

    private JsonObject callTool(String name, JsonObject args) {
        JsonObject res = new JsonObject();
        JsonArray content = new JsonArray();
        boolean isError = false;

        try {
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
                    boolean keepRunning = args.has("keepRunning") && args.get("keepRunning").getAsBoolean();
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
                case "gui/enumerateWidgets" -> content.add(text(GSON.toJson(GuiApi.enumerateWidgetsJson())));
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
                case "baritone/status" -> content.add(text(GSON.toJson(BaritoneBridge.buildStatusReport())));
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
                case "world/snapshot" -> content.add(text(
                        ScriptEngine.get().evalMcpSync("JSON.stringify(mc.world.getSnapshot())")));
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
                case "combat/status" -> content.add(text(GSON.toJson(CombatGuard.get().statusJson())));
                case "combat/on", "combat/off" -> {
                    NeuroConfig config = NeuroConfig.get();
                    config.combatMode = name.equals("combat/on") ? "auto" : "off";
                    boolean saved = NeuroConfig.save();
                    JsonObject status = CombatGuard.get().statusJson();
                    status.addProperty("saved", saved);
                    content.add(text(GSON.toJson(status)));
                }
                default -> {
                    isError = true;
                    content.add(text("Unknown tool: " + name));
                }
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
            h.add("combat", CombatGuard.get().statusJson());
            h.addProperty("baritoneNative", BaritoneBridge.isNativeAvailable());
            h.addProperty("baritoneAvailable", BaritoneBridge.isAnyAvailable());
            h.addProperty("scriptRunning", ScriptEngine.get().isRunning());
            if (mc.player != null && mc.level != null) {
                h.addProperty("hp", mc.player.getHealth());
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

    private record PropSpec(String name, String type, String desc, boolean req) {}

    private static PropSpec prop(String name, String type, String desc, boolean req) {
        return new PropSpec(name, type, desc, req);
    }

    private static JsonObject schema(PropSpec... specs) {
        JsonObject s = new JsonObject();
        s.addProperty("type", "object");
        JsonObject props = new JsonObject();
        JsonArray req = new JsonArray();
        for (PropSpec sp : specs) {
            JsonObject p = new JsonObject();
            p.addProperty("type", sp.type);
            p.addProperty("description", sp.desc);
            props.add(sp.name, p);
            if (sp.req) req.add(sp.name);
        }
        s.add("properties", props);
        if (req.size() > 0) s.add("required", req);
        return s;
    }
}
