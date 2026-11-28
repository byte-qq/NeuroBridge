package com.neurobridge.script;

import com.mojang.logging.LogUtils;
import com.neurobridge.api.GuiApi;
import com.neurobridge.api.InventoryApi;
import com.neurobridge.api.McRootApi;
import com.neurobridge.api.PlayerApi;
import com.neurobridge.api.WorldApi;
import com.neurobridge.config.NeuroConfig;
import com.neurobridge.control.PlayerController;
import dev.latvian.mods.rhino.*;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import org.slf4j.Logger;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.Supplier;

/**
 * Rhino JS execution engine with tick-synchronized game-thread marshalling and clean abort support.
 */
public final class ScriptEngine {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final ScriptEngine INSTANCE = new ScriptEngine();
    private static final long MAX_JS_SLICE_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final long GAME_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(15);

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "NeuroBridge-Script");
        t.setDaemon(true);
        return t;
    });
    private final ConcurrentLinkedDeque<Runnable> gameQueue = new ConcurrentLinkedDeque<>();
    private final ThreadLocal<ScriptRun> currentRun = new ThreadLocal<>();
    private final Object tickMonitor = new Object();
    private long clientTicks;

    private boolean initialized;

    private volatile ScriptRun activeRun;
    private volatile ScriptRun navigationOwner;
    private volatile String lastResult = "";
    private volatile String lastError = "";
    private volatile long startedAtMs;
    private volatile long finishedAtMs;
    private volatile StringBuffer logBuffer = new StringBuffer();

    private ScriptEngine() {}

    public static ScriptEngine get() {
        return INSTANCE;
    }

    public synchronized void initialize() {
        if (this.initialized) return;
        try {
            // This Rhino fork creates an unbound context and has no Context.exit().
            createScope(Context.enter(), false);
            this.initialized = true;
            LOGGER.info("NeuroBridge ScriptEngine initialized.");
        } catch (Exception e) {
            LOGGER.error("Failed to initialize ScriptEngine", e);
        }
    }

    private static ScriptableObject createScope(Context cx, boolean mcp) throws NoSuchMethodException {
        ScriptableObject scope = mcp ? cx.initSafeStandardObjects() : cx.initStandardObjects();
        ScriptableObject mcObj = (ScriptableObject) cx.newObject(scope);
        bindFunctions(cx, mcObj, McRootApi.FUNCTIONS, McRootApi.class);
        ScriptableObject.putProperty(scope, "mc", mcObj, cx);
        ScriptableObject.putProperty(scope, "minecraft", mcObj, cx);
        ScriptableObject.putProperty(scope, "game", mcObj, cx);

        ScriptableObject playerObj = (ScriptableObject) cx.newObject(scope);
        bindFunctions(cx, playerObj, PlayerApi.FUNCTIONS, PlayerApi.class);
        ScriptableObject.putProperty(mcObj, "player", playerObj, cx);

        ScriptableObject worldObj = (ScriptableObject) cx.newObject(scope);
        bindFunctions(cx, worldObj, WorldApi.FUNCTIONS, WorldApi.class);
        ScriptableObject.putProperty(mcObj, "world", worldObj, cx);

        ScriptableObject invObj = (ScriptableObject) cx.newObject(scope);
        bindFunctions(cx, invObj, InventoryApi.FUNCTIONS, InventoryApi.class);
        ScriptableObject.putProperty(mcObj, "inv", invObj, cx);

        ScriptableObject guiObj = (ScriptableObject) cx.newObject(scope);
        bindFunctions(cx, guiObj, GuiApi.FUNCTIONS, GuiApi.class);
        ScriptableObject.putProperty(mcObj, "gui", guiObj, cx);

        ScriptableObject brObj = (ScriptableObject) cx.newObject(scope);
        bindFunctions(cx, brObj, BaritoneBridge.FUNCTIONS, BaritoneBridge.class);
        brObj.put(cx, "goto", brObj, new FunctionObject("goto",
                BaritoneBridge.class.getMethod("goto_", Context.class, Scriptable.class, Object[].class, Function.class),
                brObj, cx));
        ScriptableObject.putProperty(scope, "br", brObj, cx);
        ScriptableObject.putProperty(scope, "baritone", brObj, cx);
        return scope;
    }

    private static void bindFunctions(Context cx, ScriptableObject target, List<String> names, Class<?> owner) {
        for (String name : names) {
            try {
                Method m = owner.getMethod(name, Context.class, Scriptable.class, Object[].class, Function.class);
                target.put(cx, name, target, new FunctionObject(name, m, target, cx));
            } catch (NoSuchMethodException e) {
                LOGGER.warn("Missing JS method {}.{}: {}", owner.getSimpleName(), name, e.getMessage());
            }
        }
    }

    public boolean isRunning() {
        return activeRun != null;
    }

    public boolean isAborted() {
        ScriptRun run = currentRun.get();
        return Thread.currentThread().isInterrupted() || (run != null && run.cancelled);
    }

    public String getLastResult() {
        return lastResult;
    }

    public String getLastError() {
        return lastError;
    }

    public long getStartedAtMs() {
        return startedAtMs;
    }

    public long getFinishedAtMs() {
        return finishedAtMs;
    }

    public void appendLog(String line) {
        StringBuffer buf = this.logBuffer;
        synchronized (buf) {
            int remaining = 32768 - buf.length();
            if (remaining > 0) {
                buf.append(line, 0, Math.min(line.length(), remaining - 1)).append('\n');
            }
        }
        LOGGER.info("[Script] {}", line);
    }

    public String drainLogs() {
        return logBuffer.toString();
    }

    /**
     * Evaluate JS code synchronously and return its string result (prefixed by logs if any).
     */
    public String evalMcpSync(String code) throws Exception {
        Future<String> fut = startMcpScript(code);
        int timeout = Math.max(1, NeuroConfig.get().mcpEvalTimeoutSeconds);
        try {
            return fut.get(timeout, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new TimeoutException("Script timed out after " + timeout
                    + " seconds; use script/status to check progress or script/abort to cancel.");
        }
    }

    /**
     * Start JS execution asynchronously.
     */
    public Future<String> startScript(String code) {
        return startScript(code, false);
    }

    public Future<String> startMcpScript(String code) {
        return startScript(code, true);
    }

    private synchronized Future<String> startScript(String code, boolean mcp) {
        if (!initialized) initialize();
        if (!initialized) throw new IllegalStateException("Script engine failed to initialize.");
        if (activeRun != null) {
            throw new IllegalStateException("Another script is already running. Abort it first.");
        }
        ScriptRun run = new ScriptRun();
        this.activeRun = run;
        this.lastResult = "";
        this.lastError = "";
        this.startedAtMs = System.currentTimeMillis();
        this.finishedAtMs = 0L;
        this.logBuffer = new StringBuffer();
        TelemetryTracker.get().setProgress("");

        executor.execute(() -> evaluate(run, code, mcp));
        return run.result;
    }

    private void evaluate(ScriptRun run, String code, boolean mcp) {
        synchronized (this) {
            run.worker = Thread.currentThread();
        }
        currentRun.set(run);
        String output = "";
        Throwable error = null;
        try {
            checkCancelled(run);
            Context cx = new InterruptibleContext(run);
            if (mcp) cx.setClassShutter((name, type) -> false);
            ScriptableObject scope = createScope(cx, mcp);
            Object res = cx.evaluateString(scope, code, mcp ? "<mcp>" : "<nb eval>", 1, null);
            checkCancelled(run);
            String result = (res == null || res == Undefined.instance) ? "undefined" : cx.toString(res);
            output = drainLogs() + result;
        } catch (Throwable t) {
            error = (t instanceof WrappedException we) ? we.getWrappedException()
                    : (t instanceof InvocationTargetException ite && ite.getCause() != null) ? ite.getCause()
                    : t;
        } finally {
            currentRun.remove();
            finishRun(run, output, error);
        }
    }

    private void finishRun(ScriptRun run, String result, Throwable failure) {
        String message;
        synchronized (this) {
            run.worker = null;
            boolean cancelled = run.cancelled;
            boolean stopNavigation = cancelled || failure != null;
            // Queue game-thread cleanup before another script can enqueue any actions.
            gameQueue.add(() -> releaseInput(run, stopNavigation));
            message = cancelled ? "Script aborted"
                    : failure == null ? "" : failure.getClass().getSimpleName() + ": " + failure.getMessage();
            this.lastResult = message.isEmpty() ? result : "";
            this.lastError = message;
            this.finishedAtMs = System.currentTimeMillis();
            this.activeRun = null;
        }
        if (!message.isEmpty()) run.result.completeExceptionally(new RuntimeException(message, failure));
        else run.result.complete(result);
        TelemetryTracker.get().onScriptFinished();
    }

    public boolean abort() {
        ScriptRun run;
        ScriptRun navigator;
        synchronized (this) {
            run = activeRun;
            navigator = navigationOwner;
            if (run != null) {
                run.cancelled = true;
                if (run.worker != null) run.worker.interrupt();
            }
        }
        if (run == null && navigator == null) return false;
        runUnownedOnGameThread(() -> {
            if (run != null && activeRun == run) releaseInput(run, true);
            if (navigator != null && (run == null || navigator != run)) stopNavigation(navigator);
        });
        return true;
    }

    static void claimNavigation() {
        INSTANCE.navigationOwner = INSTANCE.currentRun.get();
    }

    static void clearNavigationOwner() {
        INSTANCE.navigationOwner = null;
    }

    private void stopNavigation(ScriptRun run) {
        if (navigationOwner != run) return;
        navigationOwner = null;
        try {
            BaritoneBridge.cancelInternal();
        } catch (RuntimeException e) {
            LOGGER.warn("Could not cancel script navigation", e);
        }
    }

    private void releaseInput(ScriptRun run, boolean stopNavigation) {
        try {
            if (!run.inputReleased) {
                run.inputReleased = true;
                PlayerController.get().stopAll();
            }
        } finally {
            if (stopNavigation) stopNavigation(run);
        }
    }

    public static void runOnGameThread(Runnable task) {
        ScriptRun owner = INSTANCE.currentRun.get();
        runUnownedOnGameThread(() -> {
            if (owner == null || !owner.cancelled) withRun(owner, () -> {
                task.run();
                return null;
            });
        });
    }

    private static void runUnownedOnGameThread(Runnable task) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.isSameThread()) {
            withRun(null, () -> {
                task.run();
                return null;
            });
        } else {
            INSTANCE.gameQueue.add(task);
        }
    }

    public static <T> T submitToGameThread(Supplier<T> supplier) {
        ScriptRun owner = INSTANCE.currentRun.get();
        checkCancelled(owner);
        Minecraft mc = Minecraft.getInstance();
        if (mc.isSameThread()) {
            return supplier.get();
        }
        FutureTask<T> task = new FutureTask<>(() -> withRun(owner, supplier));
        INSTANCE.gameQueue.add(task);
        try {
            return task.get(15, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            task.cancel(false);
            INSTANCE.gameQueue.remove(task);
            Thread.currentThread().interrupt();
            throw new RuntimeException("Script interrupted waiting for game thread", e);
        } catch (TimeoutException e) {
            task.cancel(false);
            boolean removed = INSTANCE.gameQueue.remove(task);
            throw new RuntimeException(removed ? "Timed out before game action ran"
                    : "Timed out waiting for game action; check its result before retrying", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new RuntimeException(cause.getMessage(), cause);
        } finally {
            resetScriptBudget();
        }
    }

    private static <T> T withRun(ScriptRun run, Supplier<T> action) {
        checkCancelled(run);
        ScriptRun previous = INSTANCE.currentRun.get();
        INSTANCE.currentRun.set(run);
        try {
            return action.get();
        } finally {
            if (previous == null) INSTANCE.currentRun.remove();
            else INSTANCE.currentRun.set(previous);
        }
    }

    public static void submitToGameThread(Runnable task) {
        submitToGameThread(() -> {
            task.run();
            return null;
        });
    }

    public void onClientTick() {
        Runnable task;
        int processed = 0;
        while (processed < 128 && (task = gameQueue.poll()) != null) {
            processed++;
            try {
                task.run();
            } catch (Throwable t) {
                LOGGER.error("Error in queued game task", t);
            }
        }
    }

    public void onClientTickEnd() {
        synchronized (tickMonitor) {
            clientTicks++;
            tickMonitor.notifyAll();
        }
    }

    public static void waitTicks(int ticks) {
        if (ticks <= 0) return;
        if (Minecraft.getInstance().isSameThread()) throw new IllegalStateException("Cannot wait on the game thread");
        ScriptEngine engine = INSTANCE;
        ScriptRun run = engine.currentRun.get();
        try {
            synchronized (engine.tickMonitor) {
                long observed = engine.clientTicks;
                long target = observed + ticks;
                long deadline = System.nanoTime() + GAME_TIMEOUT_NANOS;
                while (engine.clientTicks < target) {
                    checkCancelled(run);
                    if (engine.clientTicks != observed) {
                        observed = engine.clientTicks;
                        deadline = System.nanoTime() + GAME_TIMEOUT_NANOS;
                    }
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) throw new IllegalStateException("Timed out waiting for client ticks");
                    TimeUnit.NANOSECONDS.timedWait(engine.tickMonitor, remaining);
                }
                checkCancelled(run);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Script interrupted", e);
        } finally {
            resetScriptBudget();
        }
    }

    public static boolean waitForBreak(BlockPos pos) {
        Minecraft mc = Minecraft.getInstance();
        try {
            for (int i = 0; i < 200; i++) {
                if (submitToGameThread(() -> mc.level != null && mc.level.getBlockState(pos).isAir())) return true;
                waitTicks(1);
            }
            return false;
        } finally {
            runOnGameThread(() -> PlayerController.get().stopBreaking());
        }
    }

    public static void resetScriptBudget() {
        ScriptRun run = INSTANCE.currentRun.get();
        if (run != null) run.jsDeadline = System.nanoTime() + MAX_JS_SLICE_NANOS;
    }

    private static void checkCancelled(ScriptRun run) {
        if (Thread.currentThread().isInterrupted() || (run != null && run.cancelled)) {
            throw new ScriptStopped("Script aborted");
        }
    }

    private static final class ScriptRun {
        final CompletableFuture<String> result = new CompletableFuture<>();
        volatile boolean cancelled;
        Thread worker;
        long jsDeadline;
        boolean inputReleased;
    }

    private static final class InterruptibleContext extends Context {
        private final ScriptRun run;

        InterruptibleContext(ScriptRun run) {
            this.run = run;
            setInstructionObserverThreshold(10_000);
            resetScriptBudget();
        }

        @Override
        protected void observeInstructionCount(int instructionCount) {
            checkCancelled(run);
            if (System.nanoTime() - run.jsDeadline >= 0) {
                throw new ScriptStopped("JavaScript ran for 10 seconds without yielding to the game");
            }
        }
    }

    private static final class ScriptStopped extends Error {
        ScriptStopped(String message) {
            super(message);
        }
    }
}
