package com.neurobridge.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.neurobridge.control.InputInjector;
import com.neurobridge.mcp.ScreenshotCapture;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.ItemStack;
import org.lwjgl.glfw.GLFW;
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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static com.neurobridge.api.ActionResult.*;

/**
 * Full GUI screen inspection, button/widget clicking, and input simulation JS API ("mc.gui").
 */
@SuppressWarnings("unused")
public final class GuiApi {
    private static final Minecraft MC = Minecraft.getInstance();


    private GuiApi() {}

    private static boolean inWorld() {
        return MC.level != null && MC.player != null;
    }

    private static Screen requireScreen() {
        if (MC.screen == null) throw new ApiFailure("blocked", "No GUI screen open");
        return MC.screen;
    }

    /**
     * True when the open screen is the pause menu and the window does not have focus. Vanilla
     * re-opens that menu on the next tick in that state, so a click on it cannot stick; other
     * screens - chests, the inventory, the crafting table - work without focus and are left alone.
     */
    private static boolean unfocusedPause() {
        return MC.screen instanceof PauseScreen && !MC.isWindowActive();
    }

    public static boolean isOpen() {
        return ScriptEngine.submitToGameThread(() -> MC.screen != null);
    }

    public static String getTitle() {
        return ScriptEngine.submitToGameThread(() -> requireScreen().getTitle().getString());
    }

    public static String getScreenClass() {
        return ScriptEngine.submitToGameThread(() -> requireScreen().getClass().getSimpleName());
    }

    public static JsonObject openPlayerInventory() {
        String status = ScriptEngine.submitToGameThread(() -> {
            if (!inWorld()) return NO_WORLD;
            if (MC.player.isSpectator()) return BLOCKED;
            if (!inventoryOpen()) {
                if (MC.player.containerMenu != MC.player.inventoryMenu) MC.player.closeContainer();
                MC.setScreen(new InventoryScreen(MC.player));
            }
            return OK;
        });
        if (!status.isEmpty()) return jsonResult(status);
        ScriptEngine.waitTicks(1);
        return jsonResult(ScriptEngine.submitToGameThread(() -> !inWorld() ? NO_WORLD : verified(inventoryOpen())));
    }

    private static boolean inventoryOpen() {
        return MC.screen instanceof InventoryScreen || MC.screen instanceof CreativeModeInventoryScreen;
    }

    public static JsonObject creativeSearch(Object[] args) {
        if (args.length == 0 || !(args[0] instanceof CharSequence)) return jsonResult(INVALID_ARGUMENT);
        String query = args[0].toString();
        return jsonResult(ScriptEngine.submitToGameThread(() -> {
            if (!inWorld()) return NO_WORLD;
            if (!(MC.screen instanceof CreativeModeInventoryScreen screen)) return BLOCKED;
            CreativeModeTab searchTab = CreativeModeTabs.searchTab();
            if (CreativeModeInventoryScreen.selectedTab != searchTab) screen.selectTab(searchTab);
            EditBox searchBox = screen.searchBox;
            screen.setFocused(searchBox);
            searchBox.setValue(query);
            screen.refreshSearchResults();
            return verified(searchBox.visible && screen.getFocused() == searchBox
                    && searchBox.getValue().equals(query) && CreativeModeInventoryScreen.selectedTab == searchTab);
        }));
    }

    public static JsonObject openChat(Object[] args) {
        if (args.length > 0 && !(args[0] instanceof CharSequence)) return jsonResult(INVALID_ARGUMENT);
        String prefill = args.length == 0 ? "" : args[0].toString();
        if (prefill.length() > 256) return jsonResult(INVALID_ARGUMENT);
        return jsonResult(ScriptEngine.submitToGameThread(() -> {
            if (!inWorld()) return NO_WORLD;
            ChatScreen chat = new ChatScreen(prefill);
            MC.setScreen(chat);
            return verified(MC.screen == chat && chat.getFocused() instanceof EditBox box && box.getValue().equals(prefill));
        }));
    }

