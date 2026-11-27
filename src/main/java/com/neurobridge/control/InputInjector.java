package com.neurobridge.control;

import com.mojang.blaze3d.platform.InputConstants;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import org.lwjgl.glfw.GLFW;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Direct Forge-mapped screen and game input injector.
 * Works cleanly inside GUI screens and in-game without fragile reflection on obfuscated methods.
 */
public final class InputInjector {
    private static final Map<String, Integer> KEY_MAP = new HashMap<>();

    static {
        for (char c = 'A'; c <= 'Z'; c++) {
            KEY_MAP.put(String.valueOf(c), GLFW.GLFW_KEY_A + (c - 'A'));
        }
        for (char c = '0'; c <= '9'; c++) {
            KEY_MAP.put(String.valueOf(c), GLFW.GLFW_KEY_0 + (c - '0'));
        }
        for (int i = 1; i <= 12; i++) {
            KEY_MAP.put("F" + i, GLFW.GLFW_KEY_F1 + (i - 1));
        }
        KEY_MAP.put("SPACE", GLFW.GLFW_KEY_SPACE);
        KEY_MAP.put("ENTER", GLFW.GLFW_KEY_ENTER);
        KEY_MAP.put("RETURN", GLFW.GLFW_KEY_ENTER);
        KEY_MAP.put("ESC", GLFW.GLFW_KEY_ESCAPE);
        KEY_MAP.put("ESCAPE", GLFW.GLFW_KEY_ESCAPE);
        KEY_MAP.put("TAB", GLFW.GLFW_KEY_TAB);
        KEY_MAP.put("BACKSPACE", GLFW.GLFW_KEY_BACKSPACE);
        KEY_MAP.put("DELETE", GLFW.GLFW_KEY_DELETE);
        KEY_MAP.put("SHIFT", GLFW.GLFW_KEY_LEFT_SHIFT);
        KEY_MAP.put("LSHIFT", GLFW.GLFW_KEY_LEFT_SHIFT);
        KEY_MAP.put("RSHIFT", GLFW.GLFW_KEY_RIGHT_SHIFT);
        KEY_MAP.put("CTRL", GLFW.GLFW_KEY_LEFT_CONTROL);
        KEY_MAP.put("CONTROL", GLFW.GLFW_KEY_LEFT_CONTROL);
        KEY_MAP.put("ALT", GLFW.GLFW_KEY_LEFT_ALT);
        KEY_MAP.put("UP", GLFW.GLFW_KEY_UP);
        KEY_MAP.put("DOWN", GLFW.GLFW_KEY_DOWN);
        KEY_MAP.put("LEFT", GLFW.GLFW_KEY_LEFT);
        KEY_MAP.put("RIGHT", GLFW.GLFW_KEY_RIGHT);
        KEY_MAP.put("HOME", GLFW.GLFW_KEY_HOME);
        KEY_MAP.put("END", GLFW.GLFW_KEY_END);
        KEY_MAP.put("PAGEUP", GLFW.GLFW_KEY_PAGE_UP);
        KEY_MAP.put("PAGEDOWN", GLFW.GLFW_KEY_PAGE_DOWN);
    }

    private InputInjector() {}

    public static int resolveGlfwKey(String name) {
        if (name == null || name.isEmpty()) return GLFW.GLFW_KEY_UNKNOWN;
        String upper = name.trim().toUpperCase(Locale.ROOT);
        Integer mapped = KEY_MAP.get(upper);
        if (mapped != null) return mapped;
        try {
            return Integer.parseInt(upper);
        } catch (NumberFormatException ignored) {
            return GLFW.GLFW_KEY_UNKNOWN;
        }
    }

    public static int parseMouseButton(String button) {
        if (button == null) return 0;
        return switch (button.toLowerCase(Locale.ROOT)) {
            case "right", "1" -> 1;
            case "middle", "2" -> 2;
            default -> 0;
        };
    }

    /**
     * Converts pixel coordinates (screenshot space) into GUI-scaled coordinates for Screen callbacks.
     */
    private static double toGuiX(Minecraft mc, double pixelX) {
        double screenW = mc.getWindow().getScreenWidth();
        double guiW = mc.getWindow().getGuiScaledWidth();
        return screenW > 0 ? pixelX * (guiW / screenW) : pixelX;
    }

    private static double toGuiY(Minecraft mc, double pixelY) {
        double screenH = mc.getWindow().getScreenHeight();
        double guiH = mc.getWindow().getGuiScaledHeight();
        return screenH > 0 ? pixelY * (guiH / screenH) : pixelY;
    }

