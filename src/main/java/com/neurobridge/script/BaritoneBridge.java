package com.neurobridge.script;

import com.neurobridge.combat.CombatGuard;

import com.google.gson.JsonObject;
import com.mojang.logging.LogUtils;
import com.neurobridge.config.NeuroConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.fml.ModList;
import org.slf4j.Logger;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Dual-mode Baritone bridge:
 * 1) Native BaritoneAPI reflection (searches multiple classloaders, no static failure cache).
 * 2) Client chat fallback ("#cmd") if an obfuscated/standalone build stripped baritone.api.BaritoneAPI.
 */
@SuppressWarnings("unused")
public final class BaritoneBridge {
    private static final class LogHolder {
        static final Logger LOGGER = LogUtils.getLogger();
    }

    private static void warnScoped(String format, Object... args) {
        try {
            LogHolder.LOGGER.warn(format, args);
        } catch (LinkageError ignored) {
            // Plain JVM unit tests run without Mojang LogUtils on the classpath.
        }
    }
    private static BuildSettings activeBuild;
    private static final StackWalker PLACEMENT_STACK = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);


    private enum BaritoneState {
        ACTIVE,
        GUARD_PAUSED,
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

    record KnownGoal(int x, int y, int z, double maxDistance) {}
    record NativeNavigation(Object baritone, Object expectedProcess, Object expectedGoal) {}
    record NativeSnapshot(Object process, Object goal, boolean idle, boolean readable) {
        static final NativeSnapshot UNREADABLE = new NativeSnapshot(null, null, false, false);
    }

    enum CleanupAction { CANCEL, DROP_MARKERS, IGNORE }

    /**
     * Single source of truth for navigation ownership markers. Retiring a completed tracked path
     * clears the goal, native identity and script claim together on the game thread so a later
     * replacement path can never be cancelled using stale state.
     */
    static final class OwnershipState {
        volatile Object scriptOwner;
        volatile KnownGoal knownGoal;
        volatile NativeNavigation nativeNav;
        volatile boolean requiresNativeProof;

        void claimTracked(Object owner, KnownGoal goal, NativeNavigation nav) {
            this.scriptOwner = owner;
            this.knownGoal = goal;
            this.nativeNav = nav;
            this.requiresNativeProof = true;
        }

        void claimGoal(KnownGoal goal) {
            this.knownGoal = goal;
            this.nativeNav = null;
            this.requiresNativeProof = false;
        }

        void setNative(Object owner, KnownGoal goal, NativeNavigation nav, boolean requireProof) {
            this.scriptOwner = owner;
            this.knownGoal = goal;
            this.nativeNav = nav;
            this.requiresNativeProof = requireProof;
        }

        void clearAll() {
            this.scriptOwner = null;
            this.knownGoal = null;
            this.nativeNav = null;
            this.requiresNativeProof = false;
        }

        boolean clearIfCurrent(Object expectedOwner, KnownGoal expectedGoal, NativeNavigation expectedNav) {
            if (expectedOwner != null && this.scriptOwner != expectedOwner) return false;
            if (expectedGoal != null && this.knownGoal != expectedGoal) return false;
            if (expectedNav != null && this.nativeNav != expectedNav) return false;
            clearAll();
            return true;
        }

        boolean canCancelOwned(Object currentOwner, boolean scriptOwns, KnownGoal expectedGoal,
                               NativeNavigation expectedNav, NativeSnapshot live) {
            if (!scriptOwns) return false;
            if (currentOwner != null && this.scriptOwner != null && this.scriptOwner != currentOwner) return false;
            if (expectedGoal != null && this.knownGoal != expectedGoal) return false;
            boolean needProof = this.requiresNativeProof || expectedNav != null;
            NativeNavigation ref = expectedNav != null ? expectedNav : this.nativeNav;
            if (needProof) {
                return ref != null && matchesNativeNavigation(ref, live);
            }
            if (ref != null) {
                return matchesNativeNavigation(ref, live);
            }
            // Legacy command dispatch without native goal/process evidence (e.g. br.mine, build, follow).
            return true;
        }

        boolean retireIfCurrent(Object expectedOwner, boolean scriptOwns, KnownGoal expectedGoal,
                                NativeNavigation expectedNav, NativeSnapshot live, boolean checkNativeProof) {
            if (expectedOwner != null && this.scriptOwner != null && this.scriptOwner != expectedOwner) return false;
            if (expectedGoal != null && this.knownGoal != expectedGoal) return false;
            if (expectedNav != null && this.nativeNav != expectedNav) return false;
            boolean needProof = checkNativeProof && (this.requiresNativeProof || expectedNav != null);
            NativeNavigation ref = expectedNav != null ? expectedNav : this.nativeNav;
            if (needProof && (ref == null || !matchesNativeNavigation(ref, live))) return false;
            if (checkNativeProof && ref != null && !matchesNativeNavigation(ref, live)) return false;
            if (expectedOwner != null && !scriptOwns) return false;
            clearAll();
            return true;
        }

        CleanupAction decideDeferredCleanup(Object expectedOwner, NativeSnapshot live) {
            if (expectedOwner != null && this.scriptOwner != null && this.scriptOwner != expectedOwner) {
                return CleanupAction.IGNORE;
            }
            if (this.requiresNativeProof) {
                if (this.nativeNav == null || !matchesNativeNavigation(this.nativeNav, live)) {
                    clearAll();
                    return CleanupAction.DROP_MARKERS;
                }
                return CleanupAction.CANCEL;
            }
            if (this.nativeNav != null && !matchesNativeNavigation(this.nativeNav, live)) {
                clearAll();
                return CleanupAction.DROP_MARKERS;
            }
            return CleanupAction.CANCEL;
        }
    }

    private static volatile Class<?> cachedApiClass;
    private static volatile boolean loggerHooked;
    private static final OwnershipState OWNERSHIP = new OwnershipState();
    private static volatile long lastNavStartMs = 0L;
    private static volatile String lastBaritoneError = "";
    private static volatile int appliedFailureTimeoutMs = Integer.MIN_VALUE;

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
        OWNERSHIP.claimGoal(new KnownGoal(x, y, z, maxDistance));
        lastNavStartMs = System.currentTimeMillis();
        lastBaritoneError = "";
    }

    private static void clearKnownGoal(boolean markStart) {
        OWNERSHIP.clearAll();
        if (markStart) {
            lastNavStartMs = System.currentTimeMillis();
            lastBaritoneError = "";
        }
    }

    private static NativeSnapshot readNativeSnapshot(Object br) {
        if (br == null) return NativeSnapshot.UNREADABLE;
        try {
            Object pb = br.getClass().getMethod("getPathingBehavior").invoke(br);
            Object pcm = br.getClass().getMethod("getPathingControlManager").invoke(br);
            if (pb == null || pcm == null) return NativeSnapshot.UNREADABLE;
            Object goal = pb.getClass().getMethod("getGoal").invoke(pb);
            boolean pathing = Boolean.TRUE.equals(pb.getClass().getMethod("isPathing").invoke(pb));
            Object current = pb.getClass().getMethod("getCurrent").invoke(pb);
            Object ctrl = pcm.getClass().getMethod("mostRecentInControl").invoke(pcm);
            Object process = (ctrl instanceof java.util.Optional<?> opt && opt.isPresent()) ? opt.get() : null;
            boolean idle = !pathing && current == null && (process == null || isPauseProcess(process));
            return new NativeSnapshot(process, goal, idle, true);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return NativeSnapshot.UNREADABLE;
        }
    }

    /**
     * Pure ownership decision shared by wait loops, {@code cancelOwned}, {@code protectedApproach}
     * and deferred {@code ScriptEngine.stopNavigation} cleanup.
     */
    static boolean matchesNativeNavigation(NativeNavigation expected, NativeSnapshot live) {
        if (expected == null) return false;
        if (live == null || !live.readable()) return false;
        Object currentProcess = live.process();
        Object currentGoal = live.goal();
        if (currentProcess != null && isPauseProcess(currentProcess)) {
            return expected.expectedGoal() == null || currentGoal == expected.expectedGoal();
        }
        if (live.idle()) {
            return currentGoal == null || expected.expectedGoal() == null || currentGoal == expected.expectedGoal();
        }
        if (expected.expectedProcess() != null && currentProcess != expected.expectedProcess()) {
            return false;
        }
        if (expected.expectedGoal() != null && currentGoal != expected.expectedGoal()) {
            return false;
        }
        return true;
    }

    static boolean decideOwnedCancellation(boolean scriptOwns, KnownGoal expectedGoal, KnownGoal currentGoal,
                                           NativeNavigation expectedNative, NativeSnapshot live) {
        if (!scriptOwns) return false;
        if (expectedGoal != null && currentGoal != expectedGoal) return false;
        return matchesNativeNavigation(expectedNative, live);
    }

    private static boolean verifyOwnedNavigationOnGameThread(KnownGoal expectedGoal, NativeNavigation expectedNative,
                                                             boolean requireNativeProof) {
        NativeNavigation ref = expectedNative != null ? expectedNative : OWNERSHIP.nativeNav;
        if (requireNativeProof && ref == null) return false;
        NativeSnapshot live = ref != null ? readNativeSnapshot(ref.baritone()) : null;
        return OWNERSHIP.canCancelOwned(ScriptEngine.currentRunOwner(), ScriptEngine.ownsNavigation(),
                expectedGoal, expectedNative, live);
    }

    private static boolean verifyOwnedNavigationOnGameThread(KnownGoal expectedGoal, NativeNavigation expectedNative) {
        return verifyOwnedNavigationOnGameThread(expectedGoal, expectedNative, false);
    }

    private static boolean retireNavigationOnGameThread(Object expectedOwner, KnownGoal expectedGoal,
                                                        NativeNavigation expectedNative, boolean checkNativeProof) {
        return ScriptEngine.submitToGameThread(() -> {
            NativeNavigation ref = expectedNative != null ? expectedNative : OWNERSHIP.nativeNav;
            NativeSnapshot live = (checkNativeProof && ref != null) ? readNativeSnapshot(ref.baritone()) : null;
            boolean scriptOwns = expectedOwner == null || ScriptEngine.matchesRunOwner(expectedOwner);
            boolean retired = OWNERSHIP.retireIfCurrent(expectedOwner, scriptOwns, expectedGoal, expectedNative,
                    live, checkNativeProof);
            if (retired && expectedOwner != null) {
                ScriptEngine.clearNavigationOwnerIf(expectedOwner);
            }
            return retired;
        });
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
                LogHolder.LOGGER.info("Baritone native API detected via {}", cl.getClass().getName());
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
            LogHolder.LOGGER.info("Hooked Baritone logger into NeuroBridge telemetry.");
        } catch (Exception e) {
            LogHolder.LOGGER.warn("Could not hook Baritone logger: {}", e.getMessage());
        }
    }

    /**
     * Applies {@code baritoneFailureTimeoutMs} from the NeuroBridge config to Baritone's own
     * {@code failureTimeoutMS}. A value of 0 keeps whatever Baritone was configured with.
     *
     * <p>Baritone's default waits two seconds before admitting that no path exists, which is
     * longer than an MCP caller wants to wait for a refusal. Writing the setting directly
     * avoids the chat line that {@code #set} prints, and is idempotent so {@code /nb reload}
     * can apply a changed value.
     */
    /** Package-private for unit tests. A configured value of 0 leaves Baritone's setting alone. */
    static boolean shouldApplyConfiguredTimeout(int ms) {
        return ms > 0;
    }

    public static void applyConfiguredTimeouts() {
        int ms = NeuroConfig.get().baritoneFailureTimeoutMs;
        if (!shouldApplyConfiguredTimeout(ms)) return;
        if (resolveBaritoneApiClass() == null) return;
        ScriptEngine.runOnGameThread(() -> applyFailureTimeout(ms));
    }

    private static void applyFailureTimeout(int ms) {
        if (ms == appliedFailureTimeoutMs) return;
        synchronized (BaritoneBridge.class) {
            if (ms == appliedFailureTimeoutMs) return;
            Class<?> api = resolveBaritoneApiClass();
            if (api == null) return;
            try {
                Object settings = api.getMethod("getSettings").invoke(null);
                Object setting = settings.getClass().getField("failureTimeoutMS").get(settings);
                Field value = setting.getClass().getField("value");
                Object previous = value.get(setting);
                value.set(setting, (long) ms);
                appliedFailureTimeoutMs = ms;
                LogHolder.LOGGER.info("Baritone failureTimeoutMS {} -> {} ms", previous, ms);
            } catch (Exception | LinkageError e) {
                LogHolder.LOGGER.warn("Could not apply Baritone failureTimeoutMS: {}", describeException(e));
            }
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

    /** Client thread only. Keep the predicate identity so a replacement follow is never cancelled. */
    public static final class HuntFollow implements AutoCloseable {
        private final Object process;
        private final Method filter, follow, cancel;
        private final SettingOverride radius;
        private final Object settings;
        private final Predicate<Object> predicate;

        private HuntFollow(Object process, Object settings, Object target) throws ReflectiveOperationException {
            this.process = process;
            this.settings = settings;
            predicate = entity -> entity == target;
            Class<?> type = process.getClass();
            filter = type.getMethod("currentFilter");
            follow = type.getMethod("follow", Predicate.class);
            cancel = type.getMethod("cancel");
            radius = settingOverride(settings, "followRadius", 1);
        }

        public boolean valid() throws ReflectiveOperationException {
            return filter.invoke(process) == predicate && noTerrainEdits(settings)
                    && Objects.equals(settingValue(settings, "followRadius"), 1);
        }

        @Override public void close() {
            try {
                if (filter.invoke(process) == predicate) cancel.invoke(process);
            } catch (ReflectiveOperationException e) {
                LogHolder.LOGGER.warn("Cannot release hunt follow", e);
            } finally {
                restoreOverrides(List.of(radius));
            }
        }
    }

    private static boolean noTerrainEdits(Object settings) throws ReflectiveOperationException {
        if (settings == null) return false;
        return Boolean.FALSE.equals(settingValue(settings, "allowBreak"))
                && Boolean.FALSE.equals(settingValue(settings, "allowPlace"))
                && List.of().equals(settingValue(settings, "allowBreakAnyway"));
    }

    /** Typed safety check shared by protected approach and scoped navigation guards. */
    static String protectedNavigationError(Object settings) {
        if (settings == null) return "unsafe_navigation_settings";
        try {
            return noTerrainEdits(settings) ? null : "unsafe_navigation_settings";
        } catch (ReflectiveOperationException | RuntimeException e) {
            return "unsafe_navigation_settings";
        }
    }

    public static HuntFollow huntFollow(Object target) throws ReflectiveOperationException {
        Object br = getPrimaryBaritone();
        Class<?> api = resolveBaritoneApiClass();
        if (br == null || api == null || !idleForFlow()) return null;
        Object settings = api.getMethod("getSettings").invoke(null);
        if (!noTerrainEdits(settings)) return null;
        Object process = br.getClass().getMethod("getFollowProcess").invoke(br);
        HuntFollow handle = new HuntFollow(process, settings, target);
        if (handle.filter.invoke(process) != null) return null;
        try {
            handle.radius.field().set(handle.radius.setting(), 1);
            handle.follow.invoke(process, handle.predicate);
            if (handle.valid()) return handle;
        } catch (ReflectiveOperationException | RuntimeException e) {
            handle.close();
            throw e;
        }
        handle.close();
        return null;
    }

    static Object getPrimaryBaritone() {
        Class<?> api = resolveBaritoneApiClass();
        if (api == null) return null;
        return ScriptEngine.submitToGameThread(() -> {
            try {
                Object provider = api.getMethod("getProvider").invoke(null);
                return provider.getClass().getMethod("getPrimaryBaritone").invoke(provider);
            } catch (Exception e) {
                lastBaritoneError = describeException(e);
                LogHolder.LOGGER.error("Failed to obtain primary Baritone", e);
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
                    boolean executed = executeNative(mgr,cmd);
                    if (executed) trackCommand(cmd);
                    return executed;
                } catch (Exception e) {
                    lastBaritoneError = describeException(e);
                    LogHolder.LOGGER.warn("Native Baritone command failed; not falling back to chat because execution is uncertain: {}", lastBaritoneError);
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

    public static boolean isLoaded(Object[] args) {
        return isAnyAvailable();
    }

    public static String mode(Object[] args) {
        if (isNativeAvailable()) return "native";
        if (hasStandaloneOrMod()) return "chat_fallback";
        return "none";
    }

    public static boolean goto_(Object[] args) {
        if (args.length < 3) throw new IllegalArgumentException("br.goto(x, y, z) requires 3 args");
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        setKnownGoal(x, y, z, 2.5);
        boolean ok = execCommand("goto " + x + " " + y + " " + z);
        if (!ok) clearKnownGoal(false);
        return ok;
    }

    public static boolean gotoNear(Object[] args) {
        if (args.length < 3) throw new IllegalArgumentException("br.gotoNear(x, y, z, radius?) requires at least 3 args");
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        int radius = args.length > 3 ? Math.max(0, ((Number) args[3]).intValue()) : 2;
        boolean requireVerified = args.length > 4 && Boolean.TRUE.equals(args[4]);
        return gotoNearInternal(x, y, z, radius, requireVerified);
    }

    private static int exactIntArg(Object value, String name, int min, int max) {
        if (!(value instanceof Number n)) throw new IllegalArgumentException("Expected integer " + name);
        double d = n.doubleValue();
        if (!Double.isFinite(d) || Math.rint(d) != d || d < min || d > max) {
            throw new IllegalArgumentException("Invalid " + name);
        }
        return (int) d;
    }

    private static double finiteRangeArg(Object value, String name, double min, double max) {
        if (!(value instanceof Number n)) throw new IllegalArgumentException("Expected number " + name);
        double d = n.doubleValue();
        if (!Double.isFinite(d) || d < min || d > max) {
            throw new IllegalArgumentException("Invalid " + name);
        }
        return d;
    }

    record ProtectedStart(KnownGoal goal, NativeNavigation nativeNav, String denied) {
        ProtectedStart(KnownGoal goal, String denied) { this(goal, null, denied); }
    }

    interface ProtectedApproachPort {
        ProtectedStart start(int x, int y, int z, int radius);
        JsonObject await(double timeoutSec, double stallSec, KnownGoal goal, NativeNavigation nativeNav);
        boolean idle();
        void cancelOwnedIfCurrent(KnownGoal goal, NativeNavigation nativeNav);
    }

    private static JsonObject approachFailure(String reason, String detail, long startMs) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", false);
        out.addProperty("reason", reason);
        if (detail != null && !detail.isEmpty()) out.addProperty("detail", detail);
        out.addProperty("elapsedMs", Math.max(0L, System.currentTimeMillis() - startMs));
        return out;
    }

    static JsonObject runProtectedApproach(ProtectedApproachPort port, int x, int y, int z,
                                           int radius, double timeoutSec, double stallSec) {
        long startMs = System.currentTimeMillis();
        ProtectedStart started = port.start(x, y, z, radius);
        if (started.denied() != null) {
            return approachFailure(started.denied(), "", startMs);
        }
        KnownGoal goal = started.goal();
        NativeNavigation nativeNav = started.nativeNav();
        JsonObject result = null;
        try {
            result = port.await(timeoutSec, stallSec, goal, nativeNav);
            if (result == null) {
                return approachFailure("navigation_failed", "No wait result", startMs);
            }
            if (!result.has("ok") || !result.get("ok").getAsBoolean()) {
                JsonObject failed = result.deepCopy();
                failed.addProperty("ok", false);
                if (!failed.has("reason") || failed.get("reason").getAsString().isEmpty()) {
                    failed.addProperty("reason", "navigation_failed");
                }
                return failed;
            }
        } finally {
            if (result == null || !result.has("ok") || !result.get("ok").getAsBoolean()) {
                port.cancelOwnedIfCurrent(goal, nativeNav);
            }
        }
        if (!port.idle()) {
            return approachFailure("navigation_busy", "Navigation did not return to idle", startMs);
        }
        return result;
    }

    private static ProtectedStart startProtectedGoalNear(int x, int y, int z, int radius) {
        if (!isAnyAvailable()) return new ProtectedStart(null, null, "baritone_unavailable");
        Class<?> api = resolveBaritoneApiClass();
        if (api == null) return new ProtectedStart(null, null, "unsafe_navigation_settings");
        return ScriptEngine.submitToGameThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player == null || mc.level == null) return new ProtectedStart(null, null, "no_world");
            if (!idleForFlow()) return new ProtectedStart(null, null, "navigation_busy");
            Object settings;
            try {
                settings = api.getMethod("getSettings").invoke(null);
            } catch (ReflectiveOperationException | RuntimeException e) {
                lastBaritoneError = describeException(e);
                return new ProtectedStart(null, null, "unsafe_navigation_settings");
            }
            String denied = protectedNavigationError(settings);
            if (denied != null) return new ProtectedStart(null, null, denied);
            try {
                Object provider = api.getMethod("getProvider").invoke(null);
                if (provider == null) return new ProtectedStart(null, null, "navigation_not_started");
                Object br = provider.getClass().getMethod("getPrimaryBaritone").invoke(provider);
                if (br == null) return new ProtectedStart(null, null, "navigation_not_started");
                ClassLoader cl = api.getClassLoader();
                Class<?> goalNearCls = Class.forName("baritone.api.pathing.goals.GoalNear", true, cl);
                Class<?> goalIface = Class.forName("baritone.api.pathing.goals.Goal", true, cl);
                Object goal = goalNearCls.getConstructor(BlockPos.class, int.class)
                        .newInstance(new BlockPos(x, y, z), radius);
                Object cgp = br.getClass().getMethod("getCustomGoalProcess").invoke(br);
                KnownGoal expected = new KnownGoal(x, y, z, Math.max(2.0, radius + 1.5));
                NativeNavigation expectedNative = new NativeNavigation(br, cgp, goal);
                Object owner = ScriptEngine.currentRunOwner();
                OWNERSHIP.claimTracked(owner, expected, expectedNative);
                lastNavStartMs = System.currentTimeMillis();
                lastBaritoneError = "";
                ScriptEngine.claimNavigation();
                try {
                    cgp.getClass().getMethod("setGoalAndPath", goalIface).invoke(cgp, goal);
                    return new ProtectedStart(expected, expectedNative, null);
                } catch (Exception dispatchError) {
                    OWNERSHIP.clearIfCurrent(owner, expected, expectedNative);
                    ScriptEngine.clearNavigationOwnerIf(owner);
                    lastBaritoneError = describeException(dispatchError);
                    LogHolder.LOGGER.warn("Protected GoalNear dispatch failed; refusing chat fallback: {}", lastBaritoneError);
                    return new ProtectedStart(null, null, "navigation_not_started");
                }
            } catch (Exception e) {
                lastBaritoneError = describeException(e);
                LogHolder.LOGGER.warn("Protected GoalNear setup failed: {}", lastBaritoneError);
                return new ProtectedStart(null, null, "navigation_not_started");
            }
        });
    }

    private static void cancelOwnedIfCurrent(KnownGoal expectedGoal, NativeNavigation expectedNative) {
        ScriptEngine.submitToGameThread(() -> {
            if (!verifyOwnedNavigationOnGameThread(expectedGoal, expectedNative, true)) return;
            cancelInternal();
        });
    }

    /** Called by deferred {@code ScriptEngine.stopNavigation} cleanup so a replaced native path is never cancelled. */
    static boolean cancelIfNativeOwned(Object expectedOwner) {
        return ScriptEngine.submitToGameThread(() -> {
            NativeNavigation ref = OWNERSHIP.nativeNav;
            NativeSnapshot live = ref != null ? readNativeSnapshot(ref.baritone()) : null;
            CleanupAction action = OWNERSHIP.decideDeferredCleanup(expectedOwner, live);
            if (action != CleanupAction.CANCEL) return false;
            return cancelInternal();
        });
    }

    /**
     * Shared protected {@code GoalNear} approach for {@code mine.js} and {@code region.js}.
     * Enforces typed {@code allowBreak=false}, {@code allowPlace=false}, {@code allowBreakAnyway=[]}
     * atomically at dispatch on the game thread, refuses busy/foreign navigation, never uses chat
     * fallback, and only ever cancels navigation still owned by this run.
     */
    public static JsonObject protectedApproach(Object[] args) {
        if (args.length < 3 || args.length > 6) {
            throw new IllegalArgumentException("br.protectedApproach(x, y, z, radius?, timeoutSec?, stallSec?) requires 3-6 args");
        }
        int x = exactIntArg(args[0], "x", -30000000, 30000000);
        int y = exactIntArg(args[1], "y", -30000000, 30000000);
        int z = exactIntArg(args[2], "z", -30000000, 30000000);
        int radius = args.length > 3 ? exactIntArg(args[3], "radius", 0, 32) : 2;
        double timeoutSec = args.length > 4 ? finiteRangeArg(args[4], "timeoutSec", 0.5, 280.0) : 20.0;
        double stallSec = args.length > 5 ? finiteRangeArg(args[5], "stallSec", 0.0, 280.0) : 5.0;
        ProtectedApproachPort port = new ProtectedApproachPort() {
            @Override public ProtectedStart start(int gx, int gy, int gz, int r) {
                return startProtectedGoalNear(gx, gy, gz, r);
            }
            @Override public JsonObject await(double timeout, double stall, KnownGoal goal, NativeNavigation nativeNav) {
                return waitWithTrace(new Object[]{timeout, stall, true}, null, true, goal, nativeNav);
            }
            @Override public boolean idle() {
                return idleForFlow();
            }
            @Override public void cancelOwnedIfCurrent(KnownGoal goal, NativeNavigation nativeNav) {
                BaritoneBridge.cancelOwnedIfCurrent(goal, nativeNav);
            }
        };
        return runProtectedApproach(port, x, y, z, radius, timeoutSec, stallSec);
    }

    // Only approach from dry, supported positions. Stop as soon as the real interaction ray succeeds.
    public static boolean approachBlock(Object[] args) {
        if (args.length < 3) throw new IllegalArgumentException("Expected x,y,z");
        BlockPos target = new BlockPos(((Number)args[0]).intValue(), ((Number)args[1]).intValue(),
                ((Number)args[2]).intValue());
        int seconds = args.length > 3 ? Math.max(1, Math.min(30, ((Number)args[3]).intValue())) : 12;
        long deadline = System.nanoTime() + seconds * 1_000_000_000L;
        var mc = Minecraft.getInstance();
        boolean reposition = args.length > 4 && Boolean.TRUE.equals(args[4]);
        var sides = ScriptEngine.submitToGameThread(() -> {
            var result = new java.util.ArrayList<BlockPos>();
            if (!safeApproach(mc) || !idleForFlow() || !mc.level.hasChunkAt(target)) return result;
            for (var dir : net.minecraft.core.Direction.Plane.HORIZONTAL) {
                for (int dy : new int[]{0, 1, -1}) {
                    BlockPos feet = target.relative(dir).above(dy);
                    if (!mc.level.hasChunkAt(feet) || (reposition && feet.equals(mc.player.blockPosition()))) continue;
                    var floor = mc.level.getBlockState(feet.below());
                    if (mc.level.isEmptyBlock(feet) && mc.level.isEmptyBlock(feet.above())
                            && floor.isFaceSturdy(mc.level, feet.below(), net.minecraft.core.Direction.UP)
                            && floor.getFluidState().isEmpty() && !floor.is(net.minecraft.world.level.block.Blocks.MAGMA_BLOCK)
                            && !floor.is(net.minecraft.world.level.block.Blocks.FARMLAND)) result.add(feet);
                }
            }
            result.sort(java.util.Comparator.comparingDouble(p -> mc.player.distanceToSqr(Vec3.atBottomCenterOf(p))));
            return result;
        });
        if (!reposition && ScriptEngine.submitToGameThread(() -> safeApproach(mc) && idleForFlow()
                && com.neurobridge.api.PlayerApi.canReachBlock(target))) return true;
        for (var feet : sides) {
            if (System.nanoTime() >= deadline) break;
            if (!ScriptEngine.submitToGameThread(() -> safeApproach(mc) && idleForFlow()
                    && gotoNearInternal(feet.getX(),feet.getY(),feet.getZ(),0))) return false;
            try {
                long until = Math.min(deadline, System.nanoTime() + 4_000_000_000L);
                while (System.nanoTime() < until) {
                    ScriptEngine.waitTicks(4);
                    if (!ScriptEngine.submitToGameThread(() -> safeApproach(mc) && ScriptEngine.ownsNavigation())) return false;
                    if (ScriptEngine.submitToGameThread(() -> (!reposition || feet.equals(mc.player.blockPosition()))
                            && com.neurobridge.api.PlayerApi.canReachBlock(target))) return true;
                    if (ScriptEngine.submitToGameThread(BaritoneBridge::idleForFlow)) break;
                }
            } finally {
                ScriptEngine.submitToGameThread(() -> { if (ScriptEngine.ownsNavigation()) cancelInternal(); });
            }
        }
        return false;
    }

    private static boolean safeApproach(Minecraft mc) {
        try {
            return guardedSettings != null && mc.player != null && mc.level != null && mc.screen == null
                    && mc.player.hurtTime == 0 && !CombatGuard.get().blocksActions() && noTerrainEdits(guardedSettings);
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    /** Client thread. Let Baritone compare the costs of live, dry alternatives. */
    public static boolean gotoAnyDry(BlockPos center, List<BlockPos> cells) {
        Object br=getPrimaryBaritone();
        Class<?> api=resolveBaritoneApiClass();
        if (br==null || api==null || cells.size()<2 || cells.size()>16) return false;
        try {
            var loader=api.getClassLoader();
            var goal=Class.forName("baritone.api.pathing.goals.Goal",true,loader);
            var block=Class.forName("baritone.api.pathing.goals.GoalBlock",true,loader).getConstructor(BlockPos.class);
            var goals=java.lang.reflect.Array.newInstance(goal,cells.size());
            double radius=0;
            for (int i=0;i<cells.size();i++) {
                java.lang.reflect.Array.set(goals,i,block.newInstance(cells.get(i)));
                radius=Math.max(radius,Math.sqrt(center.distSqr(cells.get(i))));
            }
            var composite=Class.forName("baritone.api.pathing.goals.GoalComposite",true,loader)
                    .getConstructor(goals.getClass()).newInstance(goals);
            var process=read(br,"getCustomGoalProcess");
            var start=process.getClass().getMethod("setGoalAndPath",goal);
            setKnownGoal(center.getX(),center.getY(),center.getZ(),radius+1.5);
            OWNERSHIP.setNative(ScriptEngine.currentRunOwner(), OWNERSHIP.knownGoal,
                    new NativeNavigation(br, process, composite), false);
            start.invoke(process,composite);
            ScriptEngine.claimNavigation();
            return true;
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw new IllegalStateException("Native goal rejected",e);
        } catch (ReflectiveOperationException e) { return false; }
    }

    public static boolean gotoNearInternal(int x, int y, int z, int radius) {
        return gotoNearInternal(x, y, z, radius, false);
    }

    /**
     * When {@code requireVerified} is {@code true}, refuses dispatch unless native Baritone API
     * can install a tracked {@code GoalNear} (never uses chat fallback or clears a foreign goal on refusal).
     */
    public static boolean gotoNearInternal(int x, int y, int z, int radius, boolean requireVerified) {
        Object br = getPrimaryBaritone();
        Class<?> api = resolveBaritoneApiClass();
        if (br != null && api != null) {
            KnownGoal expected = new KnownGoal(x, y, z, Math.max(2.0, radius + 1.5));
            boolean ok = ScriptEngine.submitToGameThread(() -> {
                Object owner = ScriptEngine.currentRunOwner();
                try {
                    ClassLoader cl = api.getClassLoader();
                    Class<?> goalNearCls = Class.forName("baritone.api.pathing.goals.GoalNear", true, cl);
                    Class<?> goalIface = Class.forName("baritone.api.pathing.goals.Goal", true, cl);
                    Object goal = goalNearCls
                            .getConstructor(BlockPos.class, int.class)
                            .newInstance(new BlockPos(x, y, z), radius);
                    Object cgp = br.getClass().getMethod("getCustomGoalProcess").invoke(br);
                    NativeNavigation expectedNative = new NativeNavigation(br, cgp, goal);
                    OWNERSHIP.setNative(owner, expected, expectedNative, requireVerified);
                    lastNavStartMs = System.currentTimeMillis();
                    lastBaritoneError = "";
                    ScriptEngine.claimNavigation();
                    try {
                        cgp.getClass().getMethod("setGoalAndPath", goalIface).invoke(cgp, goal);
                        return true;
                    } catch (Exception dispatchError) {
                        OWNERSHIP.clearIfCurrent(owner, expected, expectedNative);
                        ScriptEngine.clearNavigationOwnerIf(owner);
                        throw dispatchError;
                    }
                } catch (Exception e) {
                    if (requireVerified) {
                        lastBaritoneError = describeException(e);
                        LogHolder.LOGGER.warn("Verified GoalNear failed; refusing chat fallback: {}", lastBaritoneError);
                        return false;
                    }
                    LogHolder.LOGGER.warn("Native GoalNear failed, falling back to #goto: {}", e.getMessage());
                    OWNERSHIP.claimGoal(expected);
                    boolean sent = execCommand("goto " + x + " " + y + " " + z);
                    if (!sent) clearKnownGoal(false);
                    return sent;
                }
            });
            return ok;
        }
        if (requireVerified) return false;
        setKnownGoal(x, y, z, Math.max(2.0, radius + 1.5));
        boolean ok = execCommand("goto " + x + " " + y + " " + z);
        if (!ok) clearKnownGoal(false);
        return ok;
    }

    public static boolean goal(Object[] args) {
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
        return execCommand("goal " + String.valueOf(args[0]));
    }

    public static boolean path(Object[] args) {
        markNavigationStarted();
        return execCommand("path");
    }

    // The mine command searches the whole loaded area. Restrict its actual breaks
    // to the initial patch, even when Baritone wants to tunnel to another target.
    private static GrassRun activeGrass;

    public static boolean allowGrassBreak(BlockPos pos) {
        GrassRun run = activeGrass;
        if (run == null) return true;
        var mc = Minecraft.getInstance();
        if (mc.level != run.level || mc.player == null || run.expired() || run.seeds() >= run.until) return false;
        if (!run.patch.contains(pos) || !run.level.getBlockState(pos).is(net.minecraft.world.level.block.Blocks.GRASS)
                || mc.player.getMainHandItem().is(net.minecraft.world.item.Items.SHEARS)
                || mc.player.getMainHandItem().isEnchanted()) {
            run.blocked = true;
            return false;
        }
        if (run.attempted.size() >= run.max && !run.attempted.contains(pos)) return false;
        run.attempted.add(pos.immutable());
        return true;
    }

    private static final class GrassRun {
        final int max, until;
        final long deadline;
        final Runnable cancel = ScriptEngine.ownedNavigationCleanup();
        final java.util.Set<BlockPos> patch = new java.util.HashSet<>(), attempted = new java.util.HashSet<>();
        final List<SettingOverride> changes = new java.util.ArrayList<>();
        ClientLevel level;
        BlockPos start;
        float health;
        boolean blocked, started;
        int cut;

        GrassRun(int max, int until, double seconds) {
            this.max = max;
            this.until = until;
            deadline = System.nanoTime() + (long)(seconds * 1_000_000_000);
        }

        boolean expired() { return System.nanoTime() - deadline >= 0; }
        int seeds() { return Minecraft.getInstance().player.getInventory().countItem(net.minecraft.world.item.Items.WHEAT_SEEDS); }

        String begin() {
            var mc = Minecraft.getInstance();
            if (mc.player == null || mc.level == null || mc.screen != null || !mc.player.isAlive()) return "interrupted";
            if (seeds() >= until) return "target";
            if (activeGrass != null || !idleForFlow()) return "navigation_busy";
            if (!NeuroConfig.get().allowBreak || getPrimaryBaritone() == null) return "mining_disabled";
            level = mc.level;
            start = mc.player.blockPosition();
            health = mc.player.getHealth();
            for (var pos : BlockPos.betweenClosed(start.offset(-8,0,-8),start.offset(8,2,8))) {
                if (pos.distSqr(start) <= 64 && level.hasChunkAt(pos) &&
                        level.getBlockState(pos).is(net.minecraft.world.level.block.Blocks.GRASS)) patch.add(pos.immutable());
            }
            if (patch.isEmpty()) return "no_candidates";
            try {
                Object settings = resolveBaritoneApiClass().getMethod("getSettings").invoke(null);
                if (!noTerrainEdits(settings)) return "unsafe_navigation_settings";
                int floor = Math.max((Integer)settingValue(settings,"minYLevelWhileMining"),start.getY()-level.getMinBuildHeight());
                changes.add(settingOverride(settings,"minYLevelWhileMining",floor));
                changes.add(settingOverride(settings,"allowDownward",false));
                changes.add(settingOverride(settings,"autoTool",false));
                changes.add(settingOverride(settings,"allowBreak",true));
                activeGrass = this;
                for (var c : changes) c.field().set(c.setting(),c.value());
                if (expired()) return "timeout";
                if (!execCommand("mine minecraft:grass")) return "mine_rejected";
                started = true;
                return null;
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Cannot scope grass mining",e);
            }
        }

        String poll() {
            var mc = Minecraft.getInstance();
            if (level != mc.level || mc.player == null || !mc.player.isAlive() || mc.screen != null ||
                    mc.player.getHealth() < health || !ScriptEngine.ownsNavigation()) return "interrupted";
            cut = (int)attempted.stream().filter(p -> level.getBlockState(p).isAir()).count();
            if (seeds() >= until) return "target";
            if (cut >= max) return "limit";
            if (expired()) return "timeout";
            if (blocked || mc.player.blockPosition().getY() < start.getY() ||
                    mc.player.blockPosition().distSqr(start) > 64) return "patch_boundary";
            if (cut == patch.size() || idleForFlow()) return "no_candidates";
            return null;
        }

        void close() {
            if (activeGrass != this) return;
            try {
                if (started) cancel.run();
            } finally {
                restoreOverrides(changes);
                activeGrass = null;
            }
        }
    }

    public static JsonObject grassSeeds(Object[] args) {
        if (args.length != 3 || !(args[0] instanceof Number m) || !(args[1] instanceof Number n) ||
                !(args[2] instanceof Number t) || m.doubleValue()!=m.intValue() || n.doubleValue()!=n.intValue() ||
                m.intValue()<1 || m.intValue()>48 || n.intValue()<1 || n.intValue()>16 ||
                !(t.doubleValue()>0 && t.doubleValue()<=280)) throw new IllegalArgumentException("Invalid seed limits");
        var run = new GrassRun(m.intValue(), n.intValue(), t.doubleValue());
        String reason;
        try {
            reason = ScriptEngine.submitToGameThread(run::begin);
            while (reason == null) {
                ScriptEngine.waitTicks(1);
                reason = ScriptEngine.submitToGameThread(run::poll);
            }
        } finally {
            ScriptEngine.runUnownedOnGameThread(run::close);
        }
        // Barrier after the unconditional cleanup, including early exits.
        var result = new JsonObject();
        result.addProperty("idle", ScriptEngine.submitToGameThread(BaritoneBridge::idleForFlow));
        result.addProperty("reason",reason);
        result.addProperty("cut",run.cut);
        result.addProperty("skipped",run.blocked ? 1 : 0);
        return result;
    }

    public static boolean mine(Object[] args) {
        clearKnownGoal(true);
        String blockId = String.valueOf(args[0]);
        String cmd = "mine " + (args.length > 1 ? ((Number) args[1]).intValue() + " " : "") + blockId;
        int seconds = args.length > 2 ? ((Number) args[2]).intValue() : 120;
        return ScriptEngine.submitToGameThread(() -> {
            if (guardedSettings == null) return execCommand(cmd);
            var guard = MiningGuard.create(blockId, seconds);
            String reason = guard.check();
            if (reason != null) throw new IllegalStateException(reason);
            if (!execCommand(cmd)) return false;
            ScriptEngine.guardMine(guard);
            return true;
        });
    }

    public static boolean follow(Object[] args) {
        clearKnownGoal(true);
        if (args.length == 0) return execCommand("follow entities");
        String target = String.valueOf(args[0]);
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

    public static boolean farm(Object[] args) {
        clearKnownGoal(true);
        return execCommand(args.length > 0 ? "farm " + ((Number) args[0]).intValue() : "farm");
    }

    public static boolean explore(Object[] args) {
        clearKnownGoal(true);
        if (args.length >= 2) {
            return execCommand("explore " + ((Number) args[0]).intValue() + " " + ((Number) args[1]).intValue());
        }
        return execCommand("explore");
    }

    public static boolean build(Object[] args) {
        clearKnownGoal(true);
        String file = String.valueOf(args[0]);
        if (args.length >= 4) {
            return execCommand("build " + file + " " + ((Number) args[1]).intValue() + " "
                    + ((Number) args[2]).intValue() + " " + ((Number) args[3]).intValue());
        }
        return execCommand("build " + file);
    }

    public static boolean tunnel(Object[] args) {
        clearKnownGoal(true);
        return execCommand("tunnel");
    }

    public static boolean come(Object[] args) {
        clearKnownGoal(true);
        return execCommand("come");
    }

    public static boolean axis(Object[] args) {
        clearKnownGoal(true);
        return execCommand("axis");
    }

    public static boolean thisWay(Object[] args) {
        clearKnownGoal(true);
        int dist = args.length > 0 ? ((Number) args[0]).intValue() : 10;
        return execCommand("thisway " + dist);
    }

    public static boolean surface(Object[] args) {
        clearKnownGoal(true);
        return execCommand("surface");
    }

    // ==================== report-returning task verbs ====================
    // The boolean methods above keep their old "was the command accepted" answer. These build the
    // same command line and return what runCommandReport knows: accepted, started, failed, paused.

    public static String mineReport(Object[] args) {
        String blockId = String.valueOf(args[0]);
        return runCommandReport(args.length > 1
                ? "mine " + ((Number) args[1]).intValue() + " " + blockId
                : "mine " + blockId).toString();
    }

    public static String buildReport(Object[] args) {
        String file = String.valueOf(args[0]);
        return runCommandReport(args.length >= 4
                ? "build " + file + " " + ((Number) args[1]).intValue() + " "
                        + ((Number) args[2]).intValue() + " " + ((Number) args[3]).intValue()
                : "build " + file).toString();
    }

    /** Called on the game thread after the plan has been checked against the world. */
    public static JsonObject startBuildPlan(String name, BlockPos origin, Vec3i size, Map<BlockPos, BlockState> cells,
                                            BiPredicate<BlockPos, BlockState> replaceable, boolean clear, boolean layers) {
        updateBuildSettings();
        Class<?> api = resolveBaritoneApiClass();
        if (api == null) return buildPlanResult("baritone_native_required", "The Baritone API is required for in-memory plans");
        Object br = getPrimaryBaritone();
        if (br == null) return buildPlanResult("baritone_reflection_error", getLastBaritoneError());

        try {
            ClassLoader loader = api.getClassLoader();
            Class<?> baritoneType = Class.forName("baritone.api.IBaritone", true, loader);
            Class<?> builderType = Class.forName("baritone.api.process.IBuilderProcess", true, loader);
            Class<?> schematicType = Class.forName("baritone.api.schematic.ISchematic", true, loader);
            Object builder = baritoneType.getMethod("getBuilderProcess").invoke(br);
            StateCheck state = queryBaritoneState();
            if (state.state() == BaritoneState.ERROR || state.state() == BaritoneState.UNAVAILABLE) {
                return buildPlanResult("baritone_reflection_error", state.detail());
            }
            if (state.state() == BaritoneState.ACTIVE || Boolean.TRUE.equals(builderType.getMethod("isActive").invoke(builder))) {
                return buildPlanResult("baritone_busy", "Stop the current Baritone task before starting a plan");
            }

            Object settings = api.getMethod("getSettings").invoke(null);
            String incompatible = incompatibleBuildSetting(settings, clear, layers);
            if (incompatible != null) return buildPlanResult("baritone_build_settings", incompatible);

            Object schematic = Proxy.newProxyInstance(loader, new Class<?>[]{schematicType}, (proxy, method, args) -> {
                return switch (method.getName()) {
                    case "widthX" -> size.getX();
                    case "heightY" -> size.getY();
                    case "lengthZ" -> size.getZ();
                    case "desiredState", "inSchematic" -> {
                        BlockPos pos = origin.offset((int) args[0], (int) args[1], (int) args[2]);
                        BlockState desired = cells.get(pos);
                        BlockState current = (BlockState) args[3];
                        yield method.getName().equals("desiredState") ? desired
                                : desired != null && (current == null || current.isAir()
                                || current.equals(desired) || replaceable.test(pos, current));
                    }
                    case "toString" -> name;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> InvocationHandler.invokeDefault(proxy, method, args == null ? new Object[0] : args);
                };
            });
            Method build = builderType.getMethod("build", String.class, schematicType, Vec3i.class);
            if (clear || layers) {
                Method isActive = builderType.getMethod("isActive");
                List<SettingOverride> overrides = clear ? List.of(
                        settingOverride(settings, "allowBreak", false),
                        settingOverride(settings, "allowBreakAnyway", List.of()),
                        settingOverride(settings, "allowInventory", true)) : List.of(
                        // The managed runner does verified swaps itself. Native automatic
                        // selection could otherwise evict tools between two samples.
                        settingOverride(settings, "allowInventory", false),
                        settingOverride(settings, "allowBreak", NeuroConfig.get().allowBreak),
                        settingOverride(settings, "allowBreakAnyway", List.of()),
                        settingOverride(settings, "allowPlace", true),
                        settingOverride(settings, "buildInLayers", true),
                        settingOverride(settings, "layerOrder", false),
                        settingOverride(settings, "layerHeight", 1));
                BuildSettings scoped = new BuildSettings(Minecraft.getInstance().level, builder, isActive, overrides, clear);
                boolean started = false;
                try {
                    for (SettingOverride override : overrides) override.field().set(override.setting(), override.value());
                    build.invoke(builder, name, schematic, origin);
                    activeBuild = scoped;
                    started = true;
                } finally {
                    if (!started) {
                        try {
                            if (Boolean.TRUE.equals(isActive.invoke(builder))) cancelInternal();
                        } finally {
                            restoreBuildSettings(scoped);
                        }
                    }
                }
            } else {
                build.invoke(builder, name, schematic, origin);
            }
            clearKnownGoal(true);
            ScriptEngine.claimNavigation();
            return buildPlanResult("started", "");
        } catch (Exception | LinkageError error) {
            lastBaritoneError = describeException(error);
            LogHolder.LOGGER.warn("Cannot start Baritone build plan: {}", lastBaritoneError);
            return buildPlanResult("baritone_reflection_error", lastBaritoneError);
        }
    }

    private static String incompatibleBuildSetting(Object settings, boolean clear, boolean layers) throws ReflectiveOperationException {
        if (!clear && !layers && (!Boolean.FALSE.equals(settingValue(settings, "allowBreak"))
                || !List.of().equals(settingValue(settings, "allowBreakAnyway")))) {
            return "Set Baritone allowBreak to false and keep allowBreakAnyway empty";
        }
        boolean allowPlace = Boolean.TRUE.equals(settingValue(settings, "allowPlace"));
        if (!clear && !layers && !allowPlace) return "Set Baritone allowPlace to true";
        if (clear && allowPlace && !NeuroConfig.get().allowPlace) {
            return "Set Baritone allowPlace to false when NeuroBridge disallows placement";
        }
        Map<String, Object> expected = Map.ofEntries(
                Map.entry("schematicOrientationX", false), Map.entry("schematicOrientationY", false),
                Map.entry("schematicOrientationZ", false), Map.entry("buildRepeat", Vec3i.ZERO),
                Map.entry("buildSubstitutes", Map.of()), Map.entry("buildValidSubstitutes", Map.of()),
                Map.entry("startAtLayer", 0), Map.entry("buildSchematicMirror", "NONE"),
                Map.entry("buildSchematicRotation", "NONE"));
        for (var entry : expected.entrySet()) {
            Object actual;
            try {
                actual = settingValue(settings, entry.getKey());
            } catch (NoSuchFieldException missing) {
                // Mirror and rotation settings are absent in some 1.10.x releases.
                if (entry.getKey().startsWith("buildSchematic")) continue;
                throw missing;
            }
            if (actual instanceof Enum<?> option) actual = option.name();
            if (!entry.getValue().equals(actual)) return "Reset Baritone " + entry.getKey() + " before starting a plan";
        }
        return null;
    }

    private static Object settingValue(Object settings, String name) throws ReflectiveOperationException {
        Object setting = settings.getClass().getField(name).get(settings);
        return setting.getClass().getField("value").get(setting);
    }

    /**
     * Authoritative temporary {@code failureTimeoutMS} preset applied only inside scoped excavation
     * and return operations ({@link #enableMineExit()},
     * {@code field_ore.js}, {@code field_return.js}). Independent of
     * {@link NeuroConfig#baritoneFailureTimeoutMs} (where {@code 0} leaves Baritone's setting alone
     * on startup and {@code /nb reload}).
     */
    public static final int TEMPORARY_FAILURE_TIMEOUT_MS = 2000;

    enum ScopedPreset {
        PROTECTED_WALK("protected_walk", false, false, false),
        EXCAVATE("excavate", true, true, true),
        RETURN_NO_DIG("return_no_dig", false, true, false);

        final String name;
        final boolean allowBreak;
        final boolean allowPlace;
        final boolean requireBreakPermission;

        ScopedPreset(String name, boolean allowBreak, boolean allowPlace, boolean requireBreakPermission) {
            this.name = name;
            this.allowBreak = allowBreak;
            this.allowPlace = allowPlace;
            this.requireBreakPermission = requireBreakPermission;
        }

        static ScopedPreset parse(String name) {
            for (ScopedPreset preset : values()) {
                if (preset.name.equals(name)) return preset;
            }
            return null;
        }
    }

    record SettingOverride(String name, Object setting, Field field, Object before, Object value) {}
    public record RestoreReport(boolean allRestored, List<String> conflicts, List<String> failed) {
        JsonObject toJson(boolean ok) {
            JsonObject out = new JsonObject();
            out.addProperty("ok", ok);
            out.addProperty("restored", allRestored);
            var conflictArray = new com.google.gson.JsonArray();
            conflicts.forEach(conflictArray::add);
            out.add("conflicts", conflictArray);
            var failedArray = new com.google.gson.JsonArray();
            failed.forEach(failedArray::add);
            out.add("failed", failedArray);
            return out;
        }
    }
    private record BuildSettings(ClientLevel level, Object builder, Method isActive, List<SettingOverride> overrides, boolean clearing) {}

    static final class TravelScope {
        final Object settings;
        final TravelScope parent;
        final List<SettingOverride> changes = new java.util.ArrayList<>();
        final List<PresetScope> presets = new java.util.ArrayList<>();
        boolean closed;
        RestoreReport closeReport;

        TravelScope(Object settings, TravelScope parent) {
            this.settings = settings;
            this.parent = parent;
        }
    }

    static final class PresetScope {
        final int token;
        final Object owner;
        final TravelScope travelScope;
        final List<SettingOverride> changes;
        boolean closed;

        PresetScope(int token, Object owner, TravelScope travelScope, List<SettingOverride> changes) {
            this.token = token;
            this.owner = owner;
            this.travelScope = travelScope;
            this.changes = changes;
        }
    }

    static void removeByIdentity(List<SettingOverride> target, List<SettingOverride> owned) {
        if (owned.isEmpty() || target.isEmpty()) return;
        java.util.IdentityHashMap<SettingOverride, Boolean> drop = new java.util.IdentityHashMap<>();
        for (SettingOverride entry : owned) drop.put(entry, Boolean.TRUE);
        target.removeIf(entry -> drop.containsKey(entry));
    }

    static PresetScope registerPreset(int token, Object owner, TravelScope travelScope,
                                      List<SettingOverride> applied, Map<Integer, PresetScope> registry) {
        PresetScope scope = new PresetScope(token, owner, travelScope, applied);
        travelScope.changes.addAll(applied);
        travelScope.presets.add(scope);
        registry.put(token, scope);
        return scope;
    }

    static JsonObject exitPresetScope(int token, java.util.function.Predicate<Object> ownerMatches,
                                      Map<Integer, PresetScope> registry) {
        PresetScope scope = registry.get(token);
        if (scope == null || scope.closed) {
            JsonObject out = new JsonObject();
            out.addProperty("ok", false);
            out.addProperty("restored", false);
            out.addProperty("reason", "invalid_scope");
            return out;
        }
        if (scope.owner != null && !ownerMatches.test(scope.owner)) {
            JsonObject out = new JsonObject();
            out.addProperty("ok", false);
            out.addProperty("restored", false);
            out.addProperty("reason", "scope_owner_mismatch");
            return out;
        }
        List<PresetScope> stack = scope.travelScope.presets;
        if (stack.isEmpty() || stack.get(stack.size() - 1) != scope) {
            JsonObject out = new JsonObject();
            out.addProperty("ok", false);
            out.addProperty("restored", false);
            out.addProperty("reason", "out_of_order_scope");
            return out;
        }
        scope.closed = true;
        stack.remove(stack.size() - 1);
        registry.remove(token);
        removeByIdentity(scope.travelScope.changes, scope.changes);
        RestoreReport report = restoreOverridesWithReport(scope.changes);
        return report.toJson(report.allRestored());
    }

    static void closeWalkScope(TravelScope scope) {
        closeTravelScope(scope, ACTIVE_PRESETS);
    }

    static RestoreReport closeTravelScope(TravelScope scope, Map<Integer, PresetScope> registry) {
        if (scope.closed) {
            return scope.closeReport != null
                    ? scope.closeReport
                    : new RestoreReport(false, List.of(), List.of("scope_already_closed"));
        }
        scope.closed = true;
        for (PresetScope preset : scope.presets) {
            preset.closed = true;
            registry.remove(preset.token);
        }
        scope.presets.clear();
        registry.entrySet().removeIf(entry -> {
            if (entry.getValue().travelScope != scope) return false;
            entry.getValue().closed = true;
            return true;
        });
        RestoreReport report = restoreOverridesWithReport(scope.changes);
        scope.closeReport = report;
        return report;
    }

    private static SettingOverride settingOverride(Object settings, String name, Object value) throws ReflectiveOperationException {
        Object setting = settings.getClass().getField(name).get(settings);
        Field field = setting.getClass().getField("value");
        return new SettingOverride(name, setting, field, field.get(setting), value);
    }

    private static Object coerceSettingValue(Object current, String value) {
        if (current instanceof Boolean && ("true".equals(value) || "false".equals(value))) return Boolean.valueOf(value);
        if (current instanceof Integer) return Integer.valueOf(value);
        if (current instanceof Long) return Long.valueOf(value);
        return null;
    }

    private static Object coerceTypedValue(Object current, Object value) {
        if (current instanceof List<?> && value instanceof List<?> list && list.isEmpty()) return new java.util.ArrayList<>();
        if (current instanceof Boolean && value instanceof Boolean) return value;
        if (current instanceof Integer && value instanceof Number n) return n.intValue();
        if (current instanceof Long && value instanceof Number n) return n.longValue();
        return null;
    }

    // Only accessed on the client thread. Supports nested protectTravel and scoped presets.
    private static TravelScope currentTravelScope;
    private static List<SettingOverride> travelOverrides = List.of();
    private static final List<String> SCOPED = List.of("allowBreak", "allowPlace", "failureTimeoutMS", "followRadius",
            "minYLevelWhileMining","allowDownward","mineScanDroppedItems","mineMaxOreLocationsCount");
    private static Object guardedSettings;
    private static final java.util.concurrent.atomic.AtomicInteger NEXT_PRESET_TOKEN = new java.util.concurrent.atomic.AtomicInteger(1);
    private static final Map<Integer, PresetScope> ACTIVE_PRESETS = new java.util.HashMap<>();

    public static int toolReserve() {
        try {
            Object settings = guardedSettings;
            if (settings == null) settings = resolveBaritoneApiClass().getMethod("getSettings").invoke(null);
            return Boolean.TRUE.equals(settingValue(settings, "itemSaver"))
                    ? ((Number) settingValue(settings, "itemSaverThreshold")).intValue() : 0;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot check Baritone item saver", e);
        }
    }

    // Avoid Baritone's persistent set command. Repeated writes keep the initial value within the active scope.
    private static boolean scopedSetting(String name, String value) {
        try {
            Object current = settingValue(guardedSettings, name);
            Object next = coerceSettingValue(current, value);
            if (next == null) return false;
            var change = settingOverride(guardedSettings, name, next);
            for (int i = 0; i < travelOverrides.size(); i++) {
                var old = travelOverrides.get(i);
                if (old.setting() != change.setting()) continue;
                if (!Objects.equals(old.value(), current)) return false;
                change = new SettingOverride(name, old.setting(), old.field(), old.before(), next);
                change.field().set(change.setting(), next);
                travelOverrides.set(i, change);
                return true;
            }
            change.field().set(change.setting(), next);
            travelOverrides.add(change);
            return true;
        } catch (ReflectiveOperationException | NumberFormatException e) {
            throw new IllegalArgumentException("Invalid temporary setting " + name, e);
        }
    }

    /**
     * Atomically applies a list of temporary overrides onto {@code settings} and returns the exact
     * overrides written (for LIFO compare-before-restore). If any validation or write fails,
     * every write performed by this call is immediately unwound with compare-before-restore.
     */
    static List<SettingOverride> applyOverridesAtomic(Object settings, List<Map.Entry<String, Object>> targets,
                                                      List<String> failedOut, List<String> conflictsOut) {
        List<SettingOverride> planned = new java.util.ArrayList<>();
        try {
            for (var entry : targets) {
                Object current = settingValue(settings, entry.getKey());
                Object typed = coerceTypedValue(current, entry.getValue());
                if (typed == null) {
                    failedOut.add(entry.getKey());
                    return null;
                }
                planned.add(settingOverride(settings, entry.getKey(), typed));
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            failedOut.add("settings_read");
            warnScoped("Cannot prepare scoped Baritone settings: {}", describeException(e));
            return null;
        }
        List<SettingOverride> applied = new java.util.ArrayList<>();
        for (SettingOverride change : planned) {
            try {
                Object observed = change.field().get(change.setting());
                if (!Objects.equals(observed, change.before())) {
                    conflictsOut.add(change.name());
                    RestoreReport rollback = restoreOverridesWithReport(applied);
                    conflictsOut.addAll(rollback.conflicts());
                    failedOut.addAll(rollback.failed());
                    return null;
                }
                change.field().set(change.setting(), change.value());
                Object verified = change.field().get(change.setting());
                applied.add(change);
                if (!Objects.equals(verified, change.value())) {
                    failedOut.add(change.name());
                    RestoreReport rollback = restoreOverridesWithReport(applied);
                    conflictsOut.addAll(rollback.conflicts());
                    failedOut.addAll(rollback.failed());
                    return null;
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                failedOut.add(change.name());
                warnScoped("Cannot apply scoped Baritone setting {}: {}", change.name(), describeException(e));
                RestoreReport rollback = restoreOverridesWithReport(applied);
                conflictsOut.addAll(rollback.conflicts());
                failedOut.addAll(rollback.failed());
                return null;
            }
        }
        return applied;
    }

    static List<Map.Entry<String, Object>> presetTargets(ScopedPreset preset) {
        if (preset == ScopedPreset.PROTECTED_WALK) return List.of(
                Map.entry("allowBreak", false), Map.entry("allowPlace", false),
                Map.entry("allowBreakAnyway", List.of()));
        return List.of(
                Map.entry("failureTimeoutMS", (long) TEMPORARY_FAILURE_TIMEOUT_MS),
                Map.entry("allowBreak", preset.allowBreak),
                Map.entry("allowPlace", preset.allowPlace));
    }

    private static final List<String> TRAVEL_SETTINGS = List.of("allowWaterBucketFall",
            "allowPlaceInFluidsSource","allowPlaceInFluidsFlow","rightClickContainerOnArrival");

    private static List<SettingOverride> allActiveOverrides() {
        List<SettingOverride> out = new java.util.ArrayList<>();
        List<TravelScope> scopes = new java.util.ArrayList<>();
        for (TravelScope scope = currentTravelScope; scope != null; scope = scope.parent) {
            if (!scope.closed) scopes.add(scope);
        }
        // Build FIFO order (outermost -> innermost) so reverse iteration unwinds LIFO (innermost -> outermost).
        for (int i = scopes.size() - 1; i >= 0; i--) {
            out.addAll(scopes.get(i).changes);
        }
        return out;
    }

    // Baritone's set command saves the entire settings object. Keep temporary values
    // out of that file when a saved script changes an unrelated setting.
    private static boolean executeNative(Object manager, String command) throws ReflectiveOperationException {
        Method method = manager.getClass().getMethod("execute",String.class);
        String[] parts = command.strip().split("\\s+",3);
        List<SettingOverride> active = allActiveOverrides();
        if (active.isEmpty() || !parts[0].equalsIgnoreCase("set"))
            return (boolean) method.invoke(manager,command);
        if (parts.length > 1 && TRAVEL_SETTINGS.stream().anyMatch(parts[1]::equalsIgnoreCase)) return false;
        var resume = new java.util.ArrayList<SettingOverride>();
        try {
            for (int i = active.size() - 1; i >= 0; i--) {
                var change = active.get(i);
                if (Objects.equals(change.field().get(change.setting()), change.value())) {
                    change.field().set(change.setting(), change.before());
                    resume.add(change);
                }
            }
            return (boolean) method.invoke(manager,command);
        } finally {
            for (int i = resume.size() - 1; i >= 0; i--) {
                var change = resume.get(i);
                if (Objects.equals(change.field().get(change.setting()), change.before()))
                    change.field().set(change.setting(), change.value());
            }
        }
    }

    /** Refuse persistent writes outside an owned travel scope. Rolls back partial writes on failure. */
    public static boolean enableMineExit() {
        return ScriptEngine.submitToGameThread(() -> {
            try {
                if (currentTravelScope == null || guardedSettings == null
                        || !NeuroConfig.get().allowBreak || !NeuroConfig.get().allowPlace
                        || !noTerrainEdits(guardedSettings)) {
                    return false;
                }
                List<String> failed = new java.util.ArrayList<>();
                List<String> conflicts = new java.util.ArrayList<>();
                List<SettingOverride> applied = applyOverridesAtomic(
                        guardedSettings, presetTargets(ScopedPreset.EXCAVATE), failed, conflicts);
                if (applied == null) return false;
                currentTravelScope.changes.addAll(applied);
                return true;
            } catch (ReflectiveOperationException e) {
                return false;
            }
        });
    }

    /** Travel settings lease with a restoration report. */
    public interface SettingsScope extends AutoCloseable {
        RestoreReport closeWithReport();
        @Override default void close() { closeWithReport(); }
    }

    static RestoreReport awaitRestore(java.util.function.Supplier<RestoreReport> action,
                                      java.util.function.Consumer<Runnable> dispatch) {
        var task = new java.util.concurrent.FutureTask<RestoreReport>(action::get);
        dispatch.accept(task);
        try {
            return task.get(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new RestoreReport(false, List.of(), List.of("restore_pending"));
        } catch (java.util.concurrent.TimeoutException timeout) {
            return new RestoreReport(false, List.of(), List.of("restore_timeout"));
        } catch (java.util.concurrent.ExecutionException failure) {
            return new RestoreReport(false, List.of(), List.of("restore_exception"));
        }
    }

    /** Raw script/eval runs have no LibraryRuntime travel scope. Only protected walking
     * can create a run-local fallback, released on abort even if JS finally cannot run. */
    public static JsonObject enterScopedSettings(Object[] args) {
        if (args.length != 1 || !(args[0] instanceof String name)) {
            throw new IllegalArgumentException("Expected preset name: protected_walk, excavate or return_no_dig");
        }
        ScopedPreset preset = ScopedPreset.parse(name);
        if (preset == null) {
            JsonObject out = new JsonObject();
            out.addProperty("ok", false);
            out.addProperty("reason", "unknown_preset");
            out.addProperty("restored", true);
            return out;
        }
        return ScriptEngine.submitToGameThread(() -> {
            JsonObject out = new JsonObject();
            out.addProperty("ok", false);
            out.addProperty("restored", true);
            TravelScope travel = currentTravelScope;
            if (travel == null && preset == ScopedPreset.PROTECTED_WALK) {
                try {
                    var api = resolveBaritoneApiClass();
                    if (api != null) travel = ScriptEngine.walkScope(api.getMethod("getSettings").invoke(null));
                } catch (ReflectiveOperationException e) {
                    out.addProperty("reason", "baritone_unavailable");
                    return out;
                }
            }
            if (travel == null) {
                out.addProperty("reason", "no_travel_scope");
                return out;
            }
            if (Minecraft.getInstance().screen != null) {
                out.addProperty("reason", "screen_open");
                return out;
            }
            if (!idleForFlow()) {
                out.addProperty("reason", "navigation_busy");
                return out;
            }
            if ((preset.requireBreakPermission && !NeuroConfig.get().allowBreak) || (preset.allowPlace && !NeuroConfig.get().allowPlace)) {
                out.addProperty("reason", "permissions_disabled");
                return out;
            }
            try {
                if (preset != ScopedPreset.PROTECTED_WALK && !List.of().equals(settingValue(travel.settings, "allowBreakAnyway"))) {
                    out.addProperty("reason", "unsafe_navigation_settings");
                    return out;
                }
                if (preset == ScopedPreset.RETURN_NO_DIG && !noTerrainEdits(guardedSettings)) {
                    out.addProperty("reason", "unsafe_navigation_settings");
                    return out;
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                out.addProperty("reason", "unsafe_navigation_settings");
                return out;
            }
            List<String> failed = new java.util.ArrayList<>();
            List<String> conflicts = new java.util.ArrayList<>();
            List<SettingOverride> applied = applyOverridesAtomic(
                    travel.settings, presetTargets(preset), failed, conflicts);
            if (applied == null) {
                out.addProperty("reason", "settings_changed");
                out.addProperty("restored", failed.isEmpty() && conflicts.isEmpty());
                var conflictArray = new com.google.gson.JsonArray();
                conflicts.forEach(conflictArray::add);
                out.add("conflicts", conflictArray);
                var failedArray = new com.google.gson.JsonArray();
                failed.forEach(failedArray::add);
                out.add("failed", failedArray);
                return out;
            }
            int token = NEXT_PRESET_TOKEN.getAndIncrement();
            registerPreset(token, ScriptEngine.currentRunOwner(), travel, applied, ACTIVE_PRESETS);
            out.addProperty("ok", true);
            out.addProperty("token", token);
            if (preset != ScopedPreset.PROTECTED_WALK) out.addProperty("presetMs", TEMPORARY_FAILURE_TIMEOUT_MS);
            return out;
        });
    }

    /**
     * Releases a preset previously returned by {@link #enterScopedSettings(Object[])}. Verifies
     * ownership, restores only values still equal to what this scope wrote (LIFO), and reads back
     * each restored field before reporting {@code restored: true}.
     */
    public static JsonObject exitScopedSettings(Object[] args) {
        if (args.length != 1) throw new IllegalArgumentException("Expected scope token");
        int token = exactIntArg(args[0], "token", 1, Integer.MAX_VALUE);
        return ScriptEngine.submitToGameThread(() ->
                exitPresetScope(token, ScriptEngine::matchesRunOwner, ACTIVE_PRESETS));
    }

    /** Scoped to managed gameplay and library runs. Supports nested scopes. */
    public static AutoCloseable protectTravel() {
        return protectTravel(false);
    }

    /**
     * Opens a travel scope whose {@link SettingsScope#closeWithReport()} waits for
     * the game-thread compare-before-restore result via {@link #awaitRestore}.
     */
    public static SettingsScope openTravelScope() {
        return openAwaitedTravelScope(false);
    }

    /**
     * Opens a storage travel scope that tightens {@code allowBreak=false} and
     * {@code allowPlace=false} and whose {@link SettingsScope#closeWithReport()} waits for
     * the game-thread compare-before-restore result via {@link #awaitRestore}.
     */
    public static SettingsScope openStorageTravelScope() {
        return openAwaitedTravelScope(true);
    }

    private static SettingsScope openAwaitedTravelScope(boolean storage) {
        var api = resolveBaritoneApiClass();
        if (api == null) return () -> new RestoreReport(true, List.of(), List.of());
        record StorageLease(TravelScope scope, List<SettingOverride> changes) {}
        StorageLease lease = ScriptEngine.submitToGameThread(() -> {
            TravelScope created = null;
            var applied = new java.util.ArrayList<SettingOverride>();
            try {
                Object settings = api.getMethod("getSettings").invoke(null);
                created = new TravelScope(settings, currentTravelScope);
                List<Map.Entry<String, Object>> targets = new java.util.ArrayList<>();
                for (String name : TRAVEL_SETTINGS) targets.add(Map.entry(name, false));
                if (storage) {
                    targets.add(Map.entry("allowBreak", false));
                    targets.add(Map.entry("allowPlace", false));
                }
                List<String> failed = new java.util.ArrayList<>();
                List<String> conflicts = new java.util.ArrayList<>();
                List<SettingOverride> written = applyOverridesAtomic(settings, targets, failed, conflicts);
                if (written == null) {
                    throw new IllegalStateException("Cannot guard Baritone settings: failed=" + failed + " conflicts=" + conflicts);
                }
                applied.addAll(written);
                created.changes.addAll(applied);
                currentTravelScope = created;
                travelOverrides = created.changes;
                guardedSettings = settings;
                return new StorageLease(created, applied);
            } catch (ReflectiveOperationException | RuntimeException e) {
                if (!applied.isEmpty()) restoreOverridesWithReport(applied);
                throw new IllegalStateException("Cannot guard Baritone settings", e);
            }
        });
        TravelScope scope = lease.scope();
        java.util.concurrent.atomic.AtomicReference<RestoreReport> cached = new java.util.concurrent.atomic.AtomicReference<>();
        return () -> {
            RestoreReport existing = cached.get();
            if (existing != null) return existing;
            RestoreReport report = awaitRestore(() -> {
                RestoreReport done = cached.get();
                if (done != null) return done;
                RestoreReport computed;
                if (scope.closed) {
                    computed = scope.closeReport != null
                            ? scope.closeReport
                            : new RestoreReport(false, List.of(), List.of("scope_already_closed"));
                } else {
                    closeTravelScope(scope, ACTIVE_PRESETS);
                    if (currentTravelScope == scope) {
                        TravelScope next = scope.parent;
                        while (next != null && next.closed) next = next.parent;
                        currentTravelScope = next;
                        travelOverrides = next != null ? next.changes : List.of();
                        guardedSettings = next != null ? next.settings : null;
                    }
                    computed = scope.closeReport != null
                            ? scope.closeReport
                            : new RestoreReport(true, List.of(), List.of());
                }
                cached.compareAndSet(null, computed);
                return cached.get();
            }, ScriptEngine::runUnownedOnGameThread);
            if (report == null) {
                report = new RestoreReport(false, List.of(), List.of("restore_not_executed"));
                cached.compareAndSet(null, report);
                return cached.get();
            }
            return report;
        };
    }

    /** Chest surveys may only tighten terrain permissions for the duration of this lease. */
    public static AutoCloseable protectStorageTravel() {
        return protectTravel(true);
    }

    private static AutoCloseable protectTravel(boolean storage) {
        var api = resolveBaritoneApiClass();
        if (api == null) return () -> {};
        TravelScope scope = ScriptEngine.submitToGameThread(() -> {
            TravelScope created = null;
            var applied = new java.util.ArrayList<SettingOverride>();
            try {
                Object settings = api.getMethod("getSettings").invoke(null);
                created = new TravelScope(settings, currentTravelScope);
                List<Map.Entry<String, Object>> targets = new java.util.ArrayList<>();
                for (String name : TRAVEL_SETTINGS) targets.add(Map.entry(name, false));
                if (storage) {
                    targets.add(Map.entry("allowBreak", false));
                    targets.add(Map.entry("allowPlace", false));
                }
                List<String> failed = new java.util.ArrayList<>();
                List<String> conflicts = new java.util.ArrayList<>();
                List<SettingOverride> written = applyOverridesAtomic(settings, targets, failed, conflicts);
                if (written == null) {
                    throw new IllegalStateException("Cannot guard Baritone fluid settings: failed=" + failed + " conflicts=" + conflicts);
                }
                applied.addAll(written);
                created.changes.addAll(applied);
                currentTravelScope = created;
                travelOverrides = created.changes;
                guardedSettings = settings;
                return created;
            } catch (ReflectiveOperationException | RuntimeException e) {
                if (!applied.isEmpty()) restoreOverridesWithReport(applied);
                throw new IllegalStateException("Cannot guard Baritone fluid settings", e);
            }
        });
        return () -> ScriptEngine.runUnownedOnGameThread(() -> {
            if (scope.closed) return;
            closeTravelScope(scope, ACTIVE_PRESETS);
            if (currentTravelScope == scope) {
                TravelScope next = scope.parent;
                while (next != null && next.closed) next = next.parent;
                currentTravelScope = next;
                travelOverrides = next != null ? next.changes : List.of();
                guardedSettings = next != null ? next.settings : null;
            }
        });
    }

    private static void restoreBuildSettings(BuildSettings clear) {
        restoreOverridesWithReport(clear.overrides());
    }

    private static void restoreOverrides(List<SettingOverride> changes) {
        restoreOverridesWithReport(changes);
    }

    /**
     * Unwinds {@code changes} in reverse (LIFO) order. Each entry is restored only if its live
     * value still equals what this scope applied, and the restored value is read back before
     * counting as verified. Manual edits are recorded in {@code conflicts}; exceptions or read-back
     * mismatches are recorded in {@code failed}.
     */
    static RestoreReport restoreOverridesWithReport(List<SettingOverride> changes) {
        List<String> conflicts = new java.util.ArrayList<>();
        List<String> failed = new java.util.ArrayList<>();
        for (int i = changes.size() - 1; i >= 0; i--) {
            SettingOverride override = changes.get(i);
            try {
                Object current = override.field().get(override.setting());
                if (!Objects.equals(current, override.value())) {
                    conflicts.add(override.name());
                    continue;
                }
                override.field().set(override.setting(), override.before());
                Object verified = override.field().get(override.setting());
                if (!Objects.equals(verified, override.before())) {
                    failed.add(override.name());
                }
            } catch (ReflectiveOperationException | RuntimeException error) {
                failed.add(override.name());
                warnScoped("Could not restore scoped Baritone setting {}", override.name(), error);
            }
        }
        if (!conflicts.isEmpty() || !failed.isEmpty()) {
            warnScoped("Scoped Baritone setting restore incomplete: conflicts={} failed={}", conflicts, failed);
        }
        return new RestoreReport(conflicts.isEmpty() && failed.isEmpty(), conflicts, failed);
    }

    /** Runs on the game thread and leaves any unrelated Baritone settings alone. */
    public static void updateBuildSettings() {
        BuildSettings clear = activeBuild;
        if (clear == null) return;
        try {
            if (!Boolean.TRUE.equals(clear.isActive().invoke(clear.builder()))) {
                activeBuild = null;
                restoreBuildSettings(clear);
                return;
            }
            boolean cancel = clear.level() != Minecraft.getInstance().level
                    || !(clear.clearing() ? NeuroConfig.get().allowBreak : NeuroConfig.get().allowPlace);
            for (SettingOverride override : clear.overrides()) {
                cancel |= !Objects.equals(override.field().get(override.setting()), override.value());
                if (override.name().equals("allowBreak") && Boolean.TRUE.equals(override.value()))
                    cancel |= !NeuroConfig.get().allowBreak;
            }
            if (cancel) cancelInternal();
        } catch (ReflectiveOperationException error) {
            LogHolder.LOGGER.warn("Could not inspect the active Baritone build task", error);
            cancelInternal();
        }
    }

    private static JsonObject buildPlanResult(String reason, String detail) {
        JsonObject result = new JsonObject();
        result.addProperty("ok", "started".equals(reason));
        result.addProperty("reason", reason);
        if (!detail.isBlank()) result.addProperty("detail", detail);
        return result;
    }

    public static String farmReport(Object[] args) {
        return runCommandReport(args.length > 0
                ? "farm " + ((Number) args[0]).intValue()
                : "farm").toString();
    }

    public static String exploreReport(Object[] args) {
        return runCommandReport(args.length >= 2
                ? "explore " + ((Number) args[0]).intValue() + " " + ((Number) args[1]).intValue()
                : "explore").toString();
    }

    public static String followReport(Object[] args) {
        String target = args.length > 0 ? String.valueOf(args[0]) : "entities";
        return runCommandReport("follow " + target).toString();
    }

    public static String tunnelReport(Object[] args) {
        return runCommandReport("tunnel").toString();
    }

    /** JS binding for {@link #runWatch(double)}, as a JSON string. */
    public static String watchReport(Object[] args) {
        double timeoutSec = args.length > 0 && args[0] instanceof Number n ? n.doubleValue() : 60.0;
        return runWatch(timeoutSec).toString();
    }

    public static boolean stop(Object[] args) {
        return cancel(args);
    }

    public static boolean cancelInternal() {
        clearKnownGoal(false);
        Object br = getPrimaryBaritone();
        if (br != null) {
            return ScriptEngine.submitToGameThread(() -> {
                try {
                    Object pb = br.getClass().getMethod("getPathingBehavior").invoke(br);
                    pb.getClass().getMethod("cancelEverything").invoke(pb);
                    if (activeBuild != null) {
                        restoreBuildSettings(activeBuild);
                        activeBuild = null;
                    }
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

    public static boolean cancel(Object[] args) {
        return cancelInternal();
    }

    public static boolean cancelOwned(Object[] args) {
        return ScriptEngine.submitToGameThread(() ->
                verifyOwnedNavigationOnGameThread(OWNERSHIP.knownGoal, OWNERSHIP.nativeNav) && cancelInternal());
    }

    public static boolean forceCancel(Object[] args) {
        clearKnownGoal(false);
        boolean ok = execCommand("forcecancel");
        cancelInternal();
        return ok;
    }

    public static boolean pause(Object[] args) {
        return execCommand("pause");
    }

    public static boolean resume(Object[] args) {
        return execCommand("resume");
    }

    /** True when the process in control is the pause/resume process rather than real work. */
    private static boolean isPauseProcess(Object process) {
        if (process == null) return false;
        String simple = process.getClass().getSimpleName().toLowerCase(Locale.ROOT);
        if (simple.contains("pause")) return true;
        try {
            Object name = process.getClass().getMethod("displayName").invoke(process);
            return name != null && String.valueOf(name).toLowerCase(Locale.ROOT).contains("pause");
        } catch (Exception ignored) {
            return false;
        }
    }

    private static StateCheck queryBaritoneState() {
        return queryBaritoneState(false);
    }

    private static StateCheck queryBaritoneState(boolean observeGuardPause) {
        return queryBaritoneState(observeGuardPause,null);
    }

    private static StateCheck queryBaritoneState(boolean observeGuardPause, JsonObject trace) {
        if (!isAnyAvailable()) {
            return StateCheck.unavailable("Baritone is not installed.");
        }
        Class<?> api = resolveBaritoneApiClass();
        if (api == null) {
            String detail = "Baritone native API (baritone.api.BaritoneAPI) is unavailable in "
                    + mode(null) + " mode; cannot observe Baritone state.";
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
                    if (observeGuardPause && CombatGuard.get().holdsBaritonePause()) {
                        return new StateCheck(BaritoneState.GUARD_PAUSED, "");
                    }
                    boolean pathing = (boolean) pb.getClass().getMethod("isPathing").invoke(pb);
                    if (pathing && trace != null) {
                        try {
                            var sample = new JsonObject();
                            describePath(br,pb,sample);
                            if (sample.has("index")) trace.add("lastPath",sample);
                        } catch (ReflectiveOperationException | RuntimeException ignored) {
                            // Optional telemetry cannot change the outcome of navigation.
                        }
                    }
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
                        // A paused task still holds control; reporting it as active work made
                        // baritone/status claim "active, paused:false" during a guard pause.
                        return isPauseProcess(opt.get()) ? StateCheck.idle() : StateCheck.active();
                    }
                    return StateCheck.idle();
                } catch (Exception | LinkageError e) {
                    String detail = describeException(e);
                    lastBaritoneError = detail;
                    LogHolder.LOGGER.warn("Failed to read Baritone state: {}", detail);
                    return StateCheck.error(detail);
                }
            });
        } catch (Exception e) {
            String detail = describeException(e);
            lastBaritoneError = detail;
            LogHolder.LOGGER.warn("Failed to query Baritone state on game thread: {}", detail);
            return StateCheck.error(detail);
        }
    }

    public static boolean isActiveInternal() {
        return queryBaritoneState().state() == BaritoneState.ACTIVE;
    }

    public static boolean isBuilderPlacement(String name) {
        Class<?> api = resolveBaritoneApiClass();
        if (api == null) return false;
        try {
            Class<?> controller = api.getClassLoader().loadClass("baritone.api.utils.IPlayerController");
            boolean fromBaritone = PLACEMENT_STACK.walk(frames -> frames.anyMatch(
                    frame -> controller.isAssignableFrom(frame.getDeclaringClass())));
            if (!fromBaritone) return false;
            ProcessInfo process = currentProcess();
            return process != null && !process.paused() && (process.name().equals("Building " + name)
                    || process.name().startsWith("Building " + name + " "));
        } catch (ClassNotFoundException | LinkageError ignored) {
            return false;
        }
    }

    public static boolean idleForFlow() {
        return queryBaritoneState(true).state() == BaritoneState.IDLE && !isPausedNow();
    }

    public static boolean idleForBuildCleanup() {
        return queryBaritoneState().state() == BaritoneState.IDLE && !probeProcess("getBuilderProcess").active();
    }

    public static boolean idle() {
        return queryBaritoneState().state() == BaritoneState.IDLE;
    }

    /** Client-thread summary for single-tick player state snapshots. */
    public static String navigationStateSummary() {
        if (!isAnyAvailable()) return "unavailable";
        StateCheck check = queryBaritoneState(true);
        if (check.state() == BaritoneState.GUARD_PAUSED || isPausedNow()) return "paused";
        if (check.state() == BaritoneState.ACTIVE) return "active";
        if (check.state() == BaritoneState.ERROR) return "error";
        return "idle";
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
                if (isPauseProcess(opt.get())) {
                    return false;
                }
            }
            return true;
        } catch (Exception | LinkageError e) {
            String detail = describeException(e);
            if (!detail.equals(lastBaritoneError)) {
                lastBaritoneError = detail;
                LogHolder.LOGGER.warn("Fast Baritone state check failed: {}", detail);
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
    public static JsonObject waitUntil(Object[] args) {
        boolean ownedOnly = args.length > 3 && Boolean.TRUE.equals(args[3]);
        if (!ownedOnly) return waitWithTrace(args, null);
        return waitWithTrace(args, null, true, OWNERSHIP.knownGoal, OWNERSHIP.nativeNav);
    }

    public static JsonObject waitWithTrace(Object[] args, JsonObject trace) {
        return waitWithTrace(args, trace, false, null, null);
    }

    private static JsonObject waitWithTrace(Object[] args, JsonObject trace, boolean ownedOnly,
                                            KnownGoal scopedGoal, NativeNavigation scopedNative) {
        double timeoutSec = args.length > 0 && args[0] instanceof Number n ? n.doubleValue() : 15.0;
        double stallSec = args.length > 1 && args[1] instanceof Number n2 ? n2.doubleValue() : 4.0;
        boolean failOnWarning = args.length <= 2 || (boolean) args[2];

        long startMs = System.currentTimeMillis();
        long warnSinceMs = (lastNavStartMs > 0L && startMs - lastNavStartMs <= 10_000L) ? lastNavStartMs : startMs;
        KnownGoal expectedGoal = scopedGoal != null ? scopedGoal : OWNERSHIP.knownGoal;
        Object expectedOwner = ownedOnly ? ScriptEngine.currentRunOwner() : null;
        long timeoutMs = (long) (Math.max(0.5, timeoutSec) * 1000.0);
        long deadline = startMs + timeoutMs;
        long graceMs = Math.max(2000L, timeoutMs / 3L);
        long startGraceDeadline = Math.min(deadline, startMs + graceMs);
        long stallMs = (long) (Math.max(0.0, stallSec) * 1000.0);

        String reason = "completed";
        boolean ok = true;
        String detail = "";
        boolean sawActive = false;

        Runnable cancelStep = ownedOnly
                ? () -> cancelOwnedIfCurrent(scopedGoal, scopedNative)
                : BaritoneBridge::cancelInternal;
        java.util.function.BooleanSupplier stillOwned = () -> !ownedOnly
                || ScriptEngine.submitToGameThread(() -> verifyOwnedNavigationOnGameThread(scopedGoal, scopedNative, true));

        if (ScriptEngine.get().isAborted()) {
            cancelStep.run();
            ok = false;
            reason = "aborted";
            detail = "Script aborted";
        } else if (!stillOwned.getAsBoolean()) {
            ok = false;
            reason = "navigation_changed";
            detail = "Navigation ownership changed before waiting";
        } else {
            StateCheck initialCheck = queryBaritoneState(true);
            if (initialCheck.state() == BaritoneState.UNAVAILABLE) {
                ok = false;
                reason = "baritone_unavailable";
                detail = initialCheck.detail();
            } else if (initialCheck.state() == BaritoneState.ERROR) {
                ok = false;
                reason = "baritone_reflection_error";
                detail = initialCheck.detail();
            } else {
                if (initialCheck.state() == BaritoneState.ACTIVE || initialCheck.state() == BaritoneState.GUARD_PAUSED) {
                    sawActive = true;
                }
                ScriptEngine.waitTicks(3);
                while (true) {
                    if (ScriptEngine.get().isAborted()) {
                        cancelStep.run();
                        ok = false;
                        reason = "aborted";
                        detail = "Script aborted";
                        break;
                    }
                    if (!stillOwned.getAsBoolean()) {
                        ok = false;
                        reason = "navigation_changed";
                        detail = "Navigation ownership changed while waiting";
                        break;
                    }
                    // Check warnings BEFORE Baritone state: if Baritone logged "Unable to path" and already stopped,
                    // it must fail fast as baritone_warning rather than returning a false "completed".
                    if (failOnWarning) {
                        String warn = TelemetryTracker.get().getLatestWarningSince(warnSinceMs);
                        if (warn != null) {
                            cancelStep.run();
                            ok = false;
                            reason = "baritone_warning";
                            detail = warn;
                            break;
                        }
                    }
                    StateCheck stateCheck = queryBaritoneState(true,trace);
                    if (stateCheck.state() == BaritoneState.UNAVAILABLE) {
                        ok = false;
                        reason = "baritone_unavailable";
                        detail = stateCheck.detail();
                        break;
                    }
                    if (stateCheck.state() == BaritoneState.ERROR) {
                        cancelStep.run();
                        ok = false;
                        reason = "baritone_reflection_error";
                        detail = stateCheck.detail();
                        break;
                    }
                    boolean guardPaused = stateCheck.state() == BaritoneState.GUARD_PAUSED;
                    if (guardPaused || stateCheck.state() == BaritoneState.ACTIVE) {
                        sawActive = true;
                    } else {
                        // IDLE
                        if (!stillOwned.getAsBoolean()) {
                            ok = false;
                            reason = "navigation_changed";
                            detail = "Navigation ownership changed before completion";
                            break;
                        }
                        if (expectedGoal != null) {
                            double dist = distanceToKnownGoal(expectedGoal);
                            boolean retired = retireNavigationOnGameThread(expectedOwner, expectedGoal, scopedNative, ownedOnly);
                            if (ownedOnly && !retired) {
                                ok = false;
                                reason = "navigation_changed";
                                detail = "Navigation ownership changed before completion";
                                break;
                            }
                            if (dist < 0) {
                                ok = false;
                                reason = "goal_not_reached";
                                detail = "Player/world not ready while verifying target ("
                                        + expectedGoal.x() + ", " + expectedGoal.y() + ", " + expectedGoal.z() + ")";
                                break;
                            }
                            if (dist > expectedGoal.maxDistance()) {
                                ok = false;
                                reason = "goal_not_reached";
                                detail = String.format(Locale.ROOT,
                                        "Baritone stopped %.1f blocks from target (%d, %d, %d) [max=%.1f]",
                                        dist, expectedGoal.x(), expectedGoal.y(), expectedGoal.z(), expectedGoal.maxDistance());
                                break;
                            }
                            ok = true;
                            reason = "completed";
                            break;
                        }
                        if (sawActive) {
                            boolean retired = retireNavigationOnGameThread(expectedOwner, null, scopedNative, ownedOnly);
                            if (ownedOnly && !retired) {
                                ok = false;
                                reason = "navigation_changed";
                                detail = "Navigation ownership changed before completion";
                                break;
                            }
                            ok = true;
                            reason = "completed";
                            break;
                        }
                        long now = System.currentTimeMillis();
                        if (now >= deadline) {
                            cancelStep.run();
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
                    if (!guardPaused && stallMs > 0 && TelemetryTracker.get().getCurrentStallMs() >= stallMs) {
                        cancelStep.run();
                        ok = false;
                        reason = "stalled";
                        detail = "No movement for " + String.format(Locale.ROOT, "%.1fs", TelemetryTracker.get().getCurrentStallMs() / 1000.0);
                        break;
                    }
                    if (System.currentTimeMillis() >= deadline) {
                        cancelStep.run();
                        ok = false;
                        reason = "timeout";
                        detail = "Exceeded " + timeoutSec + "s";
                        break;
                    }
                    ScriptEngine.waitTicks(2);
                }
            }
        }

        JsonObject res = new JsonObject();
        res.addProperty("ok", ok);
        res.addProperty("reason", reason);
        res.addProperty("detail", detail);
        res.addProperty("elapsedMs", System.currentTimeMillis() - startMs);
        return res;
    }

    /** Pause state for the MCP control tools, which answer without entering the script engine. */
    public static boolean isPausedNow() {
        Object br = getPrimaryBaritone();
        if (br == null) return false;
        return ScriptEngine.submitToGameThread(() -> {
            try {
                Object proc = br.getClass().getMethod("getPathingControlManager").invoke(br);
                Object cur = proc.getClass().getMethod("mostRecentInControl").invoke(proc);
                if (cur instanceof java.util.Optional<?> opt && opt.isPresent()) {
                    Object p = opt.get();
                    return isPauseProcess(p);
                }
            } catch (Exception ignored) {
            }
            return false;
        });
    }

    /**
     * Sends a command without touching navigation ownership. The combat guard pauses and resumes
     * tasks from the client tick, where claiming navigation would clear a running script's claim.
     */
    public static boolean runQuietCommand(String command) {
        Object br = getPrimaryBaritone();
        if (br == null) return false;
        return ScriptEngine.submitToGameThread(() -> {
            try {
                Object manager = br.getClass().getMethod("getCommandManager").invoke(br);
                return Boolean.TRUE.equals(manager.getClass()
                        .getMethod("execute", String.class).invoke(manager, command));
            } catch (Exception | LinkageError e) {
                lastBaritoneError = describeException(e);
                LogHolder.LOGGER.warn("Quiet Baritone command '{}' failed: {}", command, lastBaritoneError);
                return false;
            }
        });
    }

    public static boolean pauseTaskQuiet() {
        return runQuietCommand("pause");
    }

    public static boolean resumeTaskQuiet() {
        return runQuietCommand("resume");
    }

    public static boolean command(Object[] args) {
        String raw = String.valueOf(args[0]).trim();
        trackCommandState(raw);
        return execCommand(raw);
    }

    /** Known-goal and navigation bookkeeping shared by {@code br.command} and {@code baritone/command}. */
    private static void trackCommandState(String command) {
        String normalized = BaritoneVerbs.normalize(command);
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
    }

    /**
     * JS binding for {@link #runCommandReport(String)}. Returns the report as a JSON string so
     * scripts can {@code JSON.parse} it and the MCP layer can pass it through unchanged.
     */
    public static String commandReport(Object[] args) {
        String raw = args.length > 0 && args[0] != null ? String.valueOf(args[0]) : "";
        return runCommandReport(raw).toString();
    }

    /** JS binding for {@link #buildStatusReport()}, as a JSON string. */
    public static String statusReport(Object[] args) {
        return buildStatusReport().toString();
    }

    /**
     * Runs any Baritone verb and reports what can actually be known about it:
     * whether the line was accepted, whether a process took control, and whether Baritone
     * logged a failure in the meantime.
     *
     * <p>Success here means "the task is running", never "the task finished". Verbs such as
     * {@code mine} or {@code farm} have no terminal condition the mod could verify, so they
     * stay watchable through {@code baritone/status} and {@code script/watch}.
     */
    public static JsonObject runCommandReport(String rawCommand) {
        long startMs = System.currentTimeMillis();
        String normalized = BaritoneVerbs.normalize(rawCommand);
        String verb = BaritoneVerbs.verb(normalized);

        JsonObject out = new JsonObject();
        out.addProperty("command", normalized);
        out.addProperty("mode", mode(null));
        out.addProperty("accepted", false);
        out.addProperty("active", false);

        if (normalized.isEmpty()) {
            return commandFailure(out, "invalid_argument", "Command is empty.", startMs);
        }
        if (!isAnyAvailable()) {
            return commandFailure(out, "baritone_unavailable", "Baritone is not installed.", startMs);
        }

        trackCommandState(normalized);
        long warnSequence = TelemetryTracker.get().getWarningSequence();
        boolean accepted;
        try {
            accepted = execCommand(normalized);
        } catch (RuntimeException e) {
            return commandFailure(out, "baritone_unavailable", e.getMessage(), startMs);
        }
        out.addProperty("accepted", accepted);
        if (!accepted) {
            return commandFailure(out, "unknown_command",
                    "Baritone did not accept '" + verb + "' (unknown verb, or the API rejected it).", startMs);
        }
        if (!isNativeAvailable()) {
            // Chat fallback: the line went out, but nothing about its effect is observable.
            return commandFailure(out, "not_verified",
                    "Baritone is reachable only through chat, so the outcome cannot be observed.", startMs);
        }

        boolean idleTerminal = BaritoneVerbs.isIdleTerminal(verb);
        if (!idleTerminal) settleBeforeProbe();

        StateCheck state = queryBaritoneState();
        if (state.state() == BaritoneState.UNAVAILABLE) {
            return commandFailure(out, "baritone_unavailable", state.detail(), startMs);
        }
        if (state.state() == BaritoneState.ERROR) {
            return commandFailure(out, "baritone_reflection_error", state.detail(), startMs);
        }

        String processGetter = BaritoneVerbs.processGetter(verb);
        // Only the verb's own process counts: an unrelated task already pathing must not make a
        // refused command look started.
        ProcessState process = probeProcess(processGetter);
        boolean started = process.active();
        out.addProperty("active", started);
        out.addProperty("processPaused", process.paused());

        if (started && process.paused()) {
            String warning = TelemetryTracker.get().getLastWarningText();
            return commandFailure(out, "baritone_paused",
                    warning.isEmpty()
                            ? "Baritone paused this task; resume with baritone/command(\"resume\")."
                            : warning, startMs);
        }

        if (started || idleTerminal || processGetter == null) {
            // A verb without a process (set, help, waypoints, ...) is done once accepted;
            // a cancellation is done once Baritone is idle. Neither needs a start sample.
            String detail = "";
            if (!started) {
                detail = idleTerminal
                        ? "Baritone is no longer running a task."
                        : "Baritone accepted the command; this verb starts no process to observe.";
            }
            out.addProperty("ok", true);
            out.addProperty("reason", "");
            out.addProperty("detail", detail);
            out.addProperty("etaSeconds", started ? eta(null) : -1.0);
            out.addProperty("elapsedMs", System.currentTimeMillis() - startMs);
            return out;
        }

        String warning = TelemetryTracker.get().getWarningSince(warnSequence);
        if (warning != null) {
            return commandFailure(out, "baritone_error", warning, startMs);
        }
        return commandFailure(out, "not_started",
                "Baritone accepted the command but no process took control within "
                        + BaritoneVerbs.START_GRACE_TICKS + " ticks.", startMs);
    }

    /**
     * Blocks until the running Baritone task stops, fails, pauses itself, or the timeout
     * expires. "ended" only means the process is no longer running: mine, farm and explore have
     * no success signal, so an end without a warning is the most that can be observed.
     */
    public static JsonObject runWatch(double timeoutSeconds) {
        if (!Double.isFinite(timeoutSeconds) || timeoutSeconds < 1 || timeoutSeconds > 600)
            throw new IllegalArgumentException("timeoutSeconds must be between 1 and 600.");
        long startMs = System.nanoTime() / 1_000_000L;
        double timeout = timeoutSeconds;

        JsonObject out = new JsonObject();
        if (!isAnyAvailable()) {
            return watchResult(out, false, "baritone_unavailable", "Baritone is not installed.", startMs);
        }
        if (!isNativeAvailable()) {
            return watchResult(out, false, "not_verified",
                    "Baritone is reachable only through chat, so no task can be observed.", startMs);
        }

        long warnSequence = TelemetryTracker.get().getWarningSequence();
        long deadline = startMs + (long) (timeout * 1000.0);
        boolean sawTask = false;
        boolean waitedForStart = false;
        while (true) {
            String warning = TelemetryTracker.get().getWarningSince(warnSequence);
            if (warning != null) {
                return watchResult(out, false, "baritone_error", warning, startMs);
            }
            WatchState observation = observeWatchState();
            StateCheck state = observation.state();
            if (state.state() == BaritoneState.UNAVAILABLE) {
                return watchResult(out, false, "baritone_unavailable", state.detail(), startMs);
            }
            if (state.state() == BaritoneState.ERROR) {
                return watchResult(out, false, "baritone_reflection_error", state.detail(), startMs);
            }
            if (observation.guardPaused()) {
                sawTask = true;
            } else {
                ProcessInfo process = observation.process();
                if (observation.explicitPause() || (process != null && process.paused())) {
                    String name = process != null && !process.name().isEmpty() ? process.name() : "the task";
                    return watchResult(out, false, "baritone_paused",
                            "Baritone paused " + name + "; resume with baritone/control.", startMs);
                }
                if (state.state() == BaritoneState.ACTIVE) {
                    sawTask = true;
                } else if (sawTask) {
                    return watchResult(out, true, "ended",
                            "Baritone stopped running the task; whether it finished is not observable.", startMs);
                } else if (waitedForStart) {
                    return watchResult(out, false, "not_started", "No Baritone task was running to watch.", startMs);
                } else {
                    waitedForStart = true;
                    settleBeforeProbe();
                    continue;
                }
            }
            if (System.nanoTime() / 1_000_000L >= deadline) {
                return watchResult(out, false, "timeout",
                        "Still running after " + String.format(Locale.ROOT, "%.0fs", timeout) + ".", startMs);
            }
            try {
                ScriptEngine.waitTicks(2);
            } catch (RuntimeException e) {
                if (ScriptEngine.get().isAborted()) {
                    return watchResult(out, false, "aborted", "Watching was aborted.", startMs);
                }
                throw e;
            }
        }
    }

    private record WatchState(StateCheck state, boolean guardPaused, boolean explicitPause, ProcessInfo process) {}

    private static WatchState observeWatchState() {
        return ScriptEngine.submitToGameThread(() -> {
            StateCheck state = queryBaritoneState();
            boolean guardPaused = CombatGuard.get().holdsBaritonePause();
            boolean explicitPause = !guardPaused && isPausedNow();
            ProcessInfo process = !guardPaused && state.state() == BaritoneState.ACTIVE ? currentProcess() : null;
            return new WatchState(state, guardPaused, explicitPause, process);
        });
    }

    private static JsonObject watchResult(JsonObject out, boolean ok, String reason, String detail, long startMs) {
        out.addProperty("ok", ok);
        out.addProperty("reason", reason);
        out.addProperty("detail", detail == null ? "" : detail);
        out.addProperty("elapsedMs", System.nanoTime() / 1_000_000L - startMs);
        return out;
    }

    /** Mode, activity, current process, ETA and the most recent Baritone complaint. */
    private static Object read(Object instance, String method) throws ReflectiveOperationException {
        return instance.getClass().getMethod(method).invoke(instance);
    }

    /** Client thread only. No disk reads, region loading or cache writes. */
    public static BlockState cachedBlock(BlockPos pos) {
        var level = Minecraft.getInstance().level;
        if (level == null || level.isOutsideBuildHeight(pos)) return null;
        try {
            Object br = getPrimaryBaritone();
            if (br == null) return null;
            Object world = read(read(br,"getWorldProvider"),"getCurrentWorld");
            if (world == null) return null;
            Object cache = read(world,"getCachedWorld");
            int x = pos.getX(), z = pos.getZ();
            if (!Boolean.TRUE.equals(cache.getClass().getMethod("isCached",int.class,int.class).invoke(cache,x,z))) return null;
            Object region = cache.getClass().getMethod("getRegion",int.class,int.class).invoke(cache,x>>9,z>>9);
            return region == null ? null : (BlockState)region.getClass().getMethod("getBlock",int.class,int.class,int.class)
                    .invoke(region,x & 511,pos.getY(),z & 511);
        } catch (ReflectiveOperationException | RuntimeException ignored) { return null; }
    }

    /** Bounded native path snapshot. Never start, cancel or recalculate a process here. */
    public static JsonObject pathReport() {
        return ScriptEngine.submitToGameThread(() -> {
            var out = new JsonObject();
            var p = Minecraft.getInstance().player;
            if (p == null) return out;
            var feet = p.blockPosition();
            var sides = new JsonObject();
            for (var dir : net.minecraft.core.Direction.Plane.HORIZONTAL) {
                var cell = feet.relative(dir);
                if (!p.level().hasChunkAt(cell)) continue;
                for (int h=0;h<2;h++) {
                    var q = cell.above(h);
                    var state = p.level().getBlockState(q);
                    if (!state.getCollisionShape(p.level(),q).isEmpty()) {
                        sides.addProperty(dir.getName(),net.minecraft.core.registries.BuiltInRegistries.BLOCK
                                .getKey(state.getBlock()).toString()+"@"+h);
                        break;
                    }
                }
            }
            out.add("blocked",sides);
            try {
                out.add("sight", com.neurobridge.api.WorldApi.navigationSight(p));
            } catch (RuntimeException ignored) {
                // A modded collision shape must not hide the navigation failure.
            }
            try {
                Object br = getPrimaryBaritone();
                if (br == null) return out;
                Object behavior = read(br,"getPathingBehavior");
                Object goal = read(behavior,"getGoal");
                if (goal != null) out.addProperty("goal",goal.getClass().getSimpleName());
                out.addProperty("calculating",((java.util.Optional<?>)read(behavior,"getInProgress")).isPresent());
                out.addProperty("nextSegment",read(behavior,"getNext")!=null);
                var active = new com.google.gson.JsonArray();
                for (String name : List.of("CustomGoal","Mine","Builder","Follow","Explore","Farm","GetToBlock")) {
                    var state = probeProcess("get"+name+"Process");
                    if (state.active()) active.add(name);
                }
                out.add("processes",active);
                describePath(br,behavior,out);
            } catch (ReflectiveOperationException | RuntimeException e) { out.addProperty("nativeUnavailable",true); }
            return out;
        });
    }

    private static void describePath(Object br, Object behavior, JsonObject out) throws ReflectiveOperationException {
        Object executor = read(behavior,"getCurrent");
        if (executor == null) return;
        Object path = read(executor,"getPath");
        int index = (int)read(executor,"getPosition");
        // Path itself is package-private in 1.10.5. Invoke its public contract.
        var contract=Class.forName("baritone.api.pathing.calc.IPath",true,br.getClass().getClassLoader());
        var nodes = (List<?>)contract.getMethod("positions").invoke(path);
        out.addProperty("index",index);
        out.addProperty("length",nodes.size());
        out.addProperty("expanded",(int)contract.getMethod("getNumNodesConsidered").invoke(path));
        var ahead = new com.google.gson.JsonArray();
        for (int i=Math.max(0,index);i<Math.min(nodes.size(),index+5);i++) {
            var q = (BlockPos)nodes.get(i);
            var xyz = new com.google.gson.JsonArray();
            xyz.add(q.getX()); xyz.add(q.getY()); xyz.add(q.getZ());
            ahead.add(xyz);
        }
        out.add("ahead",ahead);
        if (!nodes.isEmpty()) {
            var end = (BlockPos)nodes.get(nodes.size()-1);
            var xyz = new com.google.gson.JsonArray();
            xyz.add(end.getX()); xyz.add(end.getY()); xyz.add(end.getZ());
            out.add("segmentEnd",xyz);
        }

    }

    public static JsonObject buildStatusReport() {
        JsonObject out = new JsonObject();
        out.addProperty("mode", mode(null));
        out.addProperty("loaded", isAnyAvailable());

        StateCheck state = queryBaritoneState();
        out.addProperty("state", state.state().name().toLowerCase(Locale.ROOT));
        out.addProperty("active", state.state() == BaritoneState.ACTIVE);
        out.addProperty("paused", isPausedNow());
        if (!state.detail().isEmpty()) out.addProperty("detail", state.detail());
        out.addProperty("etaSeconds", state.state() == BaritoneState.ACTIVE ? eta(null) : -1.0);

        ProcessInfo process = currentProcess();
        if (process != null && !process.name().isEmpty()) out.addProperty("process", process.name());
        out.addProperty("processPaused", process != null && process.paused());
        String warning = TelemetryTracker.get().getLastWarningText();
        if (!warning.isEmpty()) out.addProperty("lastWarning", warning);
        if (!lastBaritoneError.isEmpty()) out.addProperty("lastError", lastBaritoneError);
        return out;
    }

    private static JsonObject commandFailure(JsonObject out, String reason, String detail, long startMs) {
        out.addProperty("ok", false);
        out.addProperty("reason", reason);
        out.addProperty("detail", detail == null ? "" : detail);
        out.addProperty("elapsedMs", System.currentTimeMillis() - startMs);
        return out;
    }

    /**
     * Gives Baritone a few ticks to install its goal before the caller judges the command.
     * Never blocks the game thread; a caller on it gets an immediate probe instead.
     */
    private static void settleBeforeProbe() {
        if (Minecraft.getInstance().isSameThread()) return;
        try {
            ScriptEngine.waitTicks(BaritoneVerbs.START_GRACE_TICKS);
        } catch (RuntimeException e) {
            LogHolder.LOGGER.debug("Could not wait for a Baritone start sample: {}", e.getMessage());
        }
    }

    /** Whether the {@code getter} process reports itself active, and whether it paused itself. */
    private record ProcessState(boolean active, boolean paused) {
        static final ProcessState MISSING = new ProcessState(false, false);
    }

    /** Process name and pause flag for {@code baritone/status}. */
    private record ProcessInfo(String name, boolean paused) {}

    private static ProcessState probeProcess(String getter) {
        if (getter == null) return ProcessState.MISSING;
        Object br = getPrimaryBaritone();
        if (br == null) return ProcessState.MISSING;
        try {
            return ScriptEngine.submitToGameThread(() -> {
                try {
                    Object process = br.getClass().getMethod(getter).invoke(br);
                    if (process == null) return ProcessState.MISSING;
                    boolean active = Boolean.TRUE.equals(
                            process.getClass().getMethod("isActive").invoke(process));
                    boolean paused = false;
                    try {
                        // Only some processes (the builder) expose a pause flag; absence is "not paused".
                        paused = Boolean.TRUE.equals(
                                process.getClass().getMethod("isPaused").invoke(process));
                    } catch (NoSuchMethodException ignored) {
                    }
                    return new ProcessState(active, paused);
                } catch (Exception | LinkageError e) {
                    return ProcessState.MISSING;
                }
            });
        } catch (RuntimeException e) {
            return ProcessState.MISSING;
        }
    }

    /** Display name and pause flag of the process Baritone currently runs, or {@code null}. */
    private static ProcessInfo currentProcess() {
        Object br = getPrimaryBaritone();
        if (br == null) return null;
        return ScriptEngine.submitToGameThread(() -> {
            try {
                Object pcm = br.getClass().getMethod("getPathingControlManager").invoke(br);
                Object ctrl = pcm.getClass().getMethod("mostRecentInControl").invoke(pcm);
                if (ctrl instanceof java.util.Optional<?> opt && opt.isPresent()) {
                    Object process = opt.get();
                    boolean paused = false;
                    try {
                        paused = Boolean.TRUE.equals(
                                process.getClass().getMethod("isPaused").invoke(process));
                    } catch (NoSuchMethodException ignored) {
                    }
                    String name;
                    try {
                        Object displayed = process.getClass().getMethod("displayName").invoke(process);
                        name = displayed != null ? String.valueOf(displayed) : process.getClass().getSimpleName();
                    } catch (Exception ignored) {
                        name = process.getClass().getSimpleName();
                    }
                    return new ProcessInfo(name, paused);
                }
            } catch (Exception ignored) {
            }
            return null;
        });
    }

    /** Read a consistent set of setting values on one client tick. No setters here. */
    public static JsonObject settings(Object[] args) {
        if (args.length == 0 || args.length > 16) throw new IllegalArgumentException("Expected 1-16 setting names");
        String[] names = Arrays.stream(args).map(String::valueOf).toArray(String[]::new);
        Class<?> api = resolveBaritoneApiClass();
        return ScriptEngine.submitToGameThread(() -> {
            JsonObject result = new JsonObject();
            if (api == null) return result;
            try {
                Object settings = api.getMethod("getSettings").invoke(null);
                for (String name : names) {
                    Object value = settingValue(settings, name);
                    if (value != null) result.addProperty(name, value.toString());
                }
            } catch (ReflectiveOperationException error) {
                // A partial sample cannot establish safety.
                return new JsonObject();
            }
            return result;
        });
    }

    public static Object setting(Object[] args) {
        String name = String.valueOf(args[0]);
        if (args.length > 1) {
            String val = String.valueOf(args[1]);
            return ScriptEngine.submitToGameThread(() -> guardedSettings != null && SCOPED.contains(name)
                    ? scopedSetting(name, val) : execCommand("set " + name + " " + val));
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

    public static double eta(Object[] args) {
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

    public static String version(Object[] args) {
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
