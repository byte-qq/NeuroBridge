package com.neurobridge.script;

import com.mojang.logging.LogUtils;
import com.google.gson.JsonObject;
import com.neurobridge.config.NeuroConfig;
import com.neurobridge.control.PlayerController;
import com.neurobridge.mcp.StorageObserver;
import com.neurobridge.mcp.FlowGuard;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.tags.BlockTags;
import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.AbstractContainerMenu;
import org.slf4j.Logger;

import java.util.concurrent.*;
import java.util.function.Supplier;

/**
 * Script scheduling, tick-synchronized game-thread marshalling and clean abort support.
 */
public final class ScriptEngine {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final ScriptEngine INSTANCE = new ScriptEngine();
    private static final long MAX_JS_SLICE_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final long GAME_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(15);
    private static final long STALE_WORKER_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final long ABORT_GRACE_NANOS = TimeUnit.SECONDS.toNanos(2);

    private final ConcurrentLinkedDeque<Runnable> gameQueue = new ConcurrentLinkedDeque<>();
    private final ThreadLocal<ScriptRun> currentRun = new ThreadLocal<>();
    private final Object tickMonitor = new Object();
    private long clientTicks;

    private boolean initialized;

    private volatile ScriptRun activeRun;
    private volatile ScriptRun navigationOwner;
    private ScriptRun menuOwner;
    private MenuLease retainedMenu;
    private Thread retainedCaller;
    private ScriptRun inputOwner;
    private volatile String cleanupRequired;

    public String cleanupRequired() { return cleanupRequired; }

    /** Called in the same game task as the use packet, before its response can arrive. */
    public static boolean expectMenu(BlockPos target, boolean table) {
        ScriptRun run = INSTANCE.currentRun.get();
        if (run == null) throw new IllegalStateException("Managed menu requires a script owner");
        checkCancelled(run);
        if (INSTANCE.menuOwner != null || StorageObserver.busy()) return false;
        INSTANCE.menuOwner = run;
        run.retained = false;
        run.menu = new MenuLease(Minecraft.getInstance(), target, table);
        INSTANCE.cleanupRequired = null;
        return true;
    }

    public static Object menuUse(BlockPos at) {
        ScriptRun run = INSTANCE.currentRun.get();
        return run != null && run == INSTANCE.menuOwner && run.menu != null && run.menu.claim(at)
                ? run.menu : null;
    }

    public static void chestBlocked(Object owner) {
        ScriptRun run = INSTANCE.menuOwner;
        if (run != null && run.menu == owner) run.menu.chestBlocked();
    }

    public static boolean menuSynced(Object owner, AbstractContainerMenu opened) {
        ScriptRun run = INSTANCE.menuOwner;
        if (run == null || run.menu != owner || run.cancelled) return false;
        var mc = Minecraft.getInstance();
        run.menu.synced(mc, opened);
        return run.menu.owns(mc, opened);
    }

    public static String awaitMenu(Supplier<String> interruption) {
        return MenuWait.await(StorageObserver.OPEN_TICKS, () -> submitToGameThread(() -> {
            ScriptRun run = INSTANCE.currentRun.get();
            String reason = interruption.get();
            if (reason != null) return reason;
            if (run == null || run != INSTANCE.menuOwner || run.menu == null) return "menu_changed";
            return run.menu.poll(Minecraft.getInstance());
        }), () -> waitTicks(1));
    }

    public static void stopOwnedNavigation() {
        ScriptRun run = INSTANCE.currentRun.get();
        if (run != null) runUnownedOnGameThread(() -> INSTANCE.stopNavigation(run));
    }

    public static boolean ownsMenu(AbstractContainerMenu expected) {
        ScriptRun run = INSTANCE.currentRun.get();
        return run != null && run == INSTANCE.menuOwner && run.menu != null
                && run.menu.owns(Minecraft.getInstance(), expected);
    }

