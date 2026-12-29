package com.neurobridge.script;

import com.google.gson.Gson;
import com.google.gson.stream.JsonWriter;
import java.io.IOException;
import java.io.StringWriter;
import com.neurobridge.api.ApiFailure;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.graalvm.polyglot.*;
import org.graalvm.polyglot.io.IOAccess;
import org.graalvm.polyglot.proxy.ProxyExecutable;

/** GraalJS backend. One instance for the client and a fresh realm per execution. */
public final class GraalBackend implements ScriptBackend, AutoCloseable {
    private static final Gson JSON = new com.google.gson.GsonBuilder().serializeNulls().create();

    // JS numbers are doubles. Preserve the exact float value observed by Rhino, even in JSON trees.
    private static String guestJson(Object result) {
        var buffer = new StringWriter();
        var writer = new JsonWriter(buffer) {
            @Override public JsonWriter value(float number) throws IOException {
                return super.value((double) number);
            }

            @Override public JsonWriter value(Number number) throws IOException {
                return number instanceof Float ? super.value(number.doubleValue()) : super.value(number);
            }
        };
        JSON.toJson(result, result == null ? Object.class : result.getClass(), writer);
        return buffer.toString();
    }
    private static final ThreadFactory DAEMON = r -> {
        Thread t = new Thread(r, "NeuroBridge-Graal-Control");
        t.setDaemon(true);
        return t;
    };
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(DAEMON);
    private final ExecutorService closer = Executors.newCachedThreadPool(DAEMON);
    private final Map<String, Action> actions;
    private final long sliceNanos;
    private Engine engine, localEngine;
    private CompletableFuture<Long> warmup;
    private boolean closed;

    @FunctionalInterface interface Action {
        Object call(Object[] args);
    }

    public GraalBackend() { this(GraalActions.create(), 10_000); }

    GraalBackend(Map<String, Action> actions, long sliceMillis) {
        this.actions = Map.copyOf(actions);
        sliceNanos = TimeUnit.MILLISECONDS.toNanos(sliceMillis);
    }

    private synchronized Engine engine() {
        if (closed) throw new IllegalStateException("Backend closed");
        if (engine == null) engine = Engine.newBuilder("js").useSystemProperties(false).build();
        return engine;
    }

    // Graal requires identical HostAccess for all contexts sharing a single Engine.
    private synchronized Engine trustedEngine() {
        if (closed) throw new IllegalStateException("Backend closed");
        if (localEngine == null) localEngine = Engine.newBuilder("js").useSystemProperties(false).build();
        return localEngine;
    }

    private Context restricted() {
        return Context.newBuilder("js").engine(engine())
                .allowHostAccess(HostAccess.NONE).allowHostClassLookup(null)
                .allowIO(IOAccess.NONE).allowCreateThread(false).allowNativeAccess(false)
                .allowCreateProcess(false).allowEnvironmentAccess(EnvironmentAccess.NONE)
                .allowPolyglotAccess(PolyglotAccess.NONE).build();
    }

    @Override public void initialize() {
        try (var warm = restricted()) { warm.eval("js", "1"); }
    }

    /** Exercise the real bindings once without touching a world or reserving ScriptEngine. */
    public synchronized CompletionStage<Long> warmUpAsync() {
        if (closed) throw new IllegalStateException("Backend closed");
        if (warmup == null) {
            warmup = new CompletableFuture<>();
            Thread worker = new Thread(() -> {
                long start = System.nanoTime();
                try (var run = session(true, () -> {})) {
                    if (!"42".equals(run.evaluate("JSON.parse('[6,7]').reduce((x,y) => x*y)")))
                        throw new IllegalStateException("Unexpected warmup result");
                    warmup.complete(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                } catch (Throwable failure) {
                    warmup.completeExceptionally(failure);
                }
            }, "NeuroBridge-Graal-Warmup");
            worker.setDaemon(true);
            worker.setContextClassLoader(GraalBackend.class.getClassLoader());
            worker.start();
        }
        return warmup.minimalCompletionStage();
    }

    @Override public void validate(String name, String code) {
        try (var context = restricted()) {
            context.parse(Source.newBuilder("js", code, name).cached(false).buildLiteral());
        } catch (PolyglotException error) {
            if (!error.isSyntaxError()) throw error;
            throw new IllegalArgumentException("Invalid GraalJS script: " + error.getMessage(), error);
        }
    }

    @Override public Session session(boolean restricted, Runnable checkBudget) {
        return new Run(checkBudget, restricted);
    }

    /** Called after all sessions have finished, never on a world change. */
    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        timer.shutdown();
        closer.shutdown();
        if (engine != null) engine.close();
        if (localEngine != null) localEngine.close();
    }

