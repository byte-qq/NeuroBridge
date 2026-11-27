package com.neurobridge.script;

import com.mojang.logging.LogUtils;
import dev.latvian.mods.rhino.Context;
import dev.latvian.mods.rhino.Function;
import dev.latvian.mods.rhino.Scriptable;
import net.minecraft.client.Minecraft;
import net.minecraftforge.fml.ModList;
import org.slf4j.Logger;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

/**
 * Dual-mode Baritone bridge:
 * 1) Native BaritoneAPI reflection (searches multiple classloaders, no static failure cache).
 * 2) Client chat fallback ("#cmd") if an obfuscated/standalone build stripped baritone.api.BaritoneAPI.
 */
@SuppressWarnings("unused")
public final class BaritoneBridge {
    private static final Logger LOGGER = LogUtils.getLogger();

    public static final List<String> FUNCTIONS = Arrays.asList(
            "isLoaded", "mode",
            "goal", "gotoNear", "path", "mine", "follow", "farm", "explore",
            "build", "tunnel", "come", "axis", "thisWay", "surface",
            "stop", "cancel", "forceCancel", "pause", "resume",
            "isActive", "isPaused", "paused",
            "command", "setting", "eta", "version"
    );

    private static volatile Class<?> cachedApiClass;

    private BaritoneBridge() {}

    private static Class<?> resolveBaritoneApiClass() {
        if (cachedApiClass != null) return cachedApiClass;
        ClassLoader[] loaders = new ClassLoader[] {
                Thread.currentThread().getContextClassLoader(),
                Minecraft.class.getClassLoader(),
                BaritoneBridge.class.getClassLoader(),
                ClassLoader.getSystemClassLoader()
        };
        for (ClassLoader cl : loaders) {
            if (cl == null) continue;
            try {
                Class<?> cls = Class.forName("baritone.api.BaritoneAPI", true, cl);
                cachedApiClass = cls;
                LOGGER.info("Baritone native API detected via {}", cl.getClass().getName());
                return cls;
            } catch (ClassNotFoundException ignored) {
            }
        }
        return null;
    }

    private static boolean hasStandaloneOrMod() {
        if (resolveBaritoneApiClass() != null) return true;
        if (ModList.get().isLoaded("baritone") || ModList.get().isLoaded("baritones")) return true;
        ClassLoader[] loaders = new ClassLoader[] {
                Thread.currentThread().getContextClassLoader(),
                Minecraft.class.getClassLoader(),
                BaritoneBridge.class.getClassLoader()
        };
        for (ClassLoader cl : loaders) {
            if (cl == null) continue;
            try {
                Class.forName("baritone.api.IBaritoneProvider", false, cl);
                return true;
            } catch (ClassNotFoundException ignored) {
            }
        }
        return false;
    }

    public static boolean isNativeAvailable() {
        return resolveBaritoneApiClass() != null;
    }

    public static boolean isAnyAvailable() {
        return hasStandaloneOrMod();
    }

    private static Object getPrimaryBaritone() {
        Class<?> api = resolveBaritoneApiClass();
        if (api == null) return null;
        return ScriptEngine.submitToGameThread(() -> {
            try {
                Object provider = api.getMethod("getProvider").invoke(null);
                return provider.getClass().getMethod("getPrimaryBaritone").invoke(provider);
            } catch (Exception e) {
                LOGGER.error("Failed to obtain primary Baritone", e);
                return null;
            }
        });
    }