    /** Transfer a verified menu to a multi-action procedure after a successful open. */
    public static Runnable retainMenu(AbstractContainerMenu expected) {
        ScriptRun run = INSTANCE.currentRun.get();
        if (!ownsMenu(expected)) throw new com.neurobridge.api.ApiFailure("menu_changed", "Check menu owner");
        run.retained = true;
        MenuLease lease = run.menu;
        INSTANCE.retainedMenu = lease;
        INSTANCE.retainedCaller = run.caller;
        return () -> runUnownedOnGameThread(() -> {
            if (INSTANCE.retainedMenu != lease) return;
            INSTANCE.retainedMenu = null;
            INSTANCE.retainedCaller = null;
            var mc = Minecraft.getInstance();
            if (INSTANCE.menuOwner != null || mc.screen == null) return;
            INSTANCE.cleanupRequired = lease.owns(mc, expected) ? lease.close(mc) : "menu_changed";
            StorageObserver.abandon(lease);
        });
    }

    /** Stop multi-click transfers on death, changed screen or manual input. */
    public static boolean allowsMenuClick(AbstractContainerMenu menu) {
        ScriptRun run = INSTANCE.currentRun.get();
        if (run == null) return true;
        if (run.cancelled || run.clickGuard != null && run.clickGuard.get() != null) return false;
        if (run.menu != null) return ownsMenu(menu);
        return INSTANCE.retainedMenu == null || INSTANCE.retainedCaller == run.caller
                && INSTANCE.retainedMenu.owns(Minecraft.getInstance(), menu);
    }

    /** Keep per-operation permissions across split-stack clicks and recipe-book packets. */
    public static <T> T guardClicks(Supplier<String> guard, Supplier<T> work) {
        ScriptRun run = INSTANCE.currentRun.get();
        if (run == null || run.clickGuard != null) throw new IllegalStateException("Expected one managed operation");
        run.clickGuard = guard;
        try {
            return work.get();
        } finally {
            run.clickGuard = null;
        }
    }

    public static boolean managedClicks() {
        ScriptRun run = INSTANCE.currentRun.get();
        return run != null && (run.clickGuard != null || run.menu != null || INSTANCE.retainedMenu != null);
    }

    public static boolean closeOwnedMenu(AbstractContainerMenu expected) {
        if (INSTANCE.isAborted()) return false; // abort already queued releaseInput independently
        return submitToGameThread(() -> {
            ScriptRun run = INSTANCE.currentRun.get();
            if (run == null || run != INSTANCE.menuOwner || run.menu == null) return false;
            return INSTANCE.releaseMenu(run, expected);
        });
    }

