package com.neurobridge.script;

import com.mojang.logging.LogUtils;
import com.neurobridge.api.GuiApi;
import com.neurobridge.api.InventoryApi;
import com.neurobridge.api.McRootApi;
import com.neurobridge.api.PlayerApi;
import com.neurobridge.api.WorldApi;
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

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "NeuroBridge-Script");
        t.setDaemon(true);
        return t;
    });
    private final ConcurrentLinkedDeque<Runnable> gameQueue = new ConcurrentLinkedDeque<>();

    private ScriptableObject globalScope;
    private boolean initialized;

    private volatile boolean running;
    private volatile boolean aborted;
    private volatile Future<?> activeFuture;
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
            this.globalScope = cx.initStandardObjects();

            ScriptableObject mcObj = (ScriptableObject) cx.newObject(this.globalScope);
            bindFunctions(cx, mcObj, McRootApi.FUNCTIONS, McRootApi.class);
            ScriptableObject.putProperty(this.globalScope, "mc", mcObj, cx);
            ScriptableObject.putProperty(this.globalScope, "minecraft", mcObj, cx);
            ScriptableObject.putProperty(this.globalScope, "game", mcObj, cx);

            ScriptableObject playerObj = (ScriptableObject) cx.newObject(this.globalScope);
            bindFunctions(cx, playerObj, PlayerApi.FUNCTIONS, PlayerApi.class);
            ScriptableObject.putProperty(mcObj, "player", playerObj, cx);

            ScriptableObject worldObj = (ScriptableObject) cx.newObject(this.globalScope);
            bindFunctions(cx, worldObj, WorldApi.FUNCTIONS, WorldApi.class);
            ScriptableObject.putProperty(mcObj, "world", worldObj, cx);

            ScriptableObject invObj = (ScriptableObject) cx.newObject(this.globalScope);
            bindFunctions(cx, invObj, InventoryApi.FUNCTIONS, InventoryApi.class);
            ScriptableObject.putProperty(mcObj, "inv", invObj, cx);

            ScriptableObject guiObj = (ScriptableObject) cx.newObject(this.globalScope);
            bindFunctions(cx, guiObj, GuiApi.FUNCTIONS, GuiApi.class);
            ScriptableObject.putProperty(mcObj, "gui", guiObj, cx);

            ScriptableObject brObj = (ScriptableObject) cx.newObject(this.globalScope);
            bindFunctions(cx, brObj, BaritoneBridge.FUNCTIONS, BaritoneBridge.class);
            brObj.put(cx, "goto", brObj, new FunctionObject("goto",
                    BaritoneBridge.class.getMethod("goto_", Context.class, Scriptable.class, Object[].class, Function.class),
                    brObj, cx));
            ScriptableObject.putProperty(this.globalScope, "br", brObj, cx);
            ScriptableObject.putProperty(this.globalScope, "baritone", brObj, cx);

            this.initialized = true;
            LOGGER.info("NeuroBridge ScriptEngine initialized.");
        } catch (Exception e) {
            LOGGER.error("Failed to initialize ScriptEngine", e);
        }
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
        return running;
    }

    public boolean isAborted() {
        return aborted || Thread.currentThread().isInterrupted();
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
    public synchronized Future<String> startScript(String code) {
        if (!initialized) initialize();
        if (running) {
            throw new IllegalStateException("Another script is already running. Abort it first.");
        }
        this.aborted = false;
        this.running = true;
        this.lastResult = "";
        this.lastError = "";
        this.startedAtMs = System.currentTimeMillis();
        this.finishedAtMs = 0L;
        this.logBuffer = new StringBuilder();

        Future<String> future = executor.submit(() -> {
            Context cx = Context.enter();
            try {
                Scriptable execScope = cx.newObject(globalScope);
                execScope.setPrototype(globalScope);
                execScope.setParentScope(null);

                Object res = cx.evaluateString(execScope, code, "<mcp>", 1, null);
                String str = (res == null || res == Undefined.instance) ? "undefined" : cx.toString(res);
                String logs = drainLogs();
                String out = logs.isEmpty() ? str : (logs + str);
                this.lastResult = out;
                return out;
            } catch (Throwable t) {
                Throwable root = (t instanceof WrappedException we) ? we.getWrappedException()
                        : (t instanceof InvocationTargetException ite && ite.getCause() != null) ? ite.getCause()
                        : t;
                String msg = root.getClass().getSimpleName() + ": " + root.getMessage();
                this.lastError = msg;
                throw new RuntimeException(msg, root);
            } finally {
                runOnGameThread(() -> PlayerController.get().stopAll());
                this.running = false;
                this.finishedAtMs = System.currentTimeMillis();
            }
        });
        this.activeFuture = future;
        return future;
    }

    public synchronized boolean abort() {
        if (!running) return false;
        this.aborted = true;
        Future<?> fut = this.activeFuture;
        if (fut != null) {
            fut.cancel(true);
        }
        runOnGameThread(() -> PlayerController.get().stopAll());
        return true;
    }

    public static void runOnGameThread(Runnable task) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.isSameThread()) {
            task.run();
        } else {
            INSTANCE.gameQueue.add(task);
        }
    }

    public static <T> T submitToGameThread(Supplier<T> supplier) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.isSameThread()) {
            return supplier.get();
        }
        FutureTask<T> task = new FutureTask<>(supplier::get);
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

    public static void waitTicks(int ticks) {
        if (ticks <= 0) return;
        for (int i = 0; i < ticks; i++) {
            if (INSTANCE.isAborted()) {
                throw new RuntimeException("Script aborted");
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Script interrupted", e);
            }
        }
    }

    public static boolean waitForBreak(BlockPos pos) {
        Minecraft mc = Minecraft.getInstance();
        for (int i = 0; i < 200; i++) {
            if (INSTANCE.isAborted()) {
                runOnGameThread(() -> PlayerController.get().stopBreaking());
                throw new RuntimeException("Script aborted");
            }
            boolean done = submitToGameThread(() ->
                    mc.level == null || mc.level.getBlockState(pos).isAir());
            if (done) {
                runOnGameThread(() -> PlayerController.get().stopBreaking());
                return true;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                runOnGameThread(() -> PlayerController.get().stopBreaking());
                throw new RuntimeException("Script interrupted", e);
            }
        }
        runOnGameThread(() -> PlayerController.get().stopBreaking());
        return false;
    }
}
