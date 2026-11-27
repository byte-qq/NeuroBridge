package com.neurobridge.mcp;

import com.google.gson.*;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.logging.LogUtils;
import com.neurobridge.NeuroBridgeMod;
import com.neurobridge.api.GuiApi;
import com.neurobridge.config.NeuroConfig;
import com.neurobridge.control.InputInjector;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
import com.neurobridge.script.TelemetryTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraftforge.fml.ModList;
import org.slf4j.Logger;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.*;

/**
 * Clean TCP JSON-RPC 2.0 MCP server on 127.0.0.1:25566 (auto-started on client init).
 */
public final class McpServer {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final McpServer INSTANCE = new McpServer();

    private final Set<Socket> clients = new HashSet<>();
    private volatile ServerSocket serverSocket;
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
                return startListener(addr, port, version);
            } catch (IOException e) {
                LOGGER.error("Failed to start NeuroBridge MCP on {}:{}: {}", host, port, e.getMessage());
                return false;
            }
        });
    }

    private synchronized boolean startListener(InetAddress addr, int port, long version) throws IOException {
        if (version != lifecycleVersion) return false;
        closeListener();
        ServerSocket listener = new ServerSocket(port, 50, addr);
        clientPool = Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, "NeuroBridge-MCP-Client");
            thread.setDaemon(true);
            return thread;
        });
        activePort = listener.getLocalPort();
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
            String method = req.has("method") ? req.get("method").getAsString() : "";
            JsonObject params = req.has("params") && req.get("params").isJsonObject()
                    ? req.getAsJsonObject("params") : new JsonObject();

            if ("notifications/initialized".equals(method)) return null;

            JsonObject resp = new JsonObject();
            resp.addProperty("jsonrpc", "2.0");
            resp.add("id", id);

            switch (method) {
                case "initialize" -> {
                    JsonObject r = new JsonObject();
                    r.addProperty("protocolVersion", "2024-11-05");
                    JsonObject caps = new JsonObject();
                    caps.add("tools", new JsonObject());
                    r.add("capabilities", caps);
                    JsonObject info = new JsonObject();
                    info.addProperty("name", "NeuroBridge");
                    info.addProperty("version", modVersion());
                    r.add("serverInfo", info);
                    resp.add("result", r);
                }
                case "tools/list" -> {
                    JsonObject r = new JsonObject();
                    r.add("tools", buildToolsList());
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
            JsonObject resp = new JsonObject();
            resp.addProperty("jsonrpc", "2.0");
            resp.add("id", id);
            JsonObject err = new JsonObject();
            err.addProperty("code", -32603);
            err.addProperty("message", e.getMessage() != null ? e.getMessage() : e.toString());
            resp.add("error", err);
            return GSON.toJson(resp);
        }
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
        t.add(tool("health", "Report game, player, screen, baritone, and screenshot status.", schema(prop("_", "string", "Unused", false))));
        t.add(tool("gui/screenshot", "Capture PNG screenshot (optional path & grid).", schema(
                prop("path", "string", "Optional file path to save PNG", false),
                prop("grid", "boolean", "Overlay 100px coordinate grid (default true)", false))));
        t.add(tool("gui/openInventory", "Open the player's inventory screen.", schema(prop("_", "string", "Unused", false))));
        t.add(tool("gui/close", "Close current GUI screen/container.", schema(prop("_", "string", "Unused", false))));
        t.add(tool("gui/enumerateWidgets", "List visible GUI widgets recursively.", schema(prop("_", "string", "Unused", false))));
        t.add(tool("gui/clickButton", "Click GUI button by text or class substring.", schema(prop("target", "string", "Match string", true))));
        t.add(tool("gui/selectListItem", "Select item in a list widget by text substring.", schema(prop("text", "string", "Match string", true))));
        t.add(tool("simulate/click", "Click at pixel coordinates.", schema(
                prop("x", "integer", "Pixel X", true),
                prop("y", "integer", "Pixel Y", true),
                prop("button", "string", "left|right|middle", false))));
        t.add(tool("simulate/mouseDrag", "Drag mouse between pixel points.", schema(
                prop("xStart", "integer", "Start X", true),
                prop("yStart", "integer", "Start Y", true),
                prop("xEnd", "integer", "End X", true),
                prop("yEnd", "integer", "End Y", true),
                prop("button", "string", "left|right|middle", false))));
        t.add(tool("simulate/scroll", "Scroll mouse wheel.", schema(
                prop("clicks", "number", "Scroll delta", true),
                prop("x", "integer", "Optional pixel X", false),
                prop("y", "integer", "Optional pixel Y", false))));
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
        return t;
    }

    private JsonObject callTool(String name, JsonObject args) {
        JsonObject res = new JsonObject();
        JsonArray content = new JsonArray();
        boolean isError = false;

        try {
            switch (name) {
                case "script/eval" -> {
                    String code = args.get("code").getAsString();
                    String out = ScriptEngine.get().evalSync(code);
                    content.add(text(out));
                }
                case "script/evalAsync" -> {
                    String code = args.get("code").getAsString();
                    ScriptEngine.get().startScript(code);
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
                case "health" -> content.add(text(buildHealthJson()));
                case "gui/screenshot" -> {
                    boolean grid = !args.has("grid") || args.get("grid").getAsBoolean();
                    String savePath = args.has("path") ? args.get("path").getAsString() : null;
                    byte[] png = captureScreenshotPng(grid);
                    if (png == null) {
                        isError = true;
                        content.add(text("Failed to capture screenshot"));
                    } else {
                        if (savePath != null && !savePath.isEmpty()) {
                            Path p = Path.of(savePath);
                            if (p.getParent() != null) Files.createDirectories(p.getParent());
                            Files.write(p, png);
                        }
                        JsonObject o = new JsonObject();
                        o.addProperty("bytes", png.length);
                        if (savePath != null) o.addProperty("path", savePath);
                        o.addProperty("base64", Base64.getEncoder().encodeToString(png));
                        content.add(text(GSON.toJson(o)));
                    }
                }
                case "gui/openInventory" -> {
                    boolean ok = ScriptEngine.submitToGameThread(() -> {
                        Minecraft mc = Minecraft.getInstance();
                        if (mc.player == null) return false;
                        mc.setScreen(new InventoryScreen(mc.player));
                        return true;
                    });
                    content.add(text("{\"opened\":" + ok + "}"));
                }
                case "gui/close" -> {
                    ScriptEngine.submitToGameThread(() -> {
                        Minecraft mc = Minecraft.getInstance();
                        if (mc.player != null) mc.player.closeContainer();
                        mc.setScreen(null);
                    });
                    content.add(text("{\"closed\":true}"));
                }
                case "gui/enumerateWidgets" -> content.add(text(GSON.toJson(GuiApi.enumerateWidgetsJson())));
                case "gui/clickButton" -> {
                    String target = args.get("target").getAsString();
                    JsonObject hit = GuiApi.clickButtonByMatch(target);
                    if (hit == null) {
                        isError = true;
                        content.add(text("Widget not found: " + target));
                    } else {
                        content.add(text(GSON.toJson(hit)));
                    }
                }
                case "gui/selectListItem" -> {
                    String txt = args.get("text").getAsString();
                    boolean ok = GuiApi.selectListItemByMatch(txt);
                    content.add(text("{\"selected\":" + ok + "}"));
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
                    String key = args.get("key").getAsString();
                    double hold = args.has("holdSeconds") ? args.get("holdSeconds").getAsDouble() : 0.0;
                    InputInjector.pressKey(key, hold);
                    content.add(text("{\"key\":\"" + key + "\"}"));
                }
                case "simulate/hotkey" -> {
                    String keys = args.get("keys").getAsString();
                    InputInjector.hotkey(keys);
                    content.add(text("{\"hotkey\":\"" + keys + "\"}"));
                }
                case "simulate/typeText", "simulate/pasteText" -> {
                    String txt = args.get("text").getAsString();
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
                    String out = ScriptEngine.get().evalSync(
                            "JSON.stringify(mc.player.eatSmart(" + argJs + ", " + pull + "))");
                    content.add(text(out));
                }
                case "player/sleep" -> {
                    int radius = args.has("radius") ? args.get("radius").getAsInt() : 32;
                    boolean walk = !args.has("walk") || args.get("walk").getAsBoolean();
                    String out = ScriptEngine.get().evalSync(
                            "JSON.stringify(mc.player.sleepNearestBed(" + radius + ", " + walk + "))");
                    content.add(text(out));
                }
                case "player/attackHostile" -> {
                    double range = args.has("range") ? args.get("range").getAsDouble() : 4.2;
                    String out = ScriptEngine.get().evalSync(
                            "JSON.stringify(mc.player.attackNearestHostile(" + range + "))");
                    content.add(text(out));
                }
                case "inv/refill" -> {
                    int slot = args.get("slot").getAsInt();
                    String item = args.has("item") ? GSON.toJson(args.get("item").getAsString()) : "null";
                    String out = ScriptEngine.get().evalSync(
                            "JSON.stringify({refilled: mc.inv.refillSlot(" + slot + ", " + item + ")})");
                    content.add(text(out));
                }
                default -> {
                    isError = true;
                    content.add(text("Unknown tool: " + name));
                }
            }
        } catch (Exception e) {
            isError = true;
            content.add(text("Error: " + (e.getMessage() != null ? e.getMessage() : e.toString())));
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

    private String buildHealthJson() {
        return ScriptEngine.submitToGameThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            JsonObject h = new JsonObject();
            h.addProperty("mod", "NeuroBridge");
            h.addProperty("version", modVersion());
            h.addProperty("port", activePort);
            h.addProperty("inWorld", mc.level != null && mc.player != null);
            h.addProperty("screen", mc.screen != null ? mc.screen.getClass().getSimpleName() : "none");
            h.addProperty("baritoneNative", BaritoneBridge.isNativeAvailable());
            h.addProperty("baritoneAvailable", BaritoneBridge.isAnyAvailable());
            h.addProperty("scriptRunning", ScriptEngine.get().isRunning());
            if (mc.player != null && mc.level != null) {
                h.addProperty("hp", mc.player.getHealth());
                h.addProperty("isDay", mc.level.isDay());
                h.addProperty("dayTime", mc.level.getDayTime() % 24000L);
            }
            return GSON.toJson(h);
        });
    }

    private static byte[] captureScreenshotPng(boolean grid) {
        return ScriptEngine.submitToGameThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            int w = mc.getWindow().getWidth();
            int h = mc.getWindow().getHeight();
            if (w <= 0 || h <= 0) return null;

            File tmp = null;
            try {
                NativeImage img = new NativeImage(w, h, false);
                mc.getMainRenderTarget().bindRead();
                img.downloadTexture(0, false);
                img.flipY();
                tmp = File.createTempFile("nb_ss_", ".png");
                img.writeToFile(tmp);
                img.close();
                byte[] bytes = Files.readAllBytes(tmp.toPath());
                return grid ? overlayGrid(bytes, w, h) : bytes;
            } catch (Exception e) {
                LOGGER.warn("Screenshot capture failed: {}", e.getMessage());
                return null;
            } finally {
                if (tmp != null) tmp.delete();
            }
        });
    }

    private static byte[] overlayGrid(byte[] pngBytes, int width, int height) {
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(pngBytes));
            Graphics2D g = img.createGraphics();
            g.setFont(new Font("Monospaced", Font.PLAIN, 11));
            g.setColor(new Color(255, 255, 255, 55));
            for (int x = 100; x < width; x += 100) g.drawLine(x, 0, x, height);
            for (int y = 100; y < height; y += 100) g.drawLine(0, y, width, y);
            g.setColor(new Color(255, 255, 80, 200));
            for (int x = 100; x < width; x += 100) g.drawString(String.valueOf(x), x + 2, 12);
            for (int y = 100; y < height; y += 100) g.drawString(String.valueOf(y), 2, y - 2);
            g.dispose();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            ImageIO.write(img, "png", baos);
            return baos.toByteArray();
        } catch (Exception e) {
            return pngBytes;
        }
    }

    private static JsonObject text(String s) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "text");
        o.addProperty("text", s);
        return o;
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