    private static boolean sendChatFallback(String cmd) {
        String full = cmd.startsWith("#") ? cmd : ("#" + cmd);
        return ScriptEngine.submitToGameThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player == null || mc.player.connection == null) return false;
            mc.player.connection.sendChat(full);
            trackCommand(cmd);
            return true;
        });
    }

    private static boolean execCommand(String cmd) {
        Object br = getPrimaryBaritone();
        if (br != null) {
            return ScriptEngine.submitToGameThread(() -> {
                try {
                    Object mgr = br.getClass().getMethod("getCommandManager").invoke(br);
                    boolean executed = (boolean) mgr.getClass().getMethod("execute", String.class).invoke(mgr, cmd);
                    if (executed) trackCommand(cmd);
                    return executed;
                } catch (Exception e) {
                    LOGGER.warn("Native Baritone command failed, falling back to chat: {}", e.getMessage());
                    return false;
                }
            });
        }
        if (hasStandaloneOrMod()) {
            return sendChatFallback(cmd);
        }
        throw new RuntimeException("Baritone is not installed.");
    }

    private static void trackCommand(String command) {
        String verb = command.strip().replaceFirst("^#", "").split("\\s+", 2)[0];
        switch (verb.toLowerCase(java.util.Locale.ROOT)) {
            case "goto", "path", "mine", "follow", "farm", "explore", "build", "tunnel", "come",
                    "axis", "thisway", "surface", "resume" -> ScriptEngine.claimNavigation();
            case "cancel", "stop", "forcecancel" -> ScriptEngine.clearNavigationOwner();
        }
    }

    // ==================== JS API ====================

    public static boolean isLoaded(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return isAnyAvailable();
    }

    public static String mode(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (isNativeAvailable()) return "native";
        if (hasStandaloneOrMod()) return "chat_fallback";
        return "none";
    }

    public static boolean goto_(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (args.length < 3) throw new IllegalArgumentException("br.goto(x, y, z) requires 3 args");
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        return execCommand("goto " + x + " " + y + " " + z);
    }

    public static boolean gotoNear(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (args.length < 3) throw new IllegalArgumentException("br.gotoNear(x, y, z, radius?) requires at least 3 args");
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        int radius = args.length > 3 ? Math.max(0, ((Number) args[3]).intValue()) : 2;
        return gotoNearInternal(x, y, z, radius);
    }

    public static boolean gotoNearInternal(int x, int y, int z, int radius) {
        Object br = getPrimaryBaritone();
        Class<?> api = resolveBaritoneApiClass();
        if (br != null && api != null) {
            return ScriptEngine.submitToGameThread(() -> {
                try {
                    ClassLoader cl = api.getClassLoader();
                    Class<?> goalNearCls = Class.forName("baritone.api.pathing.goals.GoalNear", true, cl);
                    Class<?> goalIface = Class.forName("baritone.api.pathing.goals.Goal", true, cl);
                    Object goal = goalNearCls
                            .getConstructor(net.minecraft.core.BlockPos.class, int.class)
                            .newInstance(new net.minecraft.core.BlockPos(x, y, z), radius);
                    Object cgp = br.getClass().getMethod("getCustomGoalProcess").invoke(br);
                    cgp.getClass().getMethod("setGoalAndPath", goalIface).invoke(cgp, goal);
                    ScriptEngine.claimNavigation();
                    return true;
                } catch (Exception e) {
                    LOGGER.warn("Native GoalNear failed, falling back to #goto: {}", e.getMessage());
                    return execCommand("goto " + x + " " + y + " " + z);
                }
            });
        }
        return execCommand("goto " + x + " " + y + " " + z);
    }

    public static boolean goal(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (args.length == 0) return execCommand("goal clear");
        if (args.length >= 3) {
            int x = ((Number) args[0]).intValue();
            int y = ((Number) args[1]).intValue();
            int z = ((Number) args[2]).intValue();
            return execCommand("goal " + x + " " + y + " " + z);
        }
        return execCommand("goal " + cx.toString(args[0]));
    }

    public static boolean path(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return execCommand("path");
    }

    public static boolean mine(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String blockId = cx.toString(args[0]);
        if (args.length > 1) {
            int count = ((Number) args[1]).intValue();
            return execCommand("mine " + count + " " + blockId);
        }
        return execCommand("mine " + blockId);
    }

    public static boolean follow(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (args.length == 0) return execCommand("follow entities");
        String target = cx.toString(args[0]);
        Object br = getPrimaryBaritone();
        if (br != null) {
            return ScriptEngine.submitToGameThread(() -> {
                try {
                    Object followProc = br.getClass().getMethod("getFollowProcess").invoke(br);
                    Method followMethod = followProc.getClass().getMethod("follow", Predicate.class);
                    Predicate<Object> pred = entity -> {
                        try {
                            String name = entity.getClass().getMethod("getName").invoke(entity).toString();
                            return name.toLowerCase().contains(target.toLowerCase())
                                    || entity.toString().toLowerCase().contains(target.toLowerCase());
                        } catch (Exception e) {
                            return false;
                        }
                    };
                    followMethod.invoke(followProc, pred);
                    ScriptEngine.claimNavigation();
                    return true;
                } catch (Exception e) {
                    return execCommand("follow " + target);
                }
            });
        }
        return execCommand("follow " + target);
    }

    public static boolean farm(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return execCommand(args.length > 0 ? "farm " + ((Number) args[0]).intValue() : "farm");
    }

    public static boolean explore(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (args.length >= 2) {
            return execCommand("explore " + ((Number) args[0]).intValue() + " " + ((Number) args[1]).intValue());
        }
        return execCommand("explore");
    }

    public static boolean build(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String file = cx.toString(args[0]);
        if (args.length >= 4) {
            return execCommand("build " + file + " " + ((Number) args[1]).intValue() + " "
                    + ((Number) args[2]).intValue() + " " + ((Number) args[3]).intValue());
        }
        return execCommand("build " + file);
    }

    public static boolean tunnel(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return execCommand("tunnel");
    }

    public static boolean come(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return execCommand("come");
    }

    public static boolean axis(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return execCommand("axis");
    }

    public static boolean thisWay(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int dist = args.length > 0 ? ((Number) args[0]).intValue() : 10;
        return execCommand("thisway " + dist);
    }

    public static boolean surface(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return execCommand("surface");
    }

    public static boolean stop(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return cancel(cx, thisObj, args, funObj);
    }

    public static boolean cancelInternal() {
        Object br = getPrimaryBaritone();
        if (br != null) {
            return ScriptEngine.submitToGameThread(() -> {
                try {
                    Object pb = br.getClass().getMethod("getPathingBehavior").invoke(br);
                    pb.getClass().getMethod("cancelEverything").invoke(pb);
                    ScriptEngine.clearNavigationOwner();
                    try {
                        Object ioh = br.getClass().getMethod("getInputOverrideHandler").invoke(br);
                        ioh.getClass().getMethod("clearAllKeys").invoke(ioh);
                    } catch (Exception ignored) {
                    }
                    return true;
                } catch (Exception e) {
                    return execCommand("cancel");
                }
            });
        }
        return execCommand("cancel");
    }

    public static boolean cancel(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return cancelInternal();
    }

    public static boolean forceCancel(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        boolean ok = execCommand("forcecancel");
        cancelInternal();
        return ok;
    }

    public static boolean pause(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return execCommand("pause");
    }

    public static boolean resume(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return execCommand("resume");
    }

    public static boolean isActiveInternal() {
        Object br = getPrimaryBaritone();
        if (br == null) return false;
        return ScriptEngine.submitToGameThread(() -> {
            try {
                Object pb = br.getClass().getMethod("getPathingBehavior").invoke(br);
                boolean pathing = (boolean) pb.getClass().getMethod("isPathing").invoke(pb);
                if (pathing) return true;
                Object curPath = pb.getClass().getMethod("getCurrent").invoke(pb);
                if (curPath != null) return true;
                Object pcm = br.getClass().getMethod("getPathingControlManager").invoke(br);
                Object ctrl = pcm.getClass().getMethod("mostRecentInControl").invoke(pcm);
                if (ctrl instanceof java.util.Optional<?> opt && opt.isPresent()) {
                    return true;
                }
                return false;
            } catch (Exception e) {
                return false;
            }
        });
    }

    public static boolean isActive(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return isActiveInternal();
    }

    public static boolean isPaused(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return paused(cx, thisObj, args, funObj);
    }

    public static boolean paused(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        Object br = getPrimaryBaritone();
        if (br == null) return false;
        return ScriptEngine.submitToGameThread(() -> {
            try {
                Object proc = br.getClass().getMethod("getPathingControlManager").invoke(br);
                Object cur = proc.getClass().getMethod("mostRecentInControl").invoke(proc);
                if (cur instanceof java.util.Optional<?> opt && opt.isPresent()) {
                    Object p = opt.get();
                    return p.getClass().getSimpleName().toLowerCase().contains("pause");
                }
            } catch (Exception ignored) {
            }
            return false;
        });
    }

    public static boolean command(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return execCommand(cx.toString(args[0]));
    }

    public static Object setting(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String name = cx.toString(args[0]);
        if (args.length > 1) {
            String val = cx.toString(args[1]);
            return execCommand("set " + name + " " + val);
        }
        Class<?> api = resolveBaritoneApiClass();
        if (api == null) return null;
        return ScriptEngine.submitToGameThread(() -> {
            try {
                Object settings = api.getMethod("getSettings").invoke(null);
                Field f = settings.getClass().getField(name);
                Object settingObj = f.get(settings);
                Field valField = settingObj.getClass().getField("value");
                Object v = valField.get(settingObj);
                return v != null ? v.toString() : null;
            } catch (Exception e) {
                return null;
            }
        });
    }

    public static double eta(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        Object br = getPrimaryBaritone();
        if (br == null) return -1;
        return ScriptEngine.submitToGameThread(() -> {
            try {
                Object pb = br.getClass().getMethod("getPathingBehavior").invoke(br);
                Object opt = pb.getClass().getMethod("ticksRemainingInSegment").invoke(pb);
                if (opt instanceof java.util.Optional<?> o && o.isPresent() && o.get() instanceof Number num) {
                    return num.doubleValue() / 20.0;
                }
            } catch (Exception ignored) {
            }
            return -1.0;
        });
    }

    public static String version(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return mode(cx, thisObj, args, funObj);
    }
}
