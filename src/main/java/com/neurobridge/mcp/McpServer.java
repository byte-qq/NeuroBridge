package com.neurobridge.mcp;

import com.neurobridge.api.StatusNumbers;
import com.neurobridge.api.WorldApi;

import com.google.gson.*;
import com.mojang.logging.LogUtils;
import com.neurobridge.NeuroBridgeMod;
import com.neurobridge.api.GuiApi;
import com.neurobridge.api.InventoryApi;
import com.neurobridge.api.DayCycle;
import com.neurobridge.combat.CombatGuard;
import com.neurobridge.config.NeuroConfig;
import com.neurobridge.control.FishingAction;
import com.neurobridge.control.InputInjector;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
import com.neurobridge.script.ScriptPreview;
import com.neurobridge.script.TelemetryTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Items;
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
    private static class CatalogDigest { static final String VALUE = ToolCatalog.hash(); }
    private static final String MCP_PROTOCOL_VERSION = "2024-11-05";
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final JsonArray TOOL_LIST = ToolCatalog.build();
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
            // Library save/patch validates GraalJS on the client thread before any worker starts.
            thread.setContextClassLoader(McpServer.class.getClassLoader());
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
                    if (params.has("names")) {
                        if (!params.get("names").isJsonArray() || params.getAsJsonArray("names").size() > 32)
                            return errorJson(id,-32602,"Expected up to 32 tool names");
                        var selected = new JsonArray();
                        for (var entry : params.getAsJsonArray("names")) {
                            int index = entry.isJsonPrimitive() ? TOOL_NAMES.indexOf(entry.getAsString()) : -1;
                            if (index < 0) return errorJson(id,-32602,"Unknown tool name");
                            selected.add(TOOL_LIST.get(index));
                        }
                        r.add("tools",selected);
                    } else r.add("tools", TOOL_LIST);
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
            name = ToolCatalog.resolveToolName(name, args);
            switch (name) {
                case "script/library" -> content.add(text(LibraryRuntime.call(args).toString()));
                case "procedure/flow" -> content.add(text(GSON.toJson(Flow.call(args))));
                case "script/eval" -> {
                    String code = AgentLibrary.expand(required(args, "code"));
                    String out = ScriptEngine.get().evalMcpSync(code);
                    content.add(text(out));
                }
                case "script/evalAsync" -> {
                    String code = AgentLibrary.expand(required(args, "code"));
                    ScriptEngine.get().startMcpScript(code);
                    JsonObject o = new JsonObject();
                    o.addProperty("started", true);
                    content.add(text(GSON.toJson(o)));
                }
                case "script/status" -> {
                    boolean fullResult = args.has("fullResult") && args.get("fullResult").getAsBoolean();
                    if (fullResult && args.has("since")) throw new IllegalArgumentException("Use fullResult without since");
                    content.add(text(project("script/status",buildStatusJson(fullResult,args),args)));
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
                    boolean summary = args.has("summary") && args.get("summary").getAsBoolean();
                    JsonObject o = buildStatusJson(summary && ev.equals("script_finished"), args);
                    if (summary) {
                        var state = ScriptEngine.submitToGameThread(() -> {
                            var p = Minecraft.getInstance().player;
                            if (p == null) return new JsonObject();
                            var record = com.neurobridge.control.AirRescue.sample(p);
                            record.addProperty("hp",StatusNumbers.oneDecimal(p.getHealth()));
                            var pos = new JsonArray();
                            pos.add(StatusNumbers.oneDecimal(p.getX()));
                            pos.add(StatusNumbers.oneDecimal(p.getY()));
                            pos.add(StatusNumbers.oneDecimal(p.getZ()));
                            record.add("pos",pos);
                            return record;
                        });
                        o.add("state",state);
                        if (!o.has("delta")) LibraryRuntime.attachDelta(o);
                        var telemetry = o.getAsJsonObject("telemetry");
                        telemetry.keySet().removeIf(k -> !k.equals("warningCursor") && !k.equals("latestWarning"));
                    }
                    var delta = deltas.stream(Minecraft.getInstance().level,"script/watch",o,args);
                    delta.addProperty("event",ev);
                    delta.add("startedAtMs",o.get("startedAtMs"));
                    delta.add("running",o.get("running"));
                    content.add(text(delta.toString()));
                }
                case "script/abort" -> {
                    boolean stopped = args.has("startedAtMs")
                            ? ScriptEngine.get().abortPinned(args.get("startedAtMs").getAsLong())
                            : ScriptEngine.get().abort();
                    JsonObject o = new JsonObject();
                    o.addProperty("aborted", stopped);
                    content.add(text(GSON.toJson(o)));
                }
                case "status" -> content.add(text(buildStatusJsonWithChat(args)));
                case "health" -> content.add(text(buildHealthJson(args)));
                case "chat/read" -> content.add(text(GSON.toJson(ChatInbox.get().read(args))));
                case "player/fish/start" -> {
                    if (args.has("item") && !args.has("count")) {
                        throw new IllegalArgumentException("count is required when targeting an item");
                    }
                    if (!args.has("count") && !args.has("timeoutSeconds")) {
                        throw new IllegalArgumentException("provide count, timeoutSeconds, or both");
                    }
                    int count = args.has("count") ? positiveCount(args) : 0;
                    int seconds = args.has("timeoutSeconds") ? positiveInteger(args, "timeoutSeconds", 1800) : 180;
                    String item = args.has("item") ? fishingItemId(args) : null;
                    content.add(text(GSON.toJson(ScriptEngine.submitToGameThread(
                            () -> FishingAction.get().start(item, count, seconds)))));
                }
                case "player/fish/status" -> content.add(text(GSON.toJson(
                        ScriptEngine.submitToGameThread(() -> FishingAction.get().status()))));
                case "player/fish/watch" -> {
                    String runId = LocalWorldMemory.field(args, "runId", 36, true);
                    int seconds = args.has("waitSeconds") ? positiveInteger(args, "waitSeconds", 15) : 10;
                    FishingAction.Watch watch = ScriptEngine.submitToGameThread(
                            () -> FishingAction.get().observe(runId));
                    JsonObject out = new JsonObject();
                    try {
                        out.add("result", GSON.toJsonTree(watch.completion().get(seconds, java.util.concurrent.TimeUnit.SECONDS)));
                        out.addProperty("event", "run_not_found".equals(watch.initial().reason()) ? "run_not_found" : "finished");
                    } catch (java.util.concurrent.TimeoutException timeout) {
                        FishingAction.Result current = ScriptEngine.submitToGameThread(
                                () -> FishingAction.get().observe(runId).initial());
                        FishingAction.Result result = watch.completion().getNow(current);
                        out.add("result", GSON.toJsonTree(result));
                        out.addProperty("event", result.running() ? "wait_timeout" : "finished");
                    }
                    content.add(text(GSON.toJson(out)));
                }
                case "player/fish/cancel" -> content.add(text(GSON.toJson(
                        ScriptEngine.submitToGameThread(() -> FishingAction.get().cancel()))));
                case "gui/screenshot" -> {
                    if (args.has("path")) {
                        isError = true;
                        content.add(text("gui/screenshot returns base64. Omit path."));
                        break;
                    }
                    boolean grid = !args.has("grid") || args.get("grid").getAsBoolean();
                    int maxWidth = ScreenshotCapture.DEFAULT_MAX_WIDTH;
                    int maxHeight = ScreenshotCapture.DEFAULT_MAX_HEIGHT;
                    if (args.has("maxWidth")) {
                        maxWidth = args.get("maxWidth").getAsBigDecimal().intValueExact();
                        if (maxWidth < 1 || maxWidth > ScreenshotCapture.MAX_WIDTH) {
                            throw new IllegalArgumentException("maxWidth must be between 1 and 1920.");
                        }
                    }
                    if (args.has("maxHeight")) {
                        maxHeight = args.get("maxHeight").getAsBigDecimal().intValueExact();
                        if (maxHeight < 1 || maxHeight > ScreenshotCapture.MAX_HEIGHT) {
                            throw new IllegalArgumentException("maxHeight must be between 1 and 1080.");
                        }
                    }
                    String format = args.has("format") ? required(args, "format") : "image";
                    boolean jpeg = format.equals("jpeg");
                    if (!format.equals("image") && !format.equals("base64") && !jpeg) {
                        throw new IllegalArgumentException("format must be 'image', 'base64' or 'jpeg'.");
                    }
                    ScreenshotTarget lookAt = ScreenshotTarget.parse(args.get("lookAt"));
                    ScreenshotCapture.Screenshot capture = screenshots.capture(maxWidth, maxHeight, grid, lookAt);
                    byte[] picture = jpeg ? toJpeg(capture.png()) : capture.png();
                    String encoded = Base64.getEncoder().encodeToString(picture);
                    JsonObject meta = new JsonObject();
                    meta.addProperty("bytes", picture.length);
                    meta.addProperty("width", capture.width());
                    meta.addProperty("height", capture.height());
                    meta.addProperty("sourceWidth", capture.sourceWidth());
                    meta.addProperty("sourceHeight", capture.sourceHeight());
                    meta.addProperty("scale", (double) capture.sourceWidth() / capture.width());
                    meta.addProperty("inputWidth", capture.inputWidth());
                    meta.addProperty("inputHeight", capture.inputHeight());
                    if (lookAt != null) meta.add("lookAt", GSON.toJsonTree(new double[]{lookAt.x(), lookAt.y(), lookAt.z()}));
                    if (format.equals("base64")) {
                        // Legacy shape: the image travels inside the JSON text block.
                        meta.addProperty("base64", encoded);
                        content.add(text(GSON.toJson(meta)));
                    } else {
                        // Standard MCP content blocks: clients render the image natively.
                        content.add(image(encoded, jpeg ? "image/jpeg" : "image/png"));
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
                case "gui/enumerateWidgets" -> {
                    String kind = LocalWorldMemory.field(args, "widgetKind", 16, false);
                    String target = LocalWorldMemory.field(args, "target", 160, false);
                    boolean compact = args.has("compact") && args.get("compact").getAsBoolean();
                    Object widgets = kind == null && target == null ? GuiApi.enumerateWidgetsJson(compact)
                            : GuiApi.filterWidgetsJson(kind, target);
                    content.add(text(GSON.toJson(widgets)));
                }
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
                    content.add(text(ScriptEngine.get().action("baritone.goto", () ->
                            RouteProcedure.direct(x,y,z,radius,timeoutSec,stallSec,keepRunning)).toString()));
                }
                case "baritone/status" -> {
                    JsonObject status = BaritoneBridge.buildStatusReport();
                    if (args.has("path") && args.get("path").getAsBoolean()) status.add("path", BaritoneBridge.pathReport());
                    status.addProperty("etaSeconds", StatusNumbers.oneDecimal(status.get("etaSeconds").getAsDouble()));
                    content.add(text(project("baritone/status",status,args)));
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
                case "world/checkpoint/save" -> content.add(text(GSON.toJson(CheckpointTools.save(args))));
                case "world/checkpoints" -> content.add(text(GSON.toJson(CheckpointTools.list())));
                case "storage/scan" -> content.add(text(GSON.toJson(StorageMemory.scan(args))));
                case "storage/find" -> content.add(text(GSON.toJson(StorageMemory.find(args))));
                case "task/get" -> content.add(text(GSON.toJson(TaskMemory.get())));
                case "procedure/smeltIron/start", "procedure/smeltIron/status", "procedure/smeltIron/advance",
                        "procedure/smeltIron/reconcile" ->
                        content.add(text(GSON.toJson(SmeltProcedure.call(name.substring(name.lastIndexOf('/') + 1), args))));
                case "procedure/collect/start", "procedure/collect/status", "procedure/collect/advance",
                        "procedure/collect/reconcile" ->
                        content.add(text(GSON.toJson(CollectProcedure.call(name.substring(name.lastIndexOf('/') + 1), args))));
                case "task/save" -> content.add(text(GSON.toJson(TaskMemory.save(args))));
                case "task/clear" -> content.add(text(GSON.toJson(TaskMemory.clear())));
                case "container/countItem" -> {
                    int count = InventoryApi.countOpenContainerItem(requiredString(args, "item"));
                    JsonObject result = new JsonObject();
                    result.addProperty("count", count);
                    content.add(text(GSON.toJson(result)));
                }
                case "container/takeItem" -> {
                    String item = GSON.toJson(requiredString(args, "item"));
                    int count = positiveCount(args);
                    content.add(text(ScriptEngine.get().evalMcpSync(
                            "JSON.stringify(mc.inv.takeContainerItem(" + item + ", " + count + "))")));
                }
                case "inv/craftRecipe" -> {
                    String itemJson = GSON.toJson(requiredString(args, "item"));
                    int count = args.has("count") ? positiveCount(args) : 1;
                    JsonElement intermediate = args.get("autoIntermediate");
                    if (intermediate != null && (!intermediate.isJsonPrimitive()
                            || !intermediate.getAsJsonPrimitive().isBoolean())) {
                        throw new IllegalArgumentException("autoIntermediate must be a boolean");
                    }
                    boolean auto = intermediate != null && intermediate.getAsBoolean();
                    content.add(text(ScriptEngine.get().evalMcpSync(
                            "JSON.stringify(mc.inv.craftRecipe(" + itemJson + ", " + count + ", " + auto + "))")));
                }
                case "inv/furnaceLoad" -> {
                    String inputJson = GSON.toJson(requiredString(args, "input"));
                    int count = args.has("count") ? positiveCount(args) : 1;
                    if (args.has("fuelCount") && !args.has("fuel")) throw new IllegalArgumentException("Expected fuel");
                    String extra = args.has("fuelCount") ? ", " + positiveInteger(args,"fuelCount",64) : "";
                    String fuelJs = args.has("fuel") ? GSON.toJson(requiredString(args, "fuel")) : "null";
                    content.add(text(ScriptEngine.get().evalMcpSync(
                            "JSON.stringify(mc.inv.furnaceLoad(" + inputJson + ", " + count + ", " + fuelJs + extra + "))")));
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
                case "combat/status" -> content.add(text(project("combat/status",CombatGuard.get().statusJson(true),args)));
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

    private JsonObject buildStatusJson(boolean fullResult, JsonObject args) {
        ScriptEngine eng = ScriptEngine.get();
        JsonObject o = new JsonObject();
        o.addProperty("running", eng.isRunning());
        String result = eng.getLastResult();
        o.addProperty("lastResult", fullResult ? result : ScriptPreview.of(result, ScriptPreview.RESULT_MAX_CHARS));
        if (!fullResult && result.length() > ScriptPreview.RESULT_MAX_CHARS) {
            // The agent can tell a preview from a truncated payload and ask for the rest.
            o.addProperty("lastResultLength", result.length());
            o.addProperty("lastResultTruncated", true);
        }
        o.addProperty("lastError", eng.getLastError());
        if (eng.lastTarget() != null) o.add("target",GSON.toJsonTree(eng.lastTarget()));
        o.addProperty("startedAtMs", eng.getStartedAtMs());
        o.addProperty("finishedAtMs", eng.getFinishedAtMs());
        if (fullResult) LibraryRuntime.attachDelta(o);
        String warningAfter = LocalWorldMemory.field(args, "warningAfter", 64, false);
        boolean compactTelemetry = warningAfter != null || (args.has("compactTelemetry")
                && args.get("compactTelemetry").getAsBoolean());
        o.add("telemetry", TelemetryTracker.get().buildSnapshot(eng.getStartedAtMs(), compactTelemetry, warningAfter));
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

    private String project(String stream, JsonObject data, JsonObject args) {
        if (!args.has("since")) return GSON.toJson(data);
        return deltas.stream(Minecraft.getInstance().level,stream,data,args).toString();
    }

    private final StatusDelta deltas = new StatusDelta();

    private String buildStatusJsonWithChat(JsonObject args) {
        return ScriptEngine.submitToGameThread(() -> {
            JsonObject status = WorldApi.agentStatusForMcp(() -> CombatGuard.get().lineJson());
            status.add("chat", GSON.toJsonTree(ChatInbox.get().summary(args)));
            // JsonElement.toString preserves explicit nulls for removed fields.
            return deltas.project(Minecraft.getInstance().level, status, args).toString();
        });
    }

    private String buildHealthJson(JsonObject args) {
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
            h.addProperty("freeCursor", com.neurobridge.NeuroBridgeMod.freeCursor());
            h.addProperty("mouseGrabbed", mc.mouseHandler.isMouseGrabbed());
            h.addProperty("clientTicks", ScriptEngine.get().getClientTicks());
            h.add("combat", CombatGuard.get().summaryJson());
            h.addProperty("baritoneNative", BaritoneBridge.isNativeAvailable());
            h.addProperty("catalogHash", CatalogDigest.VALUE);
            h.addProperty("baritoneAvailable", BaritoneBridge.isAnyAvailable());
            h.addProperty("scriptRunning", ScriptEngine.get().isRunning());
            LibraryRuntime.describeRuntime(h);
            h.add("chat", GSON.toJsonTree(ChatInbox.get().summary(args)));
            if (mc.player != null && mc.level != null) {
                h.add("breath",com.neurobridge.control.AirRescue.sample(mc.player));
                h.addProperty("hp", StatusNumbers.oneDecimal(mc.player.getHealth()));
                h.addProperty("isDay", DayCycle.isDay(mc.level.getDayTime()));
                h.addProperty("dayTime", mc.level.getDayTime() % 24000L);
            }
            return project("health",h,args);
        });
    }

    private static JsonObject text(String s) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "text");
        o.addProperty("text", s);
        return o;
    }

    /** An MCP image content block, which clients render natively instead of parsing base64. */
    /**
     * Re-encodes a PNG screenshot as JPEG. This only shrinks the bytes on the wire: a model pays for
     * pixels, so the format changes nothing in context - the size limit does.
     */
    private static byte[] toJpeg(byte[] png) {
        try {
            var source = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(png));
            if (source == null) return png;
            var out = new java.io.ByteArrayOutputStream();
            return javax.imageio.ImageIO.write(source, "jpg", out) ? out.toByteArray() : png;
        } catch (java.io.IOException e) {
            return png;
        }
    }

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

    private static String requiredString(JsonObject args, String name) {
        JsonElement value = args.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException(name + " must be a string ID");
        }
        return required(args, name);
    }

    private static int positiveCount(JsonObject args) {
        return positiveInteger(args, "count", Integer.MAX_VALUE);
    }

    private static int positiveInteger(JsonObject args, String name, int maximum) {
        JsonElement count = args.get(name);
        if (count != null && count.isJsonPrimitive() && count.getAsJsonPrimitive().isNumber()) {
            try {
                int value = count.getAsBigDecimal().intValueExact();
                if (value > 0 && value <= maximum) return value;
            } catch (ArithmeticException | NumberFormatException ignored) {
                // Reject fractional or out-of-range values before any inventory action.
            }
        }
        throw new IllegalArgumentException(name + " must be an integer from 1 to " + maximum);
    }

    private static String fishingItemId(JsonObject args) {
        ResourceLocation id = ResourceLocation.tryParse(requiredString(args, "item"));
        if (id == null || BuiltInRegistries.ITEM.get(id) == Items.AIR) {
            throw new IllegalArgumentException("item must be a known item ID");
        }
        return id.toString();
    }
}