    public static JsonObject closeScreen() {
        boolean blocked = ScriptEngine.submitToGameThread(() -> {
            if (MC.screen instanceof PauseScreen && !MC.isWindowActive()) return true;
            if (MC.screen instanceof AbstractContainerScreen<?> && MC.player != null) MC.player.closeContainer();
            if (MC.screen != null) MC.setScreen(null);
            return false;
        });
        if (blocked) {
            JsonObject result = jsonResult(BLOCKED);
            result.addProperty("detail", "window is not focused; the pause menu reopens");
            return result;
        }
        // Only a caller off the game thread can wait; a script closing its own screen cannot.
        if (!MC.isSameThread()) ScriptEngine.waitTicks(1);
        return jsonResult(ScriptEngine.submitToGameThread(() -> verified(MC.screen == null)));
    }

    public static JsonObject pauseGame() {
        return jsonResult(ScriptEngine.submitToGameThread(() -> {
            if (!inWorld()) return NO_WORLD;
            if (!(MC.screen instanceof PauseScreen)) MC.pauseGame(false);
            return verified(MC.screen instanceof PauseScreen);
        }));
    }


    public static String screenshotBase64(Object[] args, boolean option) {
        int maxWidth = args.length > 0 && args[0] instanceof Number n
                ? n.intValue() : ScreenshotCapture.DEFAULT_MAX_WIDTH;
        boolean grid = option;
        return ScreenshotCapture.get().captureBase64(maxWidth, grid);
    }

    public static JsonArray enumerateWidgetsJson(boolean compact) {
        return ScriptEngine.submitToGameThread(() -> {
            requireScreen();
            JsonArray widgets = describeElements();
            return compact ? WidgetPayload.compact(widgets) : widgets;
        });
    }

    public static JsonObject filterWidgetsJson(String kind, String target) {
        if (kind != null && !java.util.Set.of("button", "field", "slot").contains(kind)) {
            throw new IllegalArgumentException("widgetKind must be button, field or slot");
        }
        String needle = target == null ? "" : target.toLowerCase(Locale.ROOT);
        return ScriptEngine.submitToGameThread(() -> {
            requireScreen();
            JsonObject result = new JsonObject();
            result.addProperty("screen", MC.screen.getClass().getName());
            JsonArray matches = new JsonArray();
            if (MC.screen instanceof AbstractContainerScreen<?> container) {
                result.addProperty("menuId", container.getMenu().containerId);
                if (kind == null || kind.equals("slot")) {
                    for (var slot : container.getMenu().slots) {
                        var stack = slot.getItem();
                        String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
                        String name = stack.isEmpty() ? "" : stack.getHoverName().getString();
                        if (!Integer.toString(slot.index).equals(needle)
                                && !id.contains(needle) && !name.toLowerCase(Locale.ROOT).contains(needle)) continue;
                        JsonObject row = new JsonObject();
                        row.addProperty("slot", slot.index);
                        row.addProperty("id", id);
                        row.addProperty("count", stack.getCount());
                        row.addProperty("active", slot.isActive());
                        setBounds(row, container.getGuiLeft() + slot.x, container.getGuiTop() + slot.y, 16, 16);
                        matches.add(row);
                    }
                }
            }
            if (!"slot".equals(kind)) filterControls(MC.screen.children(), kind, needle, matches);
            result.add("widgets", matches);
            return result;
        });
    }

    private static void filterControls(List<? extends GuiEventListener> controls, String kind, String needle, JsonArray matches) {
        for (GuiEventListener control : controls) {
            if (control instanceof AbstractWidget widget
                    && (kind == null || ("field".equals(kind) && control instanceof EditBox)
                    || ("button".equals(kind) && control instanceof net.minecraft.client.gui.components.AbstractButton))) {
                if (widget.getMessage().getString().toLowerCase(Locale.ROOT).contains(needle)
                        || widget.getClass().getSimpleName().toLowerCase(Locale.ROOT).contains(needle)) {
                    matches.add(widgetToJson(widget, true));
                }
            }
            if (control instanceof ContainerEventHandler container) filterControls(container.children(), kind, needle, matches);
        }
    }

