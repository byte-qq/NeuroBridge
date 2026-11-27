package com.neurobridge.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.neurobridge.control.InputInjector;
import com.neurobridge.script.ScriptEngine;
import dev.latvian.mods.rhino.Context;
import dev.latvian.mods.rhino.Function;
import dev.latvian.mods.rhino.NativeArray;
import dev.latvian.mods.rhino.Scriptable;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractSelectionList;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Full GUI screen inspection, button/widget clicking, and input simulation JS API ("mc.gui").
 */
@SuppressWarnings("unused")
public final class GuiApi {
    private static final Minecraft MC = Minecraft.getInstance();

    public static final List<String> FUNCTIONS = Arrays.asList(
            "isOpen", "getTitle", "getScreenClass",
            "openInventory", "openChat", "close", "pauseGame",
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
        boolean ok = ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null) return false;
            MC.setScreen(new InventoryScreen(MC.player));
            return true;
        });
        if (ok) ScriptEngine.waitTicks(1);
        return ok;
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

    public static JsonArray enumerateWidgetsJson() {
        return ScriptEngine.submitToGameThread(() -> {
            JsonArray arr = new JsonArray();
            if (MC.screen == null) return arr;
            for (GuiEventListener child : MC.screen.children()) {
                arr.add(widgetToJson(child));
            }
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
            int idx = 0;
            for (GuiEventListener child : MC.screen.children()) {
                arr.put(cx, idx++, arr, widgetToJs(cx, thisObj, child));
            }
            return arr;
        });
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