    // Only JS wrappers become globals. No raw proxy, Java object or guest Value crosses the game queue.
    private static final String INSTALL = """
            (sandbox => {
              for (const name of ['load','loadWithNewGlobal','read','readbuffer','readline',
                                  'quit','exit','print','printErr','Polyglot','Java','Packages','Graal']) {
                if (!sandbox && name === "Java") continue;
                if (!Reflect.deleteProperty(globalThis, name) && typeof globalThis[name] !== 'undefined')
                  throw Error('Cannot remove global '+name);
              }
              const stringify = String, parse = JSON.parse, join = Array.prototype.join;
              const root = {mc:{player:{}, inv:{}, world:{}, build:{}, gui:{}}, br:{}};
              globalThis.mc = globalThis.game = globalThis.minecraft = root.mc;
              globalThis.br = globalThis.baritone = root.br;
              return (path, invoke) => {
                const keys = path.split('.');
                let target = root;
                for (let i=0; i<keys.length-1; i++) target = target[keys[i]];
                target[keys[keys.length-1]] = function(...args) {
                  if (path === 'br.settings') args = args.map(v=>stringify(v));
                  if (path === 'br.waitUntil' && args.length > 2) args[2] = !!args[2];
                  if (path === 'br.setting' && args.length > 1) args[1] = stringify(args[1]);
                  if (args.length && (['br.mine','br.mineReport','br.follow','br.followReport','br.build',
                      'br.buildReport','br.command','br.setting'].includes(path) ||
                      (path === 'br.commandReport' && args[0] !== null) ||
                      (path === 'br.goal' && args.length < 3))) args[0] = stringify(args[0]);
                  if (path === 'mc.player.breakBlockAt') {
                    if (args.length > 3 && typeof args[3] !== 'number') args[3] = !!args[3];
                    if (args.length > 4) args[4] = stringify(args[4]);
                  }
                  if (path === 'mc.world.findBlocks' && args.length)
                    args[0] = Array.isArray(args[0]) ? args[0].map(v=>stringify(v)) : stringify(args[0]);
                  if ((path === 'mc.world.findBlocksByTag' || path === 'mc.world.findBlocksInBox') && args.length)
                    args[0] = stringify(args[0]);
                  if ((path === 'mc.world.isBlock' || path === 'mc.world.isBlockByTag') && args.length >= 4)
                    args[3] = stringify(args[3]);
                  if (args.length > 1 && ['mc.inv.dropSlot','mc.player.use','mc.player.useItem','mc.player.eat','mc.player.eatSmart','mc.player.sleepNearestBed',
                      'mc.gui.typeText','mc.gui.pasteText','mc.gui.screenshotBase64'].includes(path)) args[1] = !!args[1];
                  if (['mc.inv.findBestFood','mc.player.sneak','mc.player.sprint','mc.player.drop'].includes(path) && args.length) args[0] = !!args[0];
                  if (['mc.inv.creativeGive','mc.inv.depositItem','mc.inv.withdrawItem','mc.inv.equipOffhand'].includes(path)
                      && args[0] != null) args[0] = stringify(args[0]);
                  if (path === 'mc.inv.refillSlot' && args[1] != null) args[1] = stringify(args[1]);
                  if (['mc.inv.clickMenuSlot','mc.inv.clickSlot'].includes(path) && args.length > 2) args[2] = stringify(args[2]);
                  if (['mc.inv.craft','mc.inv.craftGrid','mc.inv.storeAllExcept'].includes(path) && Array.isArray(args[0]))
                    args[0] = args[0].map(v=>v==null?v:stringify(v));
                  if (['mc.inv.countItem','mc.inv.hasItem','mc.inv.findSlot','mc.inv.findSlots',
                       'mc.inv.findSlotIndex','mc.inv.findSlotsIndices'].includes(path)) {
                    if (!args.length) throw TypeError('Expected item');
                    args[0] = stringify(args[0]);
                  }
                  if (['mc.log','mc.warn','mc.error','mc.setProgress'].includes(path))
                    args = [join.call(args.map(v => stringify(v)), ' ')];
                  const result = invoke(...args);
                  return result === null ? undefined : parse(result);
                };
              };
            })
            """;

