package com.neurobridge.script;

import com.mojang.logging.LogUtils;
import dev.latvian.mods.rhino.Context;
import dev.latvian.mods.rhino.Function;
import dev.latvian.mods.rhino.Scriptable;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.fml.ModList;
import org.slf4j.Logger;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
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
            "goal", "gotoNear", "waitUntil", "path", "mine", "follow", "farm", "explore",
            "build", "tunnel", "come", "axis", "thisWay", "surface",
            "stop", "cancel", "forceCancel", "pause", "resume",
            "isActive", "isPaused", "paused",
            "command", "setting", "eta", "version"
    );

    private enum BaritoneState {
        ACTIVE,
        IDLE,
        UNAVAILABLE,
        ERROR
    }

    private record StateCheck(BaritoneState state, String detail) {
        static StateCheck active() {
            return new StateCheck(BaritoneState.ACTIVE, "");
        }

        static StateCheck idle() {
            return new StateCheck(BaritoneState.IDLE, "");
        }

        static StateCheck unavailable(String detail) {
            return new StateCheck(BaritoneState.UNAVAILABLE, detail);
        }

        static StateCheck error(String detail) {
            return new StateCheck(BaritoneState.ERROR, detail);
        }
    }

    private record KnownGoal(int x, int y, int z, double maxDistance) {}

    private static volatile Class<?> cachedApiClass;
    private static volatile boolean loggerHooked;
    private static volatile KnownGoal activeKnownGoal;
    private static volatile long lastNavStartMs = 0L;
    private static volatile String lastBaritoneError = "";

    private BaritoneBridge() {}

    public static String getLastBaritoneError() {
        return lastBaritoneError;
    }

    private static String describeException(Throwable t) {
        Throwable root = t;
        while (root instanceof java.lang.reflect.InvocationTargetException ite && ite.getCause() != null) {
            root = ite.getCause();
        }
        String msg = root.getMessage();
        return (msg != null && !msg.isBlank())
                ? (root.getClass().getSimpleName() + ": " + msg)
                : root.getClass().getSimpleName();
    }

    private static void markNavigationStarted() {
        lastNavStartMs = System.currentTimeMillis();
        lastBaritoneError = "";
    }

    private static void setKnownGoal(int x, int y, int z, double maxDistance) {
        activeKnownGoal = new KnownGoal(x, y, z, maxDistance);
        lastNavStartMs = System.currentTimeMillis();
        lastBaritoneError = "";
    }

    private static void clearKnownGoal(boolean markStart) {
        activeKnownGoal = null;
        if (markStart) {
            lastNavStartMs = System.currentTimeMillis();
            lastBaritoneError = "";
        }
    }

    private static double distanceToKnownGoal(KnownGoal goal) {
        if (goal == null) return 0.0;
        return ScriptEngine.submitToGameThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player == null || mc.level == null) return -1.0;
            Vec3 pos = mc.player.position();
            return pos.distanceTo(new Vec3(goal.x() + 0.5, goal.y() + 0.5, goal.z() + 0.5));
        });
    }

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
                hookLoggerOnce(cls);
                return cls;
            } catch (ClassNotFoundException ignored) {
            }
        }
        return null;
    }

    private static synchronized void hookLoggerOnce(Class<?> api) {
        if (loggerHooked || api == null) return;
        loggerHooked = true;
        try {
            Object settings = api.getMethod("getSettings").invoke(null);
            Field loggerField = settings.getClass().getField("logger");
            Object settingObj = loggerField.get(settings);
            Field valField = settingObj.getClass().getField("value");
            @SuppressWarnings("unchecked")
            Consumer<Component> prev = (Consumer<Component>) valField.get(settingObj);
            Consumer<Component> wrapped = comp -> {
                if (comp != null) {
                    TelemetryTracker.get().onBaritoneMessage(comp.getString());
                }
                if (prev != null) {
                    prev.accept(comp);
                }
            };
            valField.set(settingObj, wrapped);
            LOGGER.info("Hooked Baritone logger into NeuroBridge telemetry.");
        } catch (Exception e) {
            LOGGER.warn("Could not hook Baritone logger: {}", e.getMessage());
        }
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
                lastBaritoneError = describeException(e);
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
                    lastBaritoneError = describeException(e);
                    LOGGER.warn("Native Baritone command failed, falling back to chat: {}", lastBaritoneError);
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
        setKnownGoal(x, y, z, 2.5);
        boolean ok = execCommand("goto " + x + " " + y + " " + z);
        if (!ok) clearKnownGoal(false);
        return ok;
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
        setKnownGoal(x, y, z, Math.max(2.0, radius + 1.5));
        Object br = getPrimaryBaritone();
        Class<?> api = resolveBaritoneApiClass();
        if (br != null && api != null) {
            boolean ok = ScriptEngine.submitToGameThread(() -> {
                try {
                    ClassLoader cl = api.getClassLoader();
                    Class<?> goalNearCls = Class.forName("baritone.api.pathing.goals.GoalNear", true, cl);
                    Class<?> goalIface = Class.forName("baritone.api.pathing.goals.Goal", true, cl);
                    Object goal = goalNearCls
                            .getConstructor(BlockPos.class, int.class)
                            .newInstance(new BlockPos(x, y, z), radius);
                    Object cgp = br.getClass().getMethod("getCustomGoalProcess").invoke(br);
                    cgp.getClass().getMethod("setGoalAndPath", goalIface).invoke(cgp, goal);
                    ScriptEngine.claimNavigation();
                    return true;
                } catch (Exception e) {
                    LOGGER.warn("Native GoalNear failed, falling back to #goto: {}", e.getMessage());
                    return execCommand("goto " + x + " " + y + " " + z);
                }
            });
            if (!ok) clearKnownGoal(false);
            return ok;
        }
        boolean ok = execCommand("goto " + x + " " + y + " " + z);
        if (!ok) clearKnownGoal(false);
        return ok;
    }

    public static boolean goal(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (args.length == 0) {
            clearKnownGoal(false);
            return execCommand("goal clear");
        }
        if (args.length >= 3) {
            int x = ((Number) args[0]).intValue();
            int y = ((Number) args[1]).intValue();
            int z = ((Number) args[2]).intValue();
            setKnownGoal(x, y, z, 2.5);
            boolean ok = execCommand("goal " + x + " " + y + " " + z);
            if (!ok) clearKnownGoal(false);
            return ok;
        }
        clearKnownGoal(false);
        return execCommand("goal " + cx.toString(args[0]));
    }

    public static boolean path(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        markNavigationStarted();
        return execCommand("path");
    }

    public static boolean mine(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        clearKnownGoal(true);
        String blockId = cx.toString(args[0]);
        if (args.length > 1) {
            int count = ((Number) args[1]).intValue();
            return execCommand("mine " + count + " " + blockId);
        }
        return execCommand("mine " + blockId);
    }

    public static boolean follow(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        clearKnownGoal(true);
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
        clearKnownGoal(true);
        return execCommand(args.length > 0 ? "farm " + ((Number) args[0]).intValue() : "farm");
    }

    public static boolean explore(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        clearKnownGoal(true);
        if (args.length >= 2) {
            return execCommand("explore " + ((Number) args[0]).intValue() + " " + ((Number) args[1]).intValue());
        }
        return execCommand("explore");
    }

    public static boolean build(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        clearKnownGoal(true);
        String file = cx.toString(args[0]);
        if (args.length >= 4) {
            return execCommand("build " + file + " " + ((Number) args[1]).intValue() + " "
                    + ((Number) args[2]).intValue() + " " + ((Number) args[3]).intValue());
        }
        return execCommand("build " + file);
    }

    public static boolean tunnel(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        clearKnownGoal(true);
        return execCommand("tunnel");
    }

    public static boolean come(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        clearKnownGoal(true);
        return execCommand("come");
    }

    public static boolean axis(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        clearKnownGoal(true);
        return execCommand("axis");
    }

    public static boolean thisWay(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        clearKnownGoal(true);
        int dist = args.length > 0 ? ((Number) args[0]).intValue() : 10;
        return execCommand("thisway " + dist);
    }

    public static boolean surface(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        clearKnownGoal(true);
        return execCommand("surface");
    }

    public static boolean stop(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return cancel(cx, thisObj, args, funObj);
    }

    public static boolean cancelInternal() {
        clearKnownGoal(false);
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
        clearKnownGoal(false);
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

    private static StateCheck queryBaritoneState() {
        if (!isAnyAvailable()) {
            return StateCheck.unavailable("Baritone is not installed.");
        }
        Class<?> api = resolveBaritoneApiClass();
        if (api == null) {
            String detail = "Baritone native API (baritone.api.BaritoneAPI) is unavailable in "
                    + mode(null, null, null, null) + " mode; cannot observe Baritone state.";
            lastBaritoneError = detail;
            return StateCheck.error(detail);
        }
        try {
            return ScriptEngine.submitToGameThread(() -> {
                try {
                    Object provider = api.getMethod("getProvider").invoke(null);
                    if (provider == null) {
                        String detail = "BaritoneAPI.getProvider() returned null";
                        lastBaritoneError = detail;
                        return StateCheck.error(detail);
                    }
                    Object br = provider.getClass().getMethod("getPrimaryBaritone").invoke(provider);
                    if (br == null) {
                        String detail = "IBaritoneProvider.getPrimaryBaritone() returned null";
                        lastBaritoneError = detail;
                        return StateCheck.error(detail);
                    }
                    Object pb = br.getClass().getMethod("getPathingBehavior").invoke(br);
                    if (pb == null) {
                        String detail = "IBaritone.getPathingBehavior() returned null";
                        lastBaritoneError = detail;
                        return StateCheck.error(detail);
                    }
                    boolean pathing = (boolean) pb.getClass().getMethod("isPathing").invoke(pb);
                    if (pathing) return StateCheck.active();
                    Object curPath = pb.getClass().getMethod("getCurrent").invoke(pb);
                    if (curPath != null) return StateCheck.active();
                    Object pcm = br.getClass().getMethod("getPathingControlManager").invoke(br);
                    if (pcm == null) {
                        String detail = "IBaritone.getPathingControlManager() returned null";
                        lastBaritoneError = detail;
                        return StateCheck.error(detail);
                    }
                    Object ctrl = pcm.getClass().getMethod("mostRecentInControl").invoke(pcm);
                    if (ctrl instanceof java.util.Optional<?> opt && opt.isPresent()) {
                        return StateCheck.active();
                    }
                    return StateCheck.idle();
                } catch (Exception | LinkageError e) {
                    String detail = describeException(e);
                    lastBaritoneError = detail;
                    LOGGER.warn("Failed to read Baritone state: {}", detail);
                    return StateCheck.error(detail);
                }
            });
        } catch (Exception e) {
            String detail = describeException(e);
            lastBaritoneError = detail;
            LOGGER.warn("Failed to query Baritone state on game thread: {}", detail);
            return StateCheck.error(detail);
        }
    }

    public static boolean isActiveInternal() {
        return queryBaritoneState().state() == BaritoneState.ACTIVE;
    }

    public static boolean isActive(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return isActiveInternal();
    }

    /**
     * Fast check safe for ClientTickEvent: returns true only when Baritone is actively pathing and NOT paused.
     */
    public static boolean isActuallyNavigatingFast() {
        Class<?> api = cachedApiClass;
        if (api == null) return false;
        if (!Minecraft.getInstance().isSameThread()) {
            return isActiveInternal();
        }
        try {
            Object provider = api.getMethod("getProvider").invoke(null);
            if (provider == null) return false;
            Object br = provider.getClass().getMethod("getPrimaryBaritone").invoke(provider);
            if (br == null) return false;
            Object pb = br.getClass().getMethod("getPathingBehavior").invoke(br);
            if (pb == null) return false;
            boolean pathing = (boolean) pb.getClass().getMethod("isPathing").invoke(pb);
            if (!pathing) return false;
            Object pcm = br.getClass().getMethod("getPathingControlManager").invoke(br);
            if (pcm == null) return false;
            Object ctrl = pcm.getClass().getMethod("mostRecentInControl").invoke(pcm);
            if (ctrl instanceof java.util.Optional<?> opt && opt.isPresent()) {
                if (opt.get().getClass().getSimpleName().toLowerCase().contains("pause")) {
                    return false;
                }
            }
            return true;
        } catch (Exception | LinkageError e) {
            String detail = describeException(e);
            if (!detail.equals(lastBaritoneError)) {
                lastBaritoneError = detail;
                LOGGER.warn("Fast Baritone state check failed: {}", detail);
            }
            return false;
        }
    }

    /**
     * waitUntil(timeoutSec?, stallSec?, failOnWarning?)
     * Smart Baritone waiter that distinguishes Baritone unavailability/reflection errors from idle state,
     * checks warnings before completion, verifies known coordinate goals, and requires either an observed
     * active sample or a verified coordinate goal before reporting completion.
     */
    public static Scriptable waitUntil(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        double timeoutSec = args.length > 0 && args[0] instanceof Number n ? n.doubleValue() : 15.0;
        double stallSec = args.length > 1 && args[1] instanceof Number n2 ? n2.doubleValue() : 4.0;
        boolean failOnWarning = args.length <= 2 || cx.toBoolean(args[2]);

        long startMs = System.currentTimeMillis();
        long warnSinceMs = (lastNavStartMs > 0L && startMs - lastNavStartMs <= 10_000L) ? lastNavStartMs : startMs;
        KnownGoal expectedGoal = activeKnownGoal;
        long timeoutMs = (long) (Math.max(0.5, timeoutSec) * 1000.0);
        long deadline = startMs + timeoutMs;
        long graceMs = Math.max(2000L, timeoutMs / 3L);
        long startGraceDeadline = Math.min(deadline, startMs + graceMs);
        long stallMs = (long) (Math.max(0.0, stallSec) * 1000.0);

        String reason = "completed";
        boolean ok = true;
        String detail = "";
        boolean sawActive = false;

        if (ScriptEngine.get().isAborted()) {
            cancelInternal();
            ok = false;
            reason = "aborted";
            detail = "Script aborted";
        } else {
            StateCheck initialCheck = queryBaritoneState();
            if (initialCheck.state() == BaritoneState.UNAVAILABLE) {
                ok = false;
                reason = "baritone_unavailable";
                detail = initialCheck.detail();
            } else if (initialCheck.state() == BaritoneState.ERROR) {
                ok = false;
                reason = "baritone_reflection_error";
                detail = initialCheck.detail();
            } else {
                if (initialCheck.state() == BaritoneState.ACTIVE) {
                    sawActive = true;
                }
                ScriptEngine.waitTicks(3);
                while (true) {
                    if (ScriptEngine.get().isAborted()) {
                        cancelInternal();
                        ok = false;
                        reason = "aborted";
                        detail = "Script aborted";
                        break;
                    }
                    // Check warnings BEFORE Baritone state: if Baritone logged "Unable to path" and already stopped,
                    // it must fail fast as baritone_warning rather than returning a false "completed".
                    if (failOnWarning) {
                        String warn = TelemetryTracker.get().getLatestWarningSince(warnSinceMs);
                        if (warn != null) {
                            cancelInternal();
                            ok = false;
                            reason = "baritone_warning";
                            detail = warn;
                            break;
                        }
                    }
                    StateCheck stateCheck = queryBaritoneState();
                    if (stateCheck.state() == BaritoneState.UNAVAILABLE) {
                        ok = false;
                        reason = "baritone_unavailable";
                        detail = stateCheck.detail();
                        break;
                    }
                    if (stateCheck.state() == BaritoneState.ERROR) {
                        cancelInternal();
                        ok = false;
                        reason = "baritone_reflection_error";
                        detail = stateCheck.detail();
                        break;
                    }
                    if (stateCheck.state() == BaritoneState.ACTIVE) {
                        sawActive = true;
                    } else {
                        // IDLE
                        if (expectedGoal != null) {
                            double dist = distanceToKnownGoal(expectedGoal);
                            if (dist < 0) {
                                ok = false;
                                reason = "goal_not_reached";
                                detail = "Player/world not ready while verifying target ("
                                        + expectedGoal.x() + ", " + expectedGoal.y() + ", " + expectedGoal.z() + ")";
                                activeKnownGoal = null;
                                break;
                            }
                            if (dist > expectedGoal.maxDistance()) {
                                ok = false;
                                reason = "goal_not_reached";
                                detail = String.format(Locale.ROOT,
                                        "Baritone stopped %.1f blocks from target (%d, %d, %d) [max=%.1f]",
                                        dist, expectedGoal.x(), expectedGoal.y(), expectedGoal.z(), expectedGoal.maxDistance());
                                activeKnownGoal = null;
                                break;
                            }
                            activeKnownGoal = null;
                            ok = true;
                            reason = "completed";
                            break;
                        }
                        if (sawActive) {
                            activeKnownGoal = null;
                            ok = true;
                            reason = "completed";
                            break;
                        }
                        long now = System.currentTimeMillis();
                        if (now >= deadline) {
                            cancelInternal();
                            ok = false;
                            reason = "timeout";
                            detail = "Exceeded " + timeoutSec + "s";
                            break;
                        }
                        if (now >= startGraceDeadline) {
                            // Do not call cancelInternal(): Baritone may still be scanning before starting movement.
                            ok = false;
                            reason = "baritone_not_started";
                            detail = "Baritone never became active (no active navigation sample observed)";
                            break;
                        }
                    }
                    if (stallMs > 0 && TelemetryTracker.get().getCurrentStallMs() >= stallMs) {
                        cancelInternal();
                        ok = false;
                        reason = "stalled";
                        detail = "No movement for " + String.format(Locale.ROOT, "%.1fs", TelemetryTracker.get().getCurrentStallMs() / 1000.0);
                        break;
                    }
                    if (System.currentTimeMillis() >= deadline) {
                        cancelInternal();
                        ok = false;
                        reason = "timeout";
                        detail = "Exceeded " + timeoutSec + "s";
                        break;
                    }
                    ScriptEngine.waitTicks(2);
                }
            }
        }

        Scriptable res = cx.newObject(thisObj);
        res.put(cx, "ok", res, ok);
        res.put(cx, "reason", res, reason);
        res.put(cx, "detail", res, detail);
        res.put(cx, "elapsedMs", res, System.currentTimeMillis() - startMs);
        return res;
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
        String raw = cx.toString(args[0]).trim();
        String normalized = raw.startsWith("#") ? raw.substring(1).trim() : raw;
        String[] parts = normalized.split("\\s+");
        String verb = parts.length > 0 ? parts[0].toLowerCase(Locale.ROOT) : "";
        if (("goto".equals(verb) || "goal".equals(verb)) && parts.length >= 4) {
            try {
                int x = Integer.parseInt(parts[1]);
                int y = Integer.parseInt(parts[2]);
                int z = Integer.parseInt(parts[3]);
                setKnownGoal(x, y, z, 2.5);
            } catch (NumberFormatException e) {
                clearKnownGoal(true);
            }
        } else if ("path".equals(verb) || "resume".equals(verb) || "pause".equals(verb)) {
            markNavigationStarted();
        } else {
            clearKnownGoal(!"set".equals(verb));
        }
        return execCommand(raw);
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
        var baritone = ModList.get().getModContainerById("baritone");
        if (baritone.isEmpty()) {
            baritone = ModList.get().getModContainerById("baritones");
        }
        if (baritone.isPresent()) {
            return baritone.get().getModInfo().getVersion().toString();
        }
        for (var modInfo : ModList.get().getMods()) {
            if (modInfo.getModId().toLowerCase(Locale.ROOT).contains("baritone")) {
                return modInfo.getVersion().toString();
            }
        }
        Class<?> api = resolveBaritoneApiClass();
        if (api != null) {
            Package pkg = api.getPackage();
            String impl = pkg != null ? pkg.getImplementationVersion() : null;
            if (impl != null && !impl.isBlank()) {
                return impl;
            }
            return "standalone";
        }
        if (hasStandaloneOrMod()) {
            return "standalone";
        }
        throw new IllegalStateException("Baritone is not installed");
    }
}