    private boolean releaseMenu(ScriptRun run, AbstractContainerMenu expected) {
        if (run != menuOwner || run.menu == null) return false;
        try {
            var mc = Minecraft.getInstance();
            cleanupRequired = expected != null && !run.menu.owns(mc, expected)
                    ? "menu_changed" : run.menu.close(mc);
            return cleanupRequired == null;
        } catch (RuntimeException failure) {
            cleanupRequired = "menu_cleanup_failed";
            LOGGER.warn("Could not release owned menu", failure);
            return false;
        } finally {
            if (retainedMenu == run.menu) {
                retainedMenu = null;
                retainedCaller = null;
            }
            StorageObserver.abandon(run.menu);
            run.menu = null;
            menuOwner = null;
        }
    }
    private volatile String lastResult = "";
    private volatile String lastError = "";
    private volatile ScriptTarget lastTarget;
    public ScriptTarget lastTarget() { return lastTarget; }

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
            ScriptBackend.DEFAULT.warmUpAsync().whenComplete((ms, error) -> {
                if (error == null) LOGGER.info("NB-WARMUP GraalJS ready in {} ms", ms);
                else LOGGER.warn("GraalJS warmup failed", error);
            });
            this.initialized = true;
            LOGGER.info("NeuroBridge ScriptEngine initialized.");
        } catch (Exception e) {
            LOGGER.error("Failed to initialize ScriptEngine", e);
        }
    }

    public boolean isRunning() {
        return activeRun != null;
    }

    public boolean isAborted() {
        ScriptRun run = currentRun.get();
        recordWorkerActivity(run);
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
        checkCancelled(currentRun.get());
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
        return evalMcpSync(code, ScriptTarget.selected());
    }

    public String evalMcpSync(String code, ScriptTarget target) throws Exception {
        return await(startRun(code, true, null, target.requireBackend()));
    }

    /** Trusted actions still use the same owner, cancellation, timeout, input release and telemetry as scripts. */
    public JsonObject action(String name, Supplier<JsonObject> work) throws Exception {
        return action(name,work,Math.max(1,NeuroConfig.get().mcpEvalTimeoutSeconds));
    }

    /** Flow supplies its remaining deadline for long Java operations. JS keeps the configured eval limit. */
    public JsonObject action(String name, Supplier<JsonObject> work, int seconds) throws Exception {
        if (seconds<1) throw new IllegalArgumentException("Expected a positive deadline");
        var action = new ActionSession(work);
        await(schedule(name, true, null, ScriptTarget.JAVA, false, run -> action),seconds);
        return action.result;
    }

    /** Read-only Java actions opting into script RunSession checks without portal arming or replacement rights. */
    public JsonObject actionWithSessionCheck(String name, Supplier<JsonObject> work) throws Exception {
        var action = new ActionSession(work);
        await(schedule(name, true, null, ScriptTarget.JAVA, true, run -> action),
                Math.max(1, NeuroConfig.get().mcpEvalTimeoutSeconds));
        return action.result;
    }

    public Started startAction(String name, Supplier<JsonObject> work) {
        var run = schedule(name, true, null, ScriptTarget.JAVA, false, ignored -> new ActionSession(work));
        return new Started(run.startedAtMs, run.result);
    }

    private static final class ActionSession implements ScriptBackend.Session {
        private final Supplier<JsonObject> work;
        private JsonObject result;
        ActionSession(Supplier<JsonObject> work) { this.work = work; }
        @Override public String evaluate(String ignored) {
            result = work.get();
            return result.toString();
        }
        // abort() interrupts the worker and rejects further game queue submissions.
        @Override public void cancel() {}
        @Override public void close() {}
    }

    private String await(ScriptRun run) throws Exception {
        return await(run,Math.max(1,NeuroConfig.get().mcpEvalTimeoutSeconds));
    }

    private String await(ScriptRun run,int timeout) throws Exception {
        try {
            return run.result.get(timeout, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            abort(run);
            try {
                run.result.get(ABORT_GRACE_NANOS, TimeUnit.NANOSECONDS);
            } catch (ExecutionException finished) {
                // The worker exited after cancellation.
            } catch (TimeoutException stillRunning) {
                discardRun(run, "still running after the MCP eval cancellation grace period");
            } catch (InterruptedException interrupted) {
                discardRun(run, "interrupted while waiting for the worker to exit");
                Thread.currentThread().interrupt();
                throw interrupted;
            }
            throw new TimeoutException("Script timed out after " + timeout + " seconds and was aborted.");
        } catch (InterruptedException e) {
            abort(run);
            Thread.currentThread().interrupt();
            throw e;
        }
    }

    /**
     * Start JS execution asynchronously.
     */
    public Future<String> startScript(String code) {
        return startRun(code, false).result;
    }

    public Future<String> startMcpScript(String code) {
        return startRun(code, true).result;
    }

    public record Started(long startedAtMs, Future<String> result) {}

    public Started startCheckedMcpScript(String code, java.util.function.Consumer<String> validate) {
        ScriptRun run = startRun(code, true, validate);
        return new Started(run.startedAtMs, run.result);
    }

    private ScriptRun startRun(String code, boolean mcp) {
        return startRun(code, mcp, null);
    }

    private ScriptRun startRun(String code, boolean mcp, java.util.function.Consumer<String> validate) {
        return startRun(code, mcp, validate, mcp ? ScriptTarget.selected().requireBackend() : ScriptBackend.DEFAULT);
    }

    Started startRestricted(String code, ScriptBackend backend) {
        ScriptRun run = startRun(code, true, null, backend);
        return new Started(run.startedAtMs, run.result);
    }

    private ScriptRun startRun(String code, boolean mcp, java.util.function.Consumer<String> validate,
                                            ScriptBackend backend) {
        ScriptTarget target = ScriptTarget.GRAAL;
        return schedule(code, mcp, validate, target, true, run -> backend.session(mcp, () -> {
            checkCancelled(run);
            if (System.nanoTime() - run.jsDeadline >= 0)
                throw new ScriptStopped("JavaScript ran for 10 seconds without yielding to the game");
        }));
    }

    private synchronized ScriptRun schedule(String code, boolean mcp, java.util.function.Consumer<String> validate,
                                             ScriptTarget target, boolean checkSession,
                                             java.util.function.Function<ScriptRun, ScriptBackend.Session> session) {
        if (!initialized) initialize();
        if (!initialized) throw new IllegalStateException("Script engine failed to initialize.");
        if (com.neurobridge.control.AirRescue.active())
            throw new com.neurobridge.api.ApiFailure("low_air", "Waiting for breathing to recover");
        ScriptRun previous = activeRun;
        if (previous != null) {
            long now = System.nanoTime();
            if (!previous.worker.isAlive()) {
                discardRun(previous, "worker is no longer alive");
            } else if (previous.cancelled && now - previous.cancelledAt >= ABORT_GRACE_NANOS) {
                discardRun(previous, "worker did not exit after cancellation");
            } else if (now - previous.lastActivity >= STALE_WORKER_NANOS) {
                discardRun(previous, "worker has made no progress for 30 seconds");
            } else {
                throw new BusyException(previous);
            }
        }
        ScriptRun run = new ScriptRun();
        run.sessionPolicy = RunSessionPolicy.forTarget(target, checkSession);
        run.session = session.apply(run);
        run.code = code;
        run.mcp = mcp;
        run.startedAtMs = Math.max(System.currentTimeMillis(), startedAtMs + 1);
        // A stuck worker must not occupy the next run's execution thread.
        run.worker = new Thread(() -> evaluate(run, code, validate), "NeuroBridge-Script");
        // MCP pool threads can inherit AppClassLoader. Forge needs the mod loader for Graal services.
        run.worker.setContextClassLoader(ScriptEngine.class.getClassLoader());
        run.worker.setDaemon(true);
        this.activeRun = run;
        this.lastResult = "";
        this.lastError = "";
        this.lastTarget = target;
        this.startedAtMs = run.startedAtMs;
        this.finishedAtMs = 0L;
        this.logBuffer = new StringBuffer();
        TelemetryTracker.get().setProgress("");

        try {
            run.worker.start();
        } catch (RuntimeException | Error failure) {
            run.session.close();
            finishRun(run, "", failure);
            throw failure;
        }
        return run;
    }

    private void evaluate(ScriptRun run, String code, java.util.function.Consumer<String> validate) {
        currentRun.set(run);
        String output = "";
        Throwable error = null;
        try (var session = run.session) {
            checkCancelled(run);
            resetScriptBudget();
            String result = session.evaluate(code);
            checkCancelled(run);
            output = drainLogs() + result;
            if (validate != null) validate.accept(output);
        } catch (Throwable t) {
            error = t;
        } finally {
            currentRun.remove();
            finishRun(run, output, error);
        }
    }

    private synchronized void finishRun(ScriptRun run, String result, Throwable failure) {
        if (activeRun != run) return;
        // Queue game-thread cleanup before the next run can enqueue any actions.
        if (!run.cancelled) gameQueue.add(() -> releaseInput(run, failure != null));
        String message = run.cancelled ? run.cancelMessage
                : failure == null ? "" : failure.getClass().getSimpleName() + ": " + failure.getMessage();
        this.lastResult = message.isEmpty() ? result : "";
        this.lastError = message;
        this.finishedAtMs = System.currentTimeMillis();
        this.activeRun = null;
        if (!message.isEmpty()) run.result.completeExceptionally(new RuntimeException(message, failure));
        else run.result.complete(result);
        TelemetryTracker.get().onScriptFinished();
    }

    private synchronized void discardRun(ScriptRun run, String reason) {
        if (activeRun != run) return;
        LOGGER.warn("Discarding active script run: {}", reason);
        abort(run);
        finishRun(run, "", null);
    }

    private synchronized void abort(ScriptRun run) {
        // A timed-out request only owns its own run, even if another run started meanwhile.
        if (activeRun != run || run.cancelled) return;
        run.cancelledAt = System.nanoTime();
        run.cancelled = true;
        // Queue owned cleanup before waking Java waits or initiating asynchronous JS teardown.
        gameQueue.add(() -> releaseInput(run, true));
        run.worker.interrupt();
        run.session.cancel();
    }

    public synchronized void abortOwnedBy(Thread caller, String reason) {
        if (activeRun != null && !activeRun.cancelled && activeRun.caller == caller) {
            activeRun.cancelMessage = "Script aborted: " + reason;
            abort(activeRun);
        }
    }

    public synchronized boolean abortPinned(long started) {
        ScriptRun run = activeRun;
        if (run == null || run.startedAtMs != started) return false;
        abort(run);
        return true;
    }

    static void guardMine(MiningGuard guard) {
        ScriptRun run = INSTANCE.currentRun.get();
        if (run != null) run.mine = guard;
    }

    /** Scope the floor to this action, including subsequent pickup navigation. */
    public static void limitDescent(int floor) {
        var run = INSTANCE.currentRun.get();
        if (run == null) throw new IllegalStateException("No active script");
        run.navigationFloor = floor;
    }

    private synchronized void checkMine() {
        ScriptRun run = activeRun;
        if (run == null || run.cancelled || navigationOwner != run) return;
        String reason;
        try {
            var player = Minecraft.getInstance().player;
            if (player != null && player.getBlockY() < run.navigationFloor) reason = "below_mining_limit";
            else reason = run.mine == null ? null : run.mine.check();
        } catch (RuntimeException error) {
            LOGGER.warn("Mine guard failed", error);
            reason = "mine_guard_failed";
        }
        if (reason != null) {
            run.cancelMessage = "Script aborted: " + reason;
            abort(run);
        }
    }

    public synchronized void abortForAir() {
        if (activeRun != null && !activeRun.cancelled) activeRun.cancelMessage = "Script aborted: low_air";
        abort();
    }

    public synchronized boolean abort() {
        ScriptRun run = activeRun;
        ScriptRun navigator = navigationOwner;
        if (run != null) abort(run);
        if (navigator != null && navigator != run) gameQueue.add(() -> stopNavigation(navigator));
        return run != null || navigator != null;
    }

    static void claimNavigation() {
        ScriptRun owner = INSTANCE.currentRun.get();
        if (owner != null) owner.mine = null;
        INSTANCE.navigationOwner = owner;
    }

    public static boolean ownsNavigation() {
        ScriptRun run = INSTANCE.currentRun.get();
        return run != null && INSTANCE.navigationOwner == run;
    }

    static BaritoneBridge.TravelScope walkScope(Object settings) {
        ScriptRun run = INSTANCE.currentRun.get();
        if (run == null) return null;
        if (run.walkScope == null) run.walkScope = new BaritoneBridge.TravelScope(settings, null);
        return run.walkScope;
    }

    static Object currentRunOwner() {
        return INSTANCE.currentRun.get();
    }

    static boolean matchesRunOwner(Object owner) {
        ScriptRun run = INSTANCE.currentRun.get();
        return owner != null && run == owner;
    }

    static Runnable ownedNavigationCleanup() {
        ScriptRun owner = INSTANCE.currentRun.get();
        if (owner == null) throw new IllegalStateException("No script owner");
        return () -> INSTANCE.stopNavigation(owner);
    }

    static void clearNavigationOwner() {
        INSTANCE.navigationOwner = null;
    }

    static boolean clearNavigationOwnerIf(Object expectedOwner) {
        if (expectedOwner == null || INSTANCE.navigationOwner != expectedOwner) return false;
        INSTANCE.navigationOwner = null;
        return true;
    }

    private void stopNavigation(ScriptRun run) {
        if (navigationOwner != run) return;
        try {
            BaritoneBridge.cancelIfNativeOwned(run);
        } catch (RuntimeException e) {
            LOGGER.warn("Could not cancel script navigation", e);
        } finally {
            if (navigationOwner == run) navigationOwner = null;
        }
    }

    private void releaseInput(ScriptRun run, boolean stopNavigation) {
        try {
            if (inputOwner == run) {
                inputOwner = null;
                var mc = Minecraft.getInstance();
                PlayerController.get().stopAll(mc.player == run.inputPlayer && mc.level == run.inputLevel);
            }
        } finally {
            try {
                if (stopNavigation || run.mine != null) stopNavigation(run);
            } finally {
                if (run.walkScope != null) BaritoneBridge.closeWalkScope(run.walkScope);
            }
            // Successful collect.open and flow.visit deliberately hand the menu to their caller.
            if (run == menuOwner) {
                if (stopNavigation || !run.retained)
                    releaseMenu(run, null);
                else {
                    run.menu = null;
                    menuOwner = null;
                }
            }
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

    static void runUnownedOnGameThread(Runnable task) {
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
        if (run != null && RunSessionPolicy.checksSession(run.sessionPolicy) && !INSTANCE.checkSession(run)) {
            throw new ScriptStopped("Script session changed");
        }
        ScriptRun previous = INSTANCE.currentRun.get();
        INSTANCE.currentRun.set(run);
        if (run != null && INSTANCE.inputOwner != run) {
            var mc = Minecraft.getInstance();
            INSTANCE.inputOwner = run;
            run.inputPlayer = mc.player;
            run.inputLevel = mc.level;
        }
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

    /** Raw JS can outlive a Player instance even when no Flow is registered. */
    private boolean checkSession(ScriptRun run) {
        var mc = Minecraft.getInstance();
        if (run.world == null) run.world = new RunSession(mc.level, mc.player, mc.getConnection());
        String problem = RunSessionPolicy.check(run.sessionPolicy, run.world, mc.level, mc.player, mc.getConnection(),
                mc.player != null && mc.player.isAlive());
        if (problem == null) return true;
        stopChanged(run, problem);
        return false;
    }

    private synchronized void stopChanged(ScriptRun run, String problem) {
        if (run == activeRun && !run.cancelled) {
            run.cancelMessage = "Script aborted: " + problem;
            abort(run);
        }
    }

    /** Only the blocking movement call can arm a transition. No old coordinate work spans it. */
    public static boolean armPortal(String destination, int ticks) {
        var run = INSTANCE.currentRun.get();
        var mc = Minecraft.getInstance();
        return run != null && RunSessionPolicy.allowsPortal(run.sessionPolicy) && run.world != null && run.menu == null && run.mine == null
                && INSTANCE.navigationOwner == null && mc.screen == null && mc.player != null
                && mc.player.containerMenu == mc.player.inventoryMenu
                && run.world.arm(mc.level.dimension().location().toString(), destination,
                INSTANCE.getClientTicks() + ticks, FlowGuard.owns(run.caller));
    }

    public static void disarmPortal() {
        var run = INSTANCE.currentRun.get();
        if (run != null && run.world != null) run.world.disarm();
    }

    public void beforeRespawn(ClientboundRespawnPacket packet) {
        var run = activeRun;
        if (run == null || run.world == null || !run.world.armed()) return;
        var mc = Minecraft.getInstance();
        boolean live = mc.player != null && mc.level != null
                && run.world.problem(mc.level, mc.player, mc.getConnection(), mc.player.isAlive()) == null;
        run.world.packet(packet.getDimension().location().toString(), getClientTicks(), live,
                packet.shouldKeep(ClientboundRespawnPacket.KEEP_ATTRIBUTES),
                packet.shouldKeep(ClientboundRespawnPacket.KEEP_ENTITY_DATA),
                live && mc.level.getBlockStates(mc.player.getBoundingBox().inflate(0.25))
                        .anyMatch(state -> state.is(BlockTags.PORTALS)));
    }

    public void forgetRetainedMenu() {
        retainedMenu = null;
        retainedCaller = null;
    }

    public void playerChanged(LocalPlayer oldPlayer, LocalPlayer newPlayer) {
        forgetRetainedMenu();
        var run = activeRun;
        var navigator = navigationOwner;
        if (navigator != null) stopNavigation(navigator);
        if (run == null || run.cancelled || !RunSessionPolicy.checksSession(run.sessionPolicy)) return;
        var mc = Minecraft.getInstance();
        if (run.world == null || mc.player != newPlayer || mc.level != newPlayer.level()
                || !RunSessionPolicy.allowsReplacement(run.sessionPolicy, run.world, oldPlayer, mc.level, newPlayer,
                mc.getConnection(), mc.level.dimension().location().toString(),
                oldPlayer.getUUID().equals(newPlayer.getUUID()), newPlayer.isAlive(), FlowGuard.owns(run.caller))) {
            stopChanged(run, "world_changed");
            return;
        }
        run.inputPlayer = newPlayer;
        run.inputLevel = mc.level;
        run.navigationFloor = Integer.MIN_VALUE;
    }

    public void onClientTick() {
        var run = activeRun;
        if (run != null && RunSessionPolicy.checksSession(run.sessionPolicy) && !run.cancelled) checkSession(run);
        checkMine();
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

    /** Monotonic client tick counter, exposed so health can prove when a sample was taken. */
    public long getClientTicks() {
        synchronized (tickMonitor) {
            return clientTicks;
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
        recordWorkerActivity(run);
    }

    private static void recordWorkerActivity(ScriptRun run) {
        if (run != null && Thread.currentThread() == run.worker) {
            run.lastActivity = System.nanoTime();
        }
    }

    private static final class ScriptRun {
        BaritoneBridge.TravelScope walkScope;
        ScriptBackend.Session session;
        final Thread caller = Thread.currentThread();
        final CompletableFuture<String> result = new CompletableFuture<>();
        String code = "";
        boolean mcp;
        RunSessionPolicy.Mode sessionPolicy = RunSessionPolicy.Mode.NONE;
        RunSession world;
        long startedAtMs;
        String cancelMessage = "Script aborted";
        volatile boolean cancelled;
        volatile long lastActivity = System.nanoTime();
        Thread worker;
        long cancelledAt;
        long jsDeadline;
        net.minecraft.client.player.LocalPlayer inputPlayer;
        net.minecraft.client.multiplayer.ClientLevel inputLevel;
        MenuLease menu;
        Supplier<String> clickGuard;
        boolean retained;
        volatile int navigationFloor = Integer.MIN_VALUE;
        MiningGuard mine;
    }

    /**
     * Thrown when a run is already in progress. Carries enough context for the caller to choose
     * between waiting and aborting, instead of only learning that the call failed.
     */
    public static final class BusyException extends IllegalStateException {
        private final String source;
        private final String scriptPreview;
        private final long startedAtMs;

        BusyException(ScriptRun run) {
            super("Another script is already running (" + (run.mcp ? "mcp" : "local")
                    + (run.startedAtMs > 0
                            ? ", " + ((System.currentTimeMillis() - run.startedAtMs) / 1000.0) + "s so far"
                            : "")
                    + "). Abort it first.");
            this.source = run.mcp ? "mcp" : "local";
            this.scriptPreview = ScriptPreview.of(run.code);
            this.startedAtMs = run.startedAtMs;
        }

        public String source() {
            return source;
        }

        public String scriptPreview() {
            return scriptPreview;
        }

        public long startedAtMs() {
            return startedAtMs;
        }

        public long elapsedMs() {
            return startedAtMs > 0 ? Math.max(0L, System.currentTimeMillis() - startedAtMs) : 0L;
        }
    }

    private static final class ScriptStopped extends Error {
        ScriptStopped(String message) {
            super(message);
        }
    }
}
