package com.neurobridge.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.logging.LogUtils;
import com.neurobridge.control.InputInjector;
import com.neurobridge.script.ScriptEngine;
import dev.latvian.mods.rhino.Context;
import dev.latvian.mods.rhino.Function;
import dev.latvian.mods.rhino.NativeArray;
import dev.latvian.mods.rhino.Scriptable;
import dev.latvian.mods.rhino.Undefined;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractSelectionList;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.CreativeModeTabs;
import org.slf4j.Logger;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Full GUI screen inspection, button/widget clicking, and input simulation JS API ("mc.gui").
 */
@SuppressWarnings("unused")
public final class GuiApi {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Minecraft MC = Minecraft.getInstance();

    public static final List<String> FUNCTIONS = Arrays.asList(
            "isOpen", "getTitle", "getScreenClass",
            "openInventory", "openChat", "close", "pauseGame",
            "creativeSearch", "screenshotBase64",
            "getElements", "click", "clickButton", "selectListItem",
            "pressKey", "hotkey", "typeText", "pasteText", "scroll", "mouseDrag"
    );

    private GuiApi() {}

    public static boolean isOpen(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.screen != null);
    }

    public static String getTitle(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.screen != null ? MC.screen.getTitle().getString() : "");
    }

    public static String getScreenClass(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.screen != null ? MC.screen.getClass().getSimpleName() : "");
    }

    public static boolean openInventory(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return InventoryApi.open(cx, thisObj, args, funObj);
    }

    public static boolean creativeSearch(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (args.length == 0 || args[0] == null || args[0] == Undefined.instance) return false;
        String query = cx.toString(args[0]);
        return ScriptEngine.submitToGameThread(() -> {
            if (!(MC.screen instanceof CreativeModeInventoryScreen screen)) return false;
            CreativeModeTab searchTab = CreativeModeTabs.searchTab();
            if (CreativeModeInventoryScreen.selectedTab != searchTab) screen.selectTab(searchTab);
            EditBox searchBox = screen.searchBox;
            screen.setFocused(searchBox);
            searchBox.setValue(query);
            screen.refreshSearchResults();
            return true;
        });
    }

    public static void openChat(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String prefill = args.length > 0 ? cx.toString(args[0]) : "";
        ScriptEngine.submitToGameThread(() -> MC.setScreen(new ChatScreen(prefill)));
        ScriptEngine.waitTicks(1);
    }

    public static void close(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        ScriptEngine.submitToGameThread(() -> {
            if (MC.player != null) MC.player.closeContainer();
            MC.setScreen(null);
        });
        ScriptEngine.waitTicks(1);
    }

    public static void pauseGame(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        ScriptEngine.submitToGameThread(() -> MC.pauseGame(false));
    }

    public static String screenshotBase64(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int maxWidth = args.length > 0 && args[0] instanceof Number n ? n.intValue() : 960;
        boolean grid = args.length > 1 && cx.toBoolean(args[1]);
        byte[] png = captureScreenshotPng(grid, maxWidth);
        return png != null ? Base64.getEncoder().encodeToString(png) : null;
    }

    public static String captureScreenshotDataUrl(boolean grid, int maxWidth) {
        byte[] png = captureScreenshotPng(grid, maxWidth);
        return png != null ? ("data:image/png;base64," + Base64.getEncoder().encodeToString(png)) : null;
    }

    public static byte[] captureScreenshotPng(boolean grid, int maxWidth) {
        record RawCapture(byte[] png, int width, int height) {}
        RawCapture raw = ScriptEngine.submitToGameThread(() -> {
            int w = MC.getWindow().getWidth();
            int h = MC.getWindow().getHeight();
            if (w <= 0 || h <= 0) return null;
            File tmp = null;
            try {
                NativeImage img = new NativeImage(w, h, false);
                MC.getMainRenderTarget().bindRead();
                img.downloadTexture(0, false);
                img.flipY();
                tmp = File.createTempFile("nb_ss_", ".png");
                img.writeToFile(tmp);
                img.close();
                return new RawCapture(Files.readAllBytes(tmp.toPath()), w, h);
            } catch (Exception e) {
                LOGGER.warn("Screenshot capture failed: {}", e.getMessage());
                return null;
            } finally {
                if (tmp != null) tmp.delete();
            }
        });
        if (raw == null) return null;
        boolean needsResize = maxWidth > 0 && raw.width() > maxWidth;
        if (!needsResize && !grid) return raw.png();
        return transformScreenshot(raw.png(), raw.width(), raw.height(), grid, maxWidth);
    }

    private static byte[] transformScreenshot(byte[] pngBytes, int width, int height, boolean grid, int maxWidth) {
        try {
            BufferedImage src = ImageIO.read(new ByteArrayInputStream(pngBytes));
            if (src == null) return pngBytes;
            int outW = src.getWidth();
            int outH = src.getHeight();
            BufferedImage out = src;
            if (maxWidth > 0 && outW > maxWidth) {
                double scale = (double) maxWidth / outW;
                outW = maxWidth;
                outH = Math.max(1, (int) Math.round(src.getHeight() * scale));
                BufferedImage scaled = new BufferedImage(outW, outH, BufferedImage.TYPE_INT_RGB);
                Graphics2D sg = scaled.createGraphics();
                sg.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                sg.drawImage(src, 0, 0, outW, outH, null);
                sg.dispose();
                out = scaled;
            }
            if (grid) {
                Graphics2D g = out.createGraphics();
                g.setFont(new Font("Monospaced", Font.PLAIN, 11));
                g.setColor(new Color(255, 255, 255, 55));
                for (int x = 100; x < outW; x += 100) g.drawLine(x, 0, x, outH);
                for (int y = 100; y < outH; y += 100) g.drawLine(0, y, outW, y);
                g.setColor(new Color(255, 255, 80, 200));
                for (int x = 100; x < outW; x += 100) g.drawString(String.valueOf(x), x + 2, 12);
                for (int y = 100; y < outH; y += 100) g.drawString(String.valueOf(y), 2, y - 2);
                g.dispose();
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            ImageIO.write(out, "png", baos);
            return baos.toByteArray();
        } catch (Exception e) {
            return pngBytes;
        }
    }

    public static JsonArray enumerateWidgetsJson() {
        return ScriptEngine.submitToGameThread(() -> {
            JsonArray arr = new JsonArray();
            if (MC.screen == null) return arr;
            CreativeModeInventoryScreen creative = MC.screen instanceof CreativeModeInventoryScreen screen ? screen : null;
            for (GuiEventListener child : MC.screen.children()) {
                if (creative == null || child != creative.searchBox) arr.add(widgetToJson(child));
            }
            if (creative != null) appendCreativeElements(creative, arr::add);
            return arr;
        });
    }

    private static JsonObject widgetToJson(GuiEventListener w) {
        JsonObject o = new JsonObject();
        o.addProperty("type", w.getClass().getSimpleName());
        if (w instanceof AbstractWidget aw) {
            o.addProperty("x", aw.getX());
            o.addProperty("y", aw.getY());
            o.addProperty("width", aw.getWidth());
            o.addProperty("height", aw.getHeight());
            o.addProperty("text", aw.getMessage().getString());
            o.addProperty("active", aw.active);
            o.addProperty("visible", aw.visible);
            o.addProperty("focused", aw.isFocused());
        }
        if (w instanceof ContainerEventHandler ceh) {
            JsonArray children = new JsonArray();
            for (GuiEventListener c : ceh.children()) {
                children.add(widgetToJson(c));
            }
            if (children.size() > 0) o.add("children", children);
        }
        return o;
    }

    public static Scriptable getElements(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            NativeArray arr = (NativeArray) cx.newArray(thisObj, 0);
            if (MC.screen == null) return arr;
            CreativeModeInventoryScreen creative = MC.screen instanceof CreativeModeInventoryScreen screen ? screen : null;
            int idx = 0;
            for (GuiEventListener child : MC.screen.children()) {
                if (creative == null || child != creative.searchBox) {
                    arr.put(cx, idx++, arr, widgetToJs(cx, thisObj, child));
                }
            }
            if (creative != null) {
                JsonArray entries = new JsonArray();
                appendCreativeElements(creative, entries::add);
                for (var entry : entries) {
                    Scriptable obj = cx.newObject(thisObj);
                    entry.getAsJsonObject().entrySet().forEach(property -> {
                        var value = property.getValue().getAsJsonPrimitive();
                        Object jsValue;
                        if (value.isBoolean()) jsValue = value.getAsBoolean();
                        else if (value.isNumber()) jsValue = value.getAsInt();
                        else jsValue = value.getAsString();
                        obj.put(cx, property.getKey(), obj, jsValue);
                    });
                    arr.put(cx, idx++, arr, obj);
                }
            }
            return arr;
        });
    }

    private static void appendCreativeElements(CreativeModeInventoryScreen screen, Consumer<JsonObject> append) {
        for (CreativeModeTab tab : screen.getCurrentPage().getVisibleTabs()) {
            JsonObject entry = new JsonObject();
            entry.addProperty("type", "CreativeModeTab");
            entry.addProperty("id", BuiltInRegistries.CREATIVE_MODE_TAB.getKey(tab).toString());
            entry.addProperty("text", tab.getDisplayName().getString());
            entry.addProperty("selected", tab == CreativeModeInventoryScreen.selectedTab);
            append.accept(entry);
        }

        EditBox searchBox = screen.searchBox;
        if (searchBox.visible) {
            JsonObject entry = widgetToJson(searchBox);
            entry.addProperty("id", "searchBox");
            entry.addProperty("value", searchBox.getValue());
            append.accept(entry);
        }

        if (screen.isInventoryOpen()) return;
        // The first five rows of the picker menu are its item grid.
        for (int i = 0; i < 5 * 9; i++) {
            var slot = screen.getMenu().getSlot(i);
            var stack = slot.getItem();
            JsonObject entry = new JsonObject();
            entry.addProperty("type", "CreativeSlot");
            entry.addProperty("slot", i);
            entry.addProperty("x", screen.getGuiLeft() + slot.x);
            entry.addProperty("y", screen.getGuiTop() + slot.y);
            entry.addProperty("width", 16);
            entry.addProperty("height", 16);
            entry.addProperty("count", stack.getCount());
            if (!stack.isEmpty()) {
                entry.addProperty("id", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
                entry.addProperty("text", stack.getHoverName().getString());
            }
            append.accept(entry);
        }
    }

    private static Scriptable widgetToJs(Context cx, Scriptable scope, GuiEventListener w) {
        Scriptable o = cx.newObject(scope);
        o.put(cx, "type", o, w.getClass().getSimpleName());
        if (w instanceof AbstractWidget aw) {
            o.put(cx, "x", o, aw.getX());
            o.put(cx, "y", o, aw.getY());
            o.put(cx, "width", o, aw.getWidth());
            o.put(cx, "height", o, aw.getHeight());
            o.put(cx, "text", o, aw.getMessage().getString());
            o.put(cx, "active", o, aw.active);
            o.put(cx, "visible", o, aw.visible);
        }
        return o;
    }

    public static boolean clickButton(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String target = cx.toString(args[0]);
        return clickButtonByMatch(target) != null;
    }

    public static JsonObject clickButtonByMatch(String target) {
        String needle = target.toLowerCase(Locale.ROOT);
        return ScriptEngine.submitToGameThread(() -> {
            net.minecraft.client.gui.screens.Screen screen = MC.screen;
            if (screen == null) return null;
            AbstractWidget found = findWidget(screen.children(), needle);
            if (found == null) return null;
            double cx2 = found.getX() + found.getWidth() / 2.0;
            double cy2 = found.getY() + found.getHeight() / 2.0;
            JsonObject info = new JsonObject();
            info.addProperty("type", found.getClass().getSimpleName());
            info.addProperty("text", found.getMessage().getString());
            info.addProperty("x", found.getX());
            info.addProperty("y", found.getY());
            screen.mouseClicked(cx2, cy2, 0);
            if (MC.screen == screen) {
                screen.mouseReleased(cx2, cy2, 0);
            }
            return info;
        });
    }

    private static AbstractWidget findWidget(List<? extends GuiEventListener> list, String needle) {
        for (GuiEventListener g : list) {
            if (g instanceof AbstractWidget aw && aw.visible) {
                String txt = aw.getMessage().getString().toLowerCase(Locale.ROOT);
                String cls = aw.getClass().getSimpleName().toLowerCase(Locale.ROOT);
                if (txt.contains(needle) || cls.contains(needle)) {
                    return aw;
                }
            }
            if (g instanceof ContainerEventHandler ceh) {
                AbstractWidget nested = findWidget(ceh.children(), needle);
                if (nested != null) return nested;
            }
        }
        return null;
    }

    public static boolean selectListItem(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String target = cx.toString(args[0]);
        return selectListItemByMatch(target);
    }

    public static boolean selectListItemByMatch(String target) {
        String needle = target.toLowerCase(Locale.ROOT);
        return ScriptEngine.submitToGameThread(() -> {
            net.minecraft.client.gui.screens.Screen screen = MC.screen;
            if (screen == null) return false;
            for (GuiEventListener g : screen.children()) {
                if (g instanceof AbstractSelectionList<?> list) {
                    for (int i = 0; i < list.children().size(); i++) {
                        Object entryObj = list.children().get(i);
                        String entryText = entryObj instanceof AbstractWidget aw
                                ? aw.getMessage().getString()
                                : String.valueOf(entryObj);
                        if (entryText.toLowerCase(Locale.ROOT).contains(needle)) {
                            list.setSelected(null);
                            double cy = list.getTop() + 4 - list.getScrollAmount() + i * 20.0 + 6.0;
                            double cx2 = list.getRowLeft() + list.getRowWidth() / 2.0;
                            screen.mouseClicked(cx2, cy, 0);
                            if (MC.screen == screen) {
                                screen.mouseReleased(cx2, cy, 0);
                            }
                            return true;
                        }
                    }
                }
            }
            return false;
        });
    }

    public static void click(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int btn = args.length > 2 ? InputInjector.parseMouseButton(cx.toString(args[2])) : 0;
        InputInjector.clickAtPixels(x, y, btn);
    }

    public static void pressKey(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String key = cx.toString(args[0]);
        double hold = args.length > 1 ? ((Number) args[1]).doubleValue() : 0.0;
        InputInjector.pressKey(key, hold);
    }

    public static void hotkey(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        InputInjector.hotkey(cx.toString(args[0]));
    }

    public static void typeText(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String text = cx.toString(args[0]);
        boolean enter = args.length > 1 && cx.toBoolean(args[1]);
        InputInjector.typeText(text, enter);
    }

    public static void pasteText(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        typeText(cx, thisObj, args, funObj);
    }

    public static void scroll(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        double delta = ((Number) args[0]).doubleValue();
        int x = args.length > 1 ? ((Number) args[1]).intValue() : 500;
        int y = args.length > 2 ? ((Number) args[2]).intValue() : 500;
        InputInjector.scrollAtPixels(x, y, delta);
    }

    public static void mouseDrag(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int x1 = ((Number) args[0]).intValue();
        int y1 = ((Number) args[1]).intValue();
        int x2 = ((Number) args[2]).intValue();
        int y2 = ((Number) args[3]).intValue();
        int btn = args.length > 4 ? InputInjector.parseMouseButton(cx.toString(args[4])) : 0;
        InputInjector.dragPixels(x1, y1, x2, y2, btn);
    }
}