    private final class Run implements Session {
        private final Runnable check;
        private final AtomicReference<Context> owned = new AtomicReference<>();
        private volatile String stopped;
        private Thread worker;
        private boolean used;
        private long deadline;

        private final boolean sandbox;
        Run(Runnable check, boolean sandbox) { this.check = check; this.sandbox = sandbox; }

        private void checkpoint() {
            if (stopped != null) throw new CancellationException(stopped);
            check.run();
        }

        private synchronized void expire() {
            if (deadline != 0 && System.nanoTime() - deadline >= 0)
                stop("JavaScript exceeded its time slice without yielding to the game");
        }

        private synchronized void stop(String reason) {
            if (stopped != null) return;
            stopped = reason;
            var context = owned.getAndSet(null);
            if (worker != null && deadline == 0) worker.interrupt();
            if (context != null) closer.execute(() -> context.close(true));
        }

        @Override public void cancel() { stop("Script aborted"); }

        private String invoke(String name, Action action, Value test, Value[] args) {
            checkpoint();
            Object[] copied = new GuestArguments(test).copy(args);
            boolean yield = !GraalActions.nonYielding(name);
            if (yield) synchronized (this) { deadline = 0; }
            try {
                checkpoint();
                Object result = action.call(copied);
                return result == ScriptUndefined.VALUE ? null : guestJson(result);
            } catch (RuntimeException error) {
                var failure = ApiFailure.find(error);
                if (failure == null) throw error;
                return JSON.toJson(Map.of("ok",false,"reason",failure.reason(),"detail",failure.getMessage()));
            } finally {
                if (yield) synchronized (this) { deadline = System.nanoTime() + sliceNanos; }
            }
        }

        @Override public String evaluate(String code) {
            synchronized (this) {
                if (used) throw new IllegalStateException("Session already used");
                used = true;
                checkpoint();
                worker = Thread.currentThread();
            }
            ScheduledFuture<?> watchdog = null;
            try {
                // Only trusted local /nb commands may resolve Java types. Never share their realm with MCP.
                Context context = sandbox ? restricted() : Context.newBuilder("js").engine(trustedEngine())
                        .allowHostAccess(HostAccess.ALL).allowHostClassLookup(name -> true)
                        .hostClassLoader(GraalBackend.class.getClassLoader()).build();
                owned.set(context);
                checkpoint();
                Value install = context.eval("js", INSTALL).execute(sandbox);
                Value test = context.eval("js", "v => v === void 0");
                actions.forEach((name, action) -> install.executeVoid(name,
                        (ProxyExecutable) args -> invoke(name, action, test, args)));
                Value render = context.eval("js", "(s => v => v == null ? '' : s(v))(String)");
                synchronized (this) {
                    checkpoint();
                    deadline = System.nanoTime() + sliceNanos;
                }
                watchdog = timer.scheduleAtFixedRate(this::expire, 25, 25, TimeUnit.MILLISECONDS);
                Value result = context.eval(Source.newBuilder("js", code, sandbox ? "<mcp>" : "<nb eval>").cached(false).buildLiteral());
                String text = render.execute(result).asString();
                checkpoint();
                return text;
            } catch (RuntimeException failure) {
                if (stopped != null) throw new CancellationException(stopped);
                throw failure;
            } finally {
                if (watchdog != null) watchdog.cancel(false);
                synchronized (this) { worker = null; deadline = 0; }
                close();
            }
        }

        @Override public void close() {
            var context = owned.getAndSet(null);
            if (context != null) context.close();
        }
    }
}