    private static JsonArray describeElements() {
        return describeElements(true);
    }

    private static JsonArray describeElements(boolean observeFocus) {
        JsonArray entries = new JsonArray();
        if (MC.screen == null) return entries;
        CreativeModeInventoryScreen creative = MC.screen instanceof CreativeModeInventoryScreen screen ? screen : null;
        for (GuiEventListener child : MC.screen.children()) {
            if (creative == null || child != creative.searchBox) entries.add(widgetToJson(child, observeFocus));
        }
        if (creative != null) appendCreativeElements(creative, observeFocus, entries::add);
        return entries;
    }

    private static JsonObject widgetToJson(GuiEventListener w, boolean observeFocus) {
        JsonObject o = new JsonObject();
        o.addProperty("type", w.getClass().getSimpleName());
        if (w instanceof AbstractWidget aw) {
            setBounds(o, aw.getX(), aw.getY(), aw.getWidth(), aw.getHeight());
            o.addProperty("text", aw.getMessage().getString());
            o.addProperty("active", aw.active);
            o.addProperty("visible", aw.visible);
            if (observeFocus) o.addProperty("focused", aw.isFocused());
            if (aw instanceof EditBox box) o.addProperty("value", box.getValue());
        }
        if (w instanceof AbstractSelectionList<?> list) {
            o.addProperty("selectedIndex", list.children().indexOf(list.getSelected()));
            o.addProperty("scrollAmount", list.getScrollAmount());
        }
        if (!(w instanceof AbstractWidget)) {
            String label = entryText(w);
            if (!label.isBlank()) o.addProperty("text", label);
        }
        if (w instanceof ContainerEventHandler ceh) {
            JsonArray children = new JsonArray();
            for (GuiEventListener c : ceh.children()) {
                children.add(widgetToJson(c, observeFocus));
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

    public static JsonArray getElements() {
        JsonArray elements = ScriptEngine.submitToGameThread(() -> {
            requireScreen();
            return describeElements();
        });
        return elements;
    }

    public static JsonObject clickElement(Object[] args) {
        if (args.length == 0 || !integer(args[0]) || !validButton(args, 1)) return jsonResult(INVALID_ARGUMENT);
        int index = ((Number) args[0]).intValue();
        int button = mouseButton(args, 1);
        ClickAttempt attempt = ScriptEngine.submitToGameThread(() -> {
            if (MC.screen == null || unfocusedPause()) return ClickAttempt.rejected(BLOCKED);
            JsonArray entries = describeElements();
            if (index < 0 || index >= entries.size()) return ClickAttempt.rejected(INVALID_ARGUMENT);
            JsonObject entry = entries.get(index).getAsJsonObject();
            if (button == 0 && MC.screen instanceof CreativeModeInventoryScreen creative
                    && "CreativeModeTab".equals(entry.get("type").getAsString())) {
                var id = net.minecraft.resources.ResourceLocation.tryParse(entry.get("id").getAsString());
                CreativeModeTab tab = id == null ? null : BuiltInRegistries.CREATIVE_MODE_TAB.get(id);
                if (tab == null) return ClickAttempt.rejected(UNKNOWN_ID);
                creative.selectTab(tab);
                return ClickAttempt.rejected(verified(CreativeModeInventoryScreen.selectedTab == tab));
            }
            if (!entry.has("guiX") || entry.has("visible") && !entry.get("visible").getAsBoolean()
                    || entry.has("active") && !entry.get("active").getAsBoolean()) return ClickAttempt.rejected(BLOCKED);
            double x = entry.get("guiX").getAsInt() + entry.get("width").getAsInt() / 2.0;
            double y = entry.get("guiY").getAsInt() + entry.get("height").getAsInt() / 2.0;
            return clickAt(x, y, button, entry.has("value"));
        });
        return jsonResult(verifyClick(attempt));
    }

    private record ClickAttempt(GuiState before, JsonObject widget, String reason) {
        static ClickAttempt rejected(String reason) {
            return new ClickAttempt(null, null, reason);
        }
    }

    private static ClickAttempt clickAt(double x, double y, int button, boolean observeFocus) {
        Screen screen = MC.screen;
        GuiState before = GuiState.capture(observeFocus);
        boolean handled = screen.mouseClicked(x, y, button);
        if (MC.screen == screen) screen.mouseReleased(x, y, button);
        // Some container screens change their menu or cursor stack even if mouseClicked returns false.
        return new ClickAttempt(before, null, handled || before.changed() ? OK : BLOCKED);
    }

    private static String verifyClick(ClickAttempt attempt) {
        if (attempt.before == null || !attempt.reason.isEmpty()) return attempt.reason;
        if (ScriptEngine.submitToGameThread(attempt.before::changed)) return OK;
        ScriptEngine.waitTicks(2);
        return verified(ScriptEngine.submitToGameThread(attempt.before::changed));
    }


    private static void appendCreativeElements(CreativeModeInventoryScreen screen, boolean observeFocus, Consumer<JsonObject> append) {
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
            JsonObject entry = widgetToJson(searchBox, observeFocus);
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

    public static JsonObject clickButton(Object[] args) {
        if (args.length == 0 || !(args[0] instanceof CharSequence)) return jsonResult(INVALID_ARGUMENT);
        return clickButtonByMatch(args[0].toString());
    }

    public static JsonObject clickButtonByMatch(String target) {
        if (target == null || target.isBlank()) return jsonResult(INVALID_ARGUMENT);
        String needle = target.toLowerCase(Locale.ROOT);
        ClickAttempt attempt = ScriptEngine.submitToGameThread(() -> {
            if (MC.screen == null || unfocusedPause()) return ClickAttempt.rejected(BLOCKED);
            AbstractWidget widget = findWidget(MC.screen.children(), needle);
            if (widget == null) return ClickAttempt.rejected(UNKNOWN_ID);
            JsonObject info = widgetToJson(widget, false);
            if (!widget.isActive()) return new ClickAttempt(null, info, BLOCKED);
            ClickAttempt click = clickAt(widget.getX() + widget.getWidth() / 2.0,
                    widget.getY() + widget.getHeight() / 2.0, 0, widget instanceof EditBox);
            return new ClickAttempt(click.before, info, click.reason);
        });
        JsonObject outcome = jsonResult(verifyClick(attempt));
        if (attempt.widget != null) outcome.add("widget", attempt.widget);
        return outcome;
    }

    private static AbstractWidget findWidget(List<? extends GuiEventListener> list, String needle) {
        AbstractWidget unavailable = null;
        for (GuiEventListener listener : list) {
            if (listener instanceof AbstractWidget widget && widget.visible
                    && (widget.getMessage().getString().toLowerCase(Locale.ROOT).contains(needle)
                        || widget.getClass().getSimpleName().toLowerCase(Locale.ROOT).contains(needle))) {
                if (widget.isActive()) return widget;
                if (unavailable == null) unavailable = widget;
            }
            if (listener instanceof ContainerEventHandler container) {
                AbstractWidget found = findWidget(container.children(), needle);
                if (found != null && found.isActive()) return found;
                if (unavailable == null) unavailable = found;
            }
        }
        return unavailable;
    }

    public static JsonObject selectListItem(Object[] args) {
        if (args.length == 0 || !(args[0] instanceof CharSequence)) return jsonResult(INVALID_ARGUMENT);
        return selectListItemByMatch(args[0].toString());
    }

    private record ListMatch(AbstractSelectionList<?> list, GuiEventListener entry, int index, String text) {}

    public static JsonObject selectListItemByMatch(String target) {
        if (target == null || target.isBlank()) return jsonResult(INVALID_ARGUMENT);
        String needle = target.toLowerCase(Locale.ROOT);
        return ScriptEngine.submitToGameThread(() -> {
            Screen screen = MC.screen;
            if (screen == null) return jsonResult(BLOCKED);
            ListMatch match = findListItem(screen.children(), needle);
            if (match == null) return jsonResult(UNKNOWN_ID);
            var list = match.list;
            if (list.getSelected() != match.entry) {
                int middle = (list.getTop() + list.getBottom()) / 2;
                double y = (list.getRowTop(match.index) + list.getRowBottom(match.index)) / 2.0;
                if (y < list.getTop() || y >= list.getBottom()) {
                    list.setScrollAmount(list.getScrollAmount() + y - middle);
                    y = (list.getRowTop(match.index) + list.getRowBottom(match.index)) / 2.0;
                }
                double x = (list.getRowLeft() + list.getRowRight()) / 2.0;
                if (!list.isMouseOver(x, y)) return jsonResult(BLOCKED);
                screen.mouseClicked(x, y, 0);
                if (MC.screen == screen) screen.mouseReleased(x, y, 0);
            }
            JsonObject outcome = jsonResult(verified(list.getSelected() == match.entry));
            outcome.addProperty("text", match.text);
            outcome.addProperty("index", match.index);
            return outcome;
        });
    }

    private static ListMatch findListItem(List<? extends GuiEventListener> children, String needle) {
        for (GuiEventListener child : children) {
            if (child instanceof AbstractSelectionList<?> list) {
                for (int i = 0; i < list.children().size(); i++) {
                    GuiEventListener entry = list.children().get(i);
                    String text = entryText(entry);
                    if (!text.isBlank() && text.toLowerCase(Locale.ROOT).contains(needle)) {
                        return new ListMatch(list, entry, i, text);
                    }
                }
            } else if (child instanceof ContainerEventHandler container) {
                ListMatch found = findListItem(container.children(), needle);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static String entryText(GuiEventListener entry) {
        if (entry instanceof ObjectSelectionList.Entry<?> item) return item.getNarration().getString();
        if (entry instanceof ContainerEventHandler container) {
            return container.children().stream().filter(AbstractWidget.class::isInstance).map(AbstractWidget.class::cast)
                    .map(widget -> widget.getMessage().getString()).collect(Collectors.joining(" "));
        }
        return "";
    }

    private record GuiState(Screen screen, JsonArray widgets, Object menu, List<CompoundTag> slots,
                            boolean observeFocus) {
        static GuiState capture(boolean observeFocus) {
            if (MC.player == null) return new GuiState(MC.screen, describeElements(observeFocus), null, List.of(), observeFocus);
            var menu = MC.player.containerMenu;
            List<CompoundTag> inventory = new ArrayList<>();
            inventory.add(new CompoundTag());
            inventory.get(0).putInt("selected", MC.player.getInventory().selected);
            inventory.add(menu.getCarried().save(new CompoundTag()));
            for (ItemStack item : menu.getItems()) inventory.add(item.save(new CompoundTag()));
            return new GuiState(MC.screen, describeElements(observeFocus), menu, inventory, observeFocus);
        }

        boolean changed() {
            if (screen != MC.screen) return true;
            return !equals(capture(observeFocus));
        }
    }

    private static JsonObject inject(boolean requireGui, Runnable event) {
        GuiState before = ScriptEngine.submitToGameThread(() -> GuiState.capture(true));
        if (before.screen == null) {
            if (!ScriptEngine.submitToGameThread(GuiApi::inWorld)) return jsonResult(NO_WORLD);
            if (requireGui) return jsonResult(BLOCKED);
        }
        event.run();
        return jsonResult(verifyClick(new ClickAttempt(before, null, OK)));
    }

    private static boolean validButton(Object[] args, int index) {
        if (args.length <= index) return true;
        if (!(args[index] instanceof CharSequence)) return false;
        return switch (args[index].toString().trim().toLowerCase(Locale.ROOT)) {
            case "left", "right", "middle" -> true;
            default -> false;
        };
    }

    private static int mouseButton(Object[] args, int index) {
        return args.length > index ? InputInjector.parseMouseButton(args[index].toString().trim()) : 0;
    }

    public static JsonObject click(Object[] args) {
        if (args.length < 2 || !integer(args[0]) || !integer(args[1]) || !validButton(args, 2)) {
            return jsonResult(INVALID_ARGUMENT);
        }
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        if (!validPixel(x, y)) return jsonResult(INVALID_ARGUMENT);
        int button = mouseButton(args, 2);
        return inject(false, () -> InputInjector.clickAtPixels(x, y, button));
    }

    private static boolean validPixel(int x, int y) {
        return ScriptEngine.submitToGameThread(() -> x >= 0 && y >= 0
                && x < MC.getWindow().getWidth() && y < MC.getWindow().getHeight());
    }

    public static JsonObject pressKey(Object[] args) {
        if (args.length == 0 || !(args[0] instanceof CharSequence) || args.length > 1 && !finiteNumber(args[1])) {
            return jsonResult(INVALID_ARGUMENT);
        }
        String key = args[0].toString();
        double hold = args.length > 1 ? ((Number) args[1]).doubleValue() : 0;
        if (InputInjector.resolveGlfwKey(key) == GLFW.GLFW_KEY_UNKNOWN || hold < 0) return jsonResult(INVALID_ARGUMENT);
        return inject(false, () -> InputInjector.pressKey(key, hold));
    }

    public static JsonObject hotkey(Object[] args) {
        if (args.length == 0 || !(args[0] instanceof CharSequence)) return jsonResult(INVALID_ARGUMENT);
        String keys = args[0].toString();
        if (Arrays.stream(keys.split(",", -1)).anyMatch(key -> InputInjector.resolveGlfwKey(key) == GLFW.GLFW_KEY_UNKNOWN)) {
            return jsonResult(INVALID_ARGUMENT);
        }
        return inject(false, () -> InputInjector.hotkey(keys));
    }

    public static JsonObject typeText(Object[] args, boolean option) {
        if (args.length == 0 || !(args[0] instanceof CharSequence)) return jsonResult(INVALID_ARGUMENT);
        String text = args[0].toString();
        boolean enter = option;
        return inject(true, () -> InputInjector.typeText(text, enter));
    }

    public static JsonObject scroll(Object[] args) {
        if (args.length == 0 || !finiteNumber(args[0]) || args.length > 1 && !integer(args[1])
                || args.length > 2 && !integer(args[2])) return jsonResult(INVALID_ARGUMENT);
        double delta = ((Number) args[0]).doubleValue();
        int x = args.length > 1 ? ((Number) args[1]).intValue()
                : ScriptEngine.submitToGameThread(() -> MC.getWindow().getWidth() / 2);
        int y = args.length > 2 ? ((Number) args[2]).intValue()
                : ScriptEngine.submitToGameThread(() -> MC.getWindow().getHeight() / 2);
        if (!validPixel(x, y)) return jsonResult(INVALID_ARGUMENT);
        return inject(false, () -> InputInjector.scrollAtPixels(x, y, delta));
    }

    public static JsonObject mouseDrag(Object[] args) {
        if (args.length < 4 || !integer(args[0]) || !integer(args[1]) || !integer(args[2]) || !integer(args[3])
                || !validButton(args, 4)) return jsonResult(INVALID_ARGUMENT);
        int x1 = ((Number) args[0]).intValue();
        int y1 = ((Number) args[1]).intValue();
        int x2 = ((Number) args[2]).intValue();
        int y2 = ((Number) args[3]).intValue();
        if (!validPixel(x1, y1) || !validPixel(x2, y2)) return jsonResult(INVALID_ARGUMENT);
        int button = mouseButton(args, 4);
        return inject(true, () -> InputInjector.dragPixels(x1, y1, x2, y2, button));
    }
}
