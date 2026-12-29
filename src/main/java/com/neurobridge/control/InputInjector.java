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
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Direct Forge-mapped screen and game input injector.
 * Works cleanly inside GUI screens and in-game without fragile reflection on obfuscated methods.
 */
public final class InputInjector {
    private static final Map<String, Integer> KEY_MAP = new HashMap<>();

    /** Upper bound on a single pressKey hold, so a script cannot block a caller for minutes. */
    private static final double MAX_HOLD_SECONDS = 10.0;
    /** A zero hold still has to last one tick, otherwise press and release land in the same tick. */
    private static final long MIN_HOLD_MS = 50L;

    /**
     * GLFW keys currently held by this injector, mapped to whether the human already held
     * them before we pressed. Touched on the client thread only.
     */
    private static final Map<Integer, Boolean> INJECTED_KEYS = new LinkedHashMap<>();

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

    /**
     * Remembers that we are about to press {@code glfwKey}, together with whether the human
     * already held it down physically. Client thread only.
     */
    private static void markInjected(long window, int glfwKey) {
        boolean humanHolds = GLFW.glfwGetKey(window, glfwKey) == GLFW.GLFW_PRESS;
        INJECTED_KEYS.putIfAbsent(glfwKey, humanHolds);
    }

    /**
     * Releases one key we injected and restores the state it had before, so a key the player
     * is holding is not cancelled by the bot. Returns false when the key is not ours. Client
     * thread only.
     *
     * @param alwaysSendRelease send the GLFW release event even without an open screen, matching
     *                          the historical behaviour of {@link #hotkey(String)}; screen
     *                          handlers such as F3 track their own pressed state from it
     */
    private static boolean releaseInjected(int glfwKey, boolean alwaysSendRelease) {
        Boolean humanHolds = INJECTED_KEYS.remove(glfwKey);
        if (humanHolds == null) return false;

        Minecraft mc = Minecraft.getInstance();
        InputConstants.Key icKey = InputConstants.getKey(glfwKey, 0);
        if (Boolean.TRUE.equals(humanHolds)) {
            // Still held by the human: restore the flag and do not fake a release event.
            KeyMapping.set(icKey, true);
            return true;
        }
        KeyMapping.set(icKey, false);
        if (mc.getWindow() != null && (alwaysSendRelease || mc.screen != null)) {
            mc.keyboardHandler.keyPress(mc.getWindow().getWindow(), glfwKey, 0, GLFW.GLFW_RELEASE, 0);
        }
        return true;
    }

    /**
     * Releases everything this injector still holds. Called from the script abort path and on
     * logout, because an aborted {@code submitToGameThread} can otherwise skip the release and
     * leave a key pressed forever.
     */
    public static void releaseAllInjected() {
        Minecraft mc = Minecraft.getInstance();
        if (!mc.isSameThread()) {
            try {
                ScriptEngine.submitToGameThread(InputInjector::releaseAllInjected);
            } catch (RuntimeException ignored) {
                // Cancelled or timed out: nothing else can be done from this thread.
            }
            return;
        }
        if (INJECTED_KEYS.isEmpty()) return;
        for (Integer glfwKey : new java.util.ArrayList<>(INJECTED_KEYS.keySet())) {
            releaseInjected(glfwKey, true);
        }
    }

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

    static double scaleToGui(double coord, double sourceSize, double guiSize) {
        return sourceSize > 0 ? coord * (guiSize / sourceSize) : coord;
    }

    /**
     * Converts framebuffer pixels into GUI-scaled coordinates for Screen callbacks.
     */
    private static double toGuiX(Minecraft mc, double pixelX) {
        return scaleToGui(pixelX, mc.getWindow().getWidth(), mc.getWindow().getGuiScaledWidth());
    }

    private static double toGuiY(Minecraft mc, double pixelY) {
        return scaleToGui(pixelY, mc.getWindow().getHeight(), mc.getWindow().getGuiScaledHeight());
    }

    private static double cursorToGuiX(Minecraft mc) {
        var win = mc.getWindow();
        double xpos = mc.mouseHandler.xpos();
        return win != null ? scaleToGui(xpos, win.getScreenWidth(), win.getGuiScaledWidth()) : xpos;
    }

    private static double cursorToGuiY(Minecraft mc) {
        var win = mc.getWindow();
        double ypos = mc.mouseHandler.ypos();
        return win != null ? scaleToGui(ypos, win.getScreenHeight(), win.getGuiScaledHeight()) : ypos;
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
                KeyMapping mapping = button == 0 ? mc.options.keyAttack
                        : (button == 1 ? mc.options.keyUse : null);
                if (mapping != null) {
                    InputConstants.Key icKey = mapping.getKey();
                    // Restore whatever the human was doing instead of forcing the key up.
                    boolean wasDown = mapping.isDown();
                    mapping.setDown(true);
                    KeyMapping.click(icKey);
                    mapping.setDown(wasDown);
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

    public static void scrollAtCursor(double delta) {
        ScriptEngine.submitToGameThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            Screen screen = mc.screen;
            if (screen != null) {
                screen.mouseScrolled(cursorToGuiX(mc), cursorToGuiY(mc), delta);
            } else if (mc.player != null) {
                mc.player.getInventory().swapPaint(delta);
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
        double hold = Math.max(0.0, Math.min(holdSeconds, MAX_HOLD_SECONDS));

        ScriptEngine.submitToGameThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.getWindow() == null) return;
            long win = mc.getWindow().getWindow();
            // Record the human's state first: this is the only place that still knows it.
            markInjected(win, glfwKey);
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

        try {
            Thread.sleep(hold <= 0.0 ? MIN_HOLD_MS : (long) (hold * 1000.0));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            // Best effort. When the script was cancelled, submitToGameThread throws before
            // queueing anything; the guaranteed release then happens on the game thread via
            // PlayerController.stopAll() -> InputInjector.releaseAllInjected().
            try {
                ScriptEngine.submitToGameThread(() -> releaseInjected(glfwKey, false));
            } catch (RuntimeException ignored) {
                // see PlayerController.stopAll()
            }
        }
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
            if (mc.getWindow() == null) return;
            long win = mc.getWindow().getWindow();
            for (int k : keys) {
                if (k == GLFW.GLFW_KEY_UNKNOWN) continue;
                markInjected(win, k);
                KeyMapping.set(InputConstants.getKey(k, 0), true);
                mc.keyboardHandler.keyPress(win, k, 0, GLFW.GLFW_PRESS, finalMods);
            }
            for (int i = keys.length - 1; i >= 0; i--) {
                int k = keys[i];
                if (k == GLFW.GLFW_KEY_UNKNOWN) continue;
                // Restores the human's own state instead of clearing the key unconditionally.
                releaseInjected(k, true);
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