    public static void clickAtPixels(int pixelX, int pixelY, int button) {
        ScriptEngine.submitToGameThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            double gx = toGuiX(mc, pixelX);
            double gy = toGuiY(mc, pixelY);
            Screen screen = mc.screen;
            if (screen != null) {
                screen.mouseClicked(gx, gy, button);
                if (mc.screen == screen) {
                    screen.mouseReleased(gx, gy, button);
                }
            } else if (mc.player != null && mc.gameMode != null) {
                if (button == 0) {
                    mc.options.keyAttack.setDown(true);
                    KeyMapping.click(mc.options.keyAttack.getKey());
                    mc.options.keyAttack.setDown(false);
                } else if (button == 1) {
                    mc.options.keyUse.setDown(true);
                    KeyMapping.click(mc.options.keyUse.getKey());
                    mc.options.keyUse.setDown(false);
                }
            }
        });
    }

    public static void clickAtGui(double guiX, double guiY, int button) {
        ScriptEngine.submitToGameThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            Screen screen = mc.screen;
            if (screen != null) {
                screen.mouseClicked(guiX, guiY, button);
                if (mc.screen == screen) {
                    screen.mouseReleased(guiX, guiY, button);
                }
            }
        });
    }

    public static void dragPixels(int x1, int y1, int x2, int y2, int button) {
        ScriptEngine.submitToGameThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            Screen screen = mc.screen;
            if (screen == null) return;
            double gx1 = toGuiX(mc, x1), gy1 = toGuiY(mc, y1);
            double gx2 = toGuiX(mc, x2), gy2 = toGuiY(mc, y2);
            screen.mouseClicked(gx1, gy1, button);
            int steps = 8;
            for (int i = 1; i <= steps; i++) {
                double cx = gx1 + (gx2 - gx1) * i / steps;
                double cy = gy1 + (gy2 - gy1) * i / steps;
                double dx = (gx2 - gx1) / steps;
                double dy = (gy2 - gy1) / steps;
                screen.mouseDragged(cx, cy, button, dx, dy);
            }
            if (mc.screen == screen) {
                screen.mouseReleased(gx2, gy2, button);
            }
        });
    }

    public static void scrollAtPixels(int pixelX, int pixelY, double delta) {
        ScriptEngine.submitToGameThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            Screen screen = mc.screen;
            if (screen != null) {
                screen.mouseScrolled(toGuiX(mc, pixelX), toGuiY(mc, pixelY), delta);
            } else if (mc.player != null) {
                mc.player.getInventory().swapPaint(delta);
            }
        });
    }

    public static void pressKey(String keyName, double holdSeconds) {
        int glfwKey = resolveGlfwKey(keyName);
        if (glfwKey == GLFW.GLFW_KEY_UNKNOWN) {
            throw new IllegalArgumentException("Unknown key: " + keyName);
        }

        ScriptEngine.submitToGameThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            long win = mc.getWindow().getWindow();
            if (mc.screen != null) {
                mc.keyboardHandler.keyPress(win, glfwKey, 0, GLFW.GLFW_PRESS, 0);
            } else {
                // Direct handling for key in-game actions so E, T, ESC always work reliably
                InputConstants.Key icKey = InputConstants.getKey(glfwKey, 0);
                if (mc.options.keyInventory.matches(glfwKey, 0) && mc.player != null) {
                    mc.setScreen(new InventoryScreen(mc.player));
                    return;
                }
                if (mc.options.keyChat.matches(glfwKey, 0) && mc.player != null) {
                    mc.setScreen(new ChatScreen(""));
                    return;
                }
                if (glfwKey == GLFW.GLFW_KEY_ESCAPE) {
                    mc.pauseGame(false);
                    return;
                }
                KeyMapping.set(icKey, true);
                KeyMapping.click(icKey);
                mc.keyboardHandler.keyPress(win, glfwKey, 0, GLFW.GLFW_PRESS, 0);
            }
        });

        if (holdSeconds > 0) {
            try {
                Thread.sleep((long) (holdSeconds * 1000.0));
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }

        ScriptEngine.submitToGameThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            long win = mc.getWindow().getWindow();
            InputConstants.Key icKey = InputConstants.getKey(glfwKey, 0);
            KeyMapping.set(icKey, false);
            if (mc.screen != null) {
                mc.keyboardHandler.keyPress(win, glfwKey, 0, GLFW.GLFW_RELEASE, 0);
            }
        });
    }

    public static void hotkey(String commaSeparated) {
        String[] parts = commaSeparated.split(",");
        int[] keys = new int[parts.length];
        int mods = 0;
        for (int i = 0; i < parts.length; i++) {
            int k = resolveGlfwKey(parts[i]);
            keys[i] = k;
            if (k == GLFW.GLFW_KEY_LEFT_SHIFT || k == GLFW.GLFW_KEY_RIGHT_SHIFT) mods |= GLFW.GLFW_MOD_SHIFT;
            if (k == GLFW.GLFW_KEY_LEFT_CONTROL || k == GLFW.GLFW_KEY_RIGHT_CONTROL) mods |= GLFW.GLFW_MOD_CONTROL;
            if (k == GLFW.GLFW_KEY_LEFT_ALT || k == GLFW.GLFW_KEY_RIGHT_ALT) mods |= GLFW.GLFW_MOD_ALT;
        }
        final int finalMods = mods;
        ScriptEngine.submitToGameThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            long win = mc.getWindow().getWindow();
            for (int k : keys) {
                if (k == GLFW.GLFW_KEY_UNKNOWN) continue;
                InputConstants.Key ic = InputConstants.getKey(k, 0);
                KeyMapping.set(ic, true);
                mc.keyboardHandler.keyPress(win, k, 0, GLFW.GLFW_PRESS, finalMods);
            }
            for (int i = keys.length - 1; i >= 0; i--) {
                int k = keys[i];
                if (k == GLFW.GLFW_KEY_UNKNOWN) continue;
                InputConstants.Key ic = InputConstants.getKey(k, 0);
                KeyMapping.set(ic, false);
                mc.keyboardHandler.keyPress(win, k, 0, GLFW.GLFW_RELEASE, 0);
            }
        });
    }

    public static void typeText(String text, boolean pressEnter) {
        ScriptEngine.submitToGameThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            long win = mc.getWindow().getWindow();
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (mc.screen != null) {
                    mc.screen.charTyped(c, 0);
                }
            }
            if (pressEnter) {
                mc.keyboardHandler.keyPress(win, GLFW.GLFW_KEY_ENTER, 0, GLFW.GLFW_PRESS, 0);
                mc.keyboardHandler.keyPress(win, GLFW.GLFW_KEY_ENTER, 0, GLFW.GLFW_RELEASE, 0);
            }
        });
    }
}
