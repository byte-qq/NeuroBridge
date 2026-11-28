package com.neurobridge.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.neurobridge.control.InputInjector;
import com.neurobridge.mcp.ScreenshotCapture;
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

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Full GUI screen inspection, button/widget clicking, and input simulation JS API ("mc.gui").
 */
@SuppressWarnings("unused")
public final class GuiApi {
    private static final Minecraft MC = Minecraft.getInstance();

    public static final List<String> FUNCTIONS = Arrays.asList(
            "isOpen", "getTitle", "getScreenClass",
            "openInventory", "openChat", "close", "pauseGame",
            "creativeSearch", "screenshotBase64",
            "getElements", "clickElement", "click", "clickButton", "selectListItem",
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
        int maxWidth = args.length > 0 && args[0] instanceof Number n
                ? n.intValue() : ScreenshotCapture.DEFAULT_MAX_WIDTH;
        boolean grid = args.length > 1 && cx.toBoolean(args[1]);
        return ScreenshotCapture.get().captureBase64(maxWidth, grid);
    }

    public static JsonArray enumerateWidgetsJson() {
        return ScriptEngine.submitToGameThread(GuiApi::describeElements);
    }

    private static JsonArray describeElements() {
        JsonArray entries = new JsonArray();
        if (MC.screen == null) return entries;
        CreativeModeInventoryScreen creative = MC.screen instanceof CreativeModeInventoryScreen screen ? screen : null;
        for (GuiEventListener child : MC.screen.children()) {
            if (creative == null || child != creative.searchBox) entries.add(widgetToJson(child));
        }
        if (creative != null) appendCreativeElements(creative, entries::add);
        return entries;
    }

    private static JsonObject widgetToJson(GuiEventListener w) {
        JsonObject o = new JsonObject();
        o.addProperty("type", w.getClass().getSimpleName());
        if (w instanceof AbstractWidget aw) {
            setBounds(o, aw.getX(), aw.getY(), aw.getWidth(), aw.getHeight());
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

    private static void setBounds(JsonObject entry, int x, int y, int width, int height) {
        entry.addProperty("x", x);
        entry.addProperty("y", y);
        entry.addProperty("width", width);
        entry.addProperty("height", height);
        entry.addProperty("guiX", x);
        entry.addProperty("guiY", y);
        var window = MC.getWindow();
        double scaleX = (double) window.getWidth() / window.getGuiScaledWidth();
        double scaleY = (double) window.getHeight() / window.getGuiScaledHeight();
        int left = (int) Math.ceil(x * scaleX);
        int top = (int) Math.ceil(y * scaleY);
        entry.addProperty("pxX", left);
        entry.addProperty("pxY", top);
        entry.addProperty("pxWidth", (int) Math.ceil((x + width) * scaleX) - left);
        entry.addProperty("pxHeight", (int) Math.ceil((y + height) * scaleY) - top);
    }

    public static Scriptable getElements(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return (Scriptable) toJs(cx, thisObj, enumerateWidgetsJson());
    }

    private static Object toJs(Context cx, Scriptable scope, JsonElement entry) {
        if (entry.isJsonArray()) {
            NativeArray array = (NativeArray) cx.newArray(scope, 0);
            int index = 0;
            for (JsonElement element : entry.getAsJsonArray()) {
                array.put(cx, index++, array, toJs(cx, scope, element));
            }
            return array;
        }
        if (entry.isJsonObject()) {
            Scriptable obj = cx.newObject(scope);
            entry.getAsJsonObject().entrySet().forEach(property ->
                    obj.put(cx, property.getKey(), obj, toJs(cx, scope, property.getValue())));
            return obj;
        }
        var value = entry.getAsJsonPrimitive();
        if (value.isBoolean()) return value.getAsBoolean();
        if (value.isNumber()) return value.getAsInt();
        return value.getAsString();
    }

    public static boolean clickElement(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (args.length == 0 || !(args[0] instanceof Number number)) return false;
        int index = number.intValue();
        if (index < 0 || index != number.doubleValue()) return false;
        int button = args.length > 1 ? InputInjector.parseMouseButton(cx.toString(args[1])) : 0;
        return ScriptEngine.submitToGameThread(() -> {
            JsonArray entries = describeElements();
            if (index >= entries.size()) return false;
            JsonObject entry = entries.get(index).getAsJsonObject();
            if (button == 0 && MC.screen instanceof CreativeModeInventoryScreen creative
                    && "CreativeModeTab".equals(entry.get("type").getAsString())) {
                var id = net.minecraft.resources.ResourceLocation.tryParse(entry.get("id").getAsString());
                creative.selectTab(BuiltInRegistries.CREATIVE_MODE_TAB.get(id));
                return true;
            }
            if (!entry.has("guiX") || (entry.has("visible") && !entry.get("visible").getAsBoolean())
                    || (entry.has("active") && !entry.get("active").getAsBoolean())) return false;
            double x = entry.get("guiX").getAsInt() + entry.get("width").getAsInt() / 2.0;
            double y = entry.get("guiY").getAsInt() + entry.get("height").getAsInt() / 2.0;
            InputInjector.clickAtGui(x, y, button);
            return true;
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
            setBounds(entry, screen.getGuiLeft() + slot.x, screen.getGuiTop() + slot.y, 16, 16);
            entry.addProperty("count", stack.getCount());
            if (!stack.isEmpty()) {
                entry.addProperty("id", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
                entry.addProperty("text", stack.getHoverName().getString());
            }
            append.accept(entry);
        }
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
            setBounds(info, found.getX(), found.getY(), found.getWidth(), found.getHeight());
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
