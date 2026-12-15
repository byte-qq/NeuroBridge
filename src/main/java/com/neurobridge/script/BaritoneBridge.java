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
    private static final Logger LOGGER = LogUtils.getLogger();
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

    private record KnownGoal(int x, int y, int z, double maxDistance) {}

    private static volatile Class<?> cachedApiClass;
    private static volatile boolean loggerHooked;
    private static volatile KnownGoal activeKnownGoal;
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

    /**
     * Applies {@code baritoneFailureTimeoutMs} from the NeuroBridge config to Baritone's own
     * {@code failureTimeoutMS}. A value of 0 keeps whatever Baritone was configured with.
     *
     * <p>Baritone's default waits two seconds before admitting that no path exists, which is
     * longer than an MCP caller wants to wait for a refusal. Writing the setting directly
     * avoids the chat line that {@code #set} prints, and is idempotent so {@code /nb reload}
     * can apply a changed value.
     */
    public static void applyConfiguredTimeouts() {
        int ms = NeuroConfig.get().baritoneFailureTimeoutMs;
        if (ms <= 0) return;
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
                LOGGER.info("Baritone failureTimeoutMS {} -> {} ms", previous, ms);
            } catch (Exception | LinkageError e) {
                LOGGER.warn("Could not apply Baritone failureTimeoutMS: {}", describeException(e));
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
                LOGGER.warn("Cannot release hunt follow", e);
            } finally {
                restoreOverrides(List.of(radius));
            }
        }
    }

    private static boolean noTerrainEdits(Object settings) throws ReflectiveOperationException {
        return Boolean.FALSE.equals(settingValue(settings, "allowBreak"))
                && Boolean.FALSE.equals(settingValue(settings, "allowPlace"))
                && List.of().equals(settingValue(settings, "allowBreakAnyway"));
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
                    boolean executed = executeNative(mgr,cmd);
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
        return gotoNearInternal(x, y, z, radius);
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
            start.invoke(process,composite);
            ScriptEngine.claimNavigation();
            return true;
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw new IllegalStateException("Native goal rejected",e);
        } catch (ReflectiveOperationException e) { return false; }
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

    /** Exact fallback for loaded ore overlooked by MineProcess across a chunk boundary. */
    public static boolean mineCell(BlockPos cell,String id,int seconds) {
        return ScriptEngine.submitToGameThread(() -> {
            var mc=Minecraft.getInstance();
            if (guardedSettings==null || !idleForFlow() || mc.level==null || !mc.level.hasChunkAt(cell)) return false;
            var guard=MiningGuard.create(id,seconds);
            if (!mc.level.getBlockState(cell).is(guard.target().getBlock()) ||
                    !mc.level.getBlockState(cell.below()).isFaceSturdy(mc.level,cell.below(),net.minecraft.core.Direction.UP)
                    || !mc.level.getBlockState(cell.above()).isAir()) return false;
            String reason=guard.check();
            if (reason!=null) throw new IllegalStateException(reason);
            if (!gotoNearInternal(cell.getX(),cell.getY(),cell.getZ(),0)) return false;
            ScriptEngine.guardMine(guard);
            return true;
        });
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
                        settingOverride(settings, "allowBreak", false),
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
            LOGGER.warn("Cannot start Baritone build plan: {}", lastBaritoneError);
            return buildPlanResult("baritone_reflection_error", lastBaritoneError);
        }
    }

    private static String incompatibleBuildSetting(Object settings, boolean clear, boolean layers) throws ReflectiveOperationException {
        if (!clear && (!Boolean.FALSE.equals(settingValue(settings, "allowBreak"))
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

    private record SettingOverride(Object setting, Field field, Object before, Object value) {}
    private record BuildSettings(ClientLevel level, Object builder, Method isActive, List<SettingOverride> overrides, boolean clearing) {}

    private static SettingOverride settingOverride(Object settings, String name, Object value) throws ReflectiveOperationException {
        Object setting = settings.getClass().getField(name).get(settings);
        Field field = setting.getClass().getField("value");
        return new SettingOverride(setting, field, field.get(setting), value);
    }

    // Only accessed on the client thread. Library runs are serialized by the input lease.
    private static List<SettingOverride> travelOverrides = List.of();
    private static final List<String> SCOPED = List.of("allowBreak", "allowPlace", "failureTimeoutMS", "followRadius",
            "minYLevelWhileMining","allowDownward","mineScanDroppedItems","mineMaxOreLocationsCount");
    private static Object guardedSettings;

    static int toolReserve() {
        try {
            Object settings = guardedSettings;
            if (settings == null) settings = resolveBaritoneApiClass().getMethod("getSettings").invoke(null);
            return Boolean.TRUE.equals(settingValue(settings, "itemSaver"))
                    ? ((Number) settingValue(settings, "itemSaverThreshold")).intValue() : 0;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot check Baritone item saver", e);
        }
    }

    // Avoid Baritone's persistent set command. Repeated writes keep the initial value.
    private static boolean scopedSetting(String name, String value) {
        try {
            Object current = settingValue(guardedSettings, name);
            Object next;
            if (current instanceof Boolean && ("true".equals(value) || "false".equals(value))) next = Boolean.valueOf(value);
            else if (current instanceof Integer) next = Integer.valueOf(value);
            else if (current instanceof Long) next = Long.valueOf(value);
            else return false;
            var change = settingOverride(guardedSettings, name, next);
            for (int i = 0; i < travelOverrides.size(); i++) {
                var old = travelOverrides.get(i);
                if (old.setting() != change.setting()) continue;
                if (!Objects.equals(old.value(), current)) return false;
                change = new SettingOverride(old.setting(), old.field(), old.before(), next);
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

    private static final List<String> TRAVEL_SETTINGS = List.of("allowWaterBucketFall",
            "allowPlaceInFluidsSource","allowPlaceInFluidsFlow","rightClickContainerOnArrival");

    // Baritone's set command saves the entire settings object. Keep temporary values
    // out of that file when a saved script changes an unrelated setting.
    private static boolean executeNative(Object manager, String command) throws ReflectiveOperationException {
        Method method = manager.getClass().getMethod("execute",String.class);
        String[] parts = command.strip().split("\\s+",3);
        if (travelOverrides.isEmpty() || !parts[0].equalsIgnoreCase("set"))
            return (boolean) method.invoke(manager,command);
        if (parts.length > 1 && TRAVEL_SETTINGS.stream().anyMatch(parts[1]::equalsIgnoreCase)) return false;
        var resume = new java.util.ArrayList<SettingOverride>();
        try {
            for (var change : travelOverrides) {
                if (Objects.equals(change.field().get(change.setting()),change.value())) {
                    change.field().set(change.setting(),change.before());
                    resume.add(change);
                }
            }
            return (boolean) method.invoke(manager,command);
        } finally {
            for (var change : resume) {
                if (Objects.equals(change.field().get(change.setting()),change.before()))
                    change.field().set(change.setting(),change.value());
            }
        }
    }

    /** Refuse persistent writes outside an owned travel scope. */
    public static boolean enableMineExit() {
        return ScriptEngine.submitToGameThread(() -> {
            try {
                return guardedSettings != null && NeuroConfig.get().allowBreak && NeuroConfig.get().allowPlace
                        && noTerrainEdits(guardedSettings)
                        && scopedSetting("failureTimeoutMS","2000")
                        && scopedSetting("allowBreak","true") && scopedSetting("allowPlace","true");
            } catch (ReflectiveOperationException e) {
                return false;
            }
        });
    }

    /** Scoped to managed gameplay and library runs. */
    public static AutoCloseable protectTravel() {
        var api = resolveBaritoneApiClass();
        if (api == null) return () -> {};
        var changes = ScriptEngine.submitToGameThread(() -> {
            var applied = new java.util.ArrayList<SettingOverride>();
            try {
                Object settings = api.getMethod("getSettings").invoke(null);
                for (String name : TRAVEL_SETTINGS) {
                    var change = settingOverride(settings,name,false);
                    change.field().set(change.setting(),false);
                    applied.add(change);
                }
                travelOverrides = applied;
                guardedSettings = settings;
                return applied;
            } catch (ReflectiveOperationException | RuntimeException e) {
                restoreOverrides(applied);
                throw new IllegalStateException("Cannot guard Baritone fluid settings",e);
            }
        });
        return () -> ScriptEngine.runUnownedOnGameThread(() -> {
            if (travelOverrides == changes) {
                travelOverrides = List.of();
                guardedSettings = null;
            }
            restoreOverrides(changes);
        });
    }

    private static void restoreBuildSettings(BuildSettings clear) {
        restoreOverrides(clear.overrides());
    }

    private static void restoreOverrides(List<SettingOverride> changes) {
        for (SettingOverride override : changes) {
            try {
                if (Objects.equals(override.field().get(override.setting()), override.value())) {
                    override.field().set(override.setting(), override.before());
                }
            } catch (ReflectiveOperationException error) {
                LOGGER.warn("Could not restore a scoped Baritone setting", error);
            }
        }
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
            }
            if (cancel) cancelInternal();
        } catch (ReflectiveOperationException error) {
            LOGGER.warn("Could not inspect the active Baritone build task", error);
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
        return ScriptEngine.submitToGameThread(() -> ScriptEngine.ownsNavigation() && cancelInternal());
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
    public static JsonObject waitUntil(Object[] args) {
        return waitWithTrace(args,null);
    }

    public static JsonObject waitWithTrace(Object[] args, JsonObject trace) {
        double timeoutSec = args.length > 0 && args[0] instanceof Number n ? n.doubleValue() : 15.0;
        double stallSec = args.length > 1 && args[1] instanceof Number n2 ? n2.doubleValue() : 4.0;
        boolean failOnWarning = args.length <= 2 || (boolean) args[2];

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
                    StateCheck stateCheck = queryBaritoneState(true,trace);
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
                    boolean guardPaused = stateCheck.state() == BaritoneState.GUARD_PAUSED;
                    if (guardPaused || stateCheck.state() == BaritoneState.ACTIVE) {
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
                    if (!guardPaused && stallMs > 0 && TelemetryTracker.get().getCurrentStallMs() >= stallMs) {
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
                LOGGER.warn("Quiet Baritone command '{}' failed: {}", command, lastBaritoneError);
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
        long startMs = System.currentTimeMillis();
        double timeout = Math.min(600.0, Math.max(1.0, timeoutSeconds));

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
            if (System.currentTimeMillis() >= deadline) {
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
        out.addProperty("elapsedMs", System.currentTimeMillis() - startMs);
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
            LOGGER.debug("Could not wait for a Baritone start sample: {}", e.getMessage());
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
