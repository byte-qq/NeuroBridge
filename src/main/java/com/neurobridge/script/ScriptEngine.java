package com.neurobridge.script;

import com.mojang.logging.LogUtils;
import com.neurobridge.ai.AiClient;
import com.neurobridge.api.AiApi;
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
    private static final int MAX_PLAN_RETRIES = 2;

    public record PlanFailure(String previousCode, String error) {}

    @FunctionalInterface
    public interface ScriptPlanner {
        String generate(PlanFailure failure);
    }

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "NeuroBridge-Script");
        t.setDaemon(true);
        return t;
    });
    private final ConcurrentLinkedDeque<Runnable> gameQueue = new ConcurrentLinkedDeque<>();
    private final ThreadLocal<ScriptRun> currentRun = new ThreadLocal<>();
    private final Object tickMonitor = new Object();
    private long clientTicks;

    private ScriptableObject globalScope;
    private boolean initialized;

    private volatile ScriptRun activeRun;
    private volatile ScriptRun navigationOwner;
    private volatile String lastResult = "";
    private volatile String lastError = "";
    private volatile long startedAtMs;
    private volatile long finishedAtMs;
    private volatile StringBuilder logBuffer = new StringBuilder();

    private ScriptEngine() {}

    public static ScriptEngine get() {
        return INSTANCE;
    }

    public synchronized void initialize() {
        if (this.initialized) return;
        Context cx = Context.enter();
        try {
            this.globalScope = createScope(cx, false);
            this.initialized = true;
            LOGGER.info("NeuroBridge ScriptEngine initialized.");
        } catch (Exception e) {
            LOGGER.error("Failed to initialize ScriptEngine", e);
        }
    }

    private static ScriptableObject createScope(Context cx, boolean generated) throws NoSuchMethodException {
        ScriptableObject scope = generated ? cx.initSafeStandardObjects() : cx.initStandardObjects();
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

        ScriptableObject aiObj = (ScriptableObject) cx.newObject(scope);
        bindFunctions(cx, aiObj, AiApi.FUNCTIONS, AiApi.class);
        ScriptableObject.putProperty(mcObj, "ai", aiObj, cx);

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
        StringBuilder buf = this.logBuffer;
        if (buf != null && buf.length() < 32768) {
            buf.append(line).append('\n');
        }
        LOGGER.info("[Script] {}", line);
    }

    public String drainLogs() {
        StringBuilder buf = this.logBuffer;
        return buf != null ? buf.toString() : "";
    }

    /**
     * Evaluate JS code synchronously and return its string result (prefixed by logs if any).
     */
    public String evalSync(String code) throws Exception {
        Future<String> fut = startScript(code);
        return fut.get();
    }

    /**
     * Start JS execution asynchronously.
     */
    public Future<String> startScript(String code) {
        return startRun(failure -> code, false);
    }

    /** Reserves the script slot while generating a script, so abort covers both phases. */
    public CompletableFuture<String> startPlannedScript(ScriptPlanner plan) {
        return startRun(plan, true);
    }

    private synchronized CompletableFuture<String> startRun(ScriptPlanner source, boolean generated) {
        if (!initialized) initialize();
        if (!initialized) throw new IllegalStateException("Script engine failed to initialize.");
        if (activeRun != null) {
            throw new IllegalStateException("Another script is already running. Abort it first.");
        }
        ScriptRun run = new ScriptRun(generated);
        this.activeRun = run;
        this.lastResult = "";
        this.lastError = "";
        this.startedAtMs = System.currentTimeMillis();
        this.finishedAtMs = 0L;
        this.logBuffer = new StringBuilder();
        TelemetryTracker.get().setProgress("");

        executor.execute(() -> evaluate(run, source));
        return run.result;
    }

    private void evaluate(ScriptRun run, ScriptPlanner source) {
        synchronized (this) {
            run.worker = Thread.currentThread();
        }
        currentRun.set(run);
        String output = "";
        Throwable error = null;
        try {
            checkCancelled(run);
            String result = run.generated ? evaluatePlan(run, source) : evaluateJs(run, source.generate(null));
            output = drainLogs() + result;
        } catch (Throwable t) {
            error = unwrapScriptFailure(t);
        } finally {
            currentRun.remove();
            synchronized (this) {
                run.worker = null;
            }
            String result = output;
            Throwable failure = error;
            gameQueue.add(() -> finishRun(run, result, failure));
        }
    }

    private String evaluatePlan(ScriptRun run, ScriptPlanner planner) throws NoSuchMethodException {
        PlanFailure feedback = null;
        for (int retries = 0; ; retries++) {
            checkCancelled(run);
            String code = planner.generate(feedback);
            run.navigationFailure = null;
            String error;
            try {
                String result = evaluateJs(run, code);
                if (run.navigationFailure == null) return result;
                error = run.navigationFailure;
            } catch (RuntimeException | ScriptStopped failure) {
                checkCancelled(run);
                error = failure.getClass().getSimpleName() + ": " + failure.getMessage();
                if (run.navigationFailure != null) error += "\n" + run.navigationFailure;
            }
            error = AiClient.redactCredentials(error);
            if (retries >= MAX_PLAN_RETRIES || run.aiCalls >= NeuroConfig.get().aiMaxCallsPerScript) {
                throw new IllegalStateException(error);
            }
            feedback = new PlanFailure(AiClient.redactCredentials(code), error);
            submitToGameThread(() -> {
                releaseInput(run, true);
                run.inputReleased = false;
            });
        }
    }

    private String evaluateJs(ScriptRun run, String code) throws NoSuchMethodException {
        checkCancelled(run);
        Context cx = new InterruptibleContext(run);
        if (run.generated) cx.setClassShutter((name, type) -> false);
        ScriptableObject scope = run.generated ? createScope(cx, true) : globalScope;
        Scriptable execScope = cx.newObject(scope);
        execScope.setPrototype(scope);
        execScope.setParentScope(null);
        Object res = cx.evaluateString(execScope, code, run.generated ? "<ai>" : "<mcp>", 1, null);
        checkCancelled(run);
        return (res == null || res == Undefined.instance) ? "undefined" : cx.toString(res);
    }

    private static Throwable unwrapScriptFailure(Throwable failure) {
        if (failure instanceof WrappedException wrapped) return wrapped.getWrappedException();
        if (failure instanceof InvocationTargetException invocation && invocation.getCause() != null) {
            return invocation.getCause();
        }
        return failure;
    }

    private void finishRun(ScriptRun run, String result, Throwable failure) {
        boolean cancelled;
        String message;
        synchronized (this) {
            cancelled = run.cancelled;
            try {
                releaseInput(run, cancelled || failure != null);
            } catch (Exception cleanupError) {
                LOGGER.warn("Could not release script input", cleanupError);
                if (failure == null) failure = cleanupError;
            }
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

    static void recordNavigationFailure(String reason, String detail) {
        ScriptRun run = INSTANCE.currentRun.get();
        if (run != null && run.generated && run.navigationFailure == null) {
            run.navigationFailure = "br.waitUntil failed (" + reason + "): " + detail;
        }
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

    public static void consumeAiCall(int limit) {
        ScriptRun run = INSTANCE.currentRun.get();
        if (run == null) return;
        checkCancelled(run);
        if (run.aiCalls >= limit) throw new IllegalStateException("AI call limit reached for this script.");
        run.aiCalls++;
    }

    private static void checkCancelled(ScriptRun run) {
        if (Thread.currentThread().isInterrupted() || (run != null && run.cancelled)) {
            throw new ScriptStopped("Script aborted");
        }
    }

    private static final class ScriptRun {
        final CompletableFuture<String> result = new CompletableFuture<>();
        final boolean generated;
        volatile boolean cancelled;
        Thread worker;
        long jsDeadline;
        int aiCalls;
        boolean inputReleased;
        String navigationFailure;

        ScriptRun(boolean generated) {
            this.generated = generated;
        }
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
