package com.neurobridge.api;

import com.mojang.logging.LogUtils;
import com.neurobridge.script.ScriptEngine;
import com.neurobridge.script.TelemetryTracker;
import dev.latvian.mods.rhino.Context;
import dev.latvian.mods.rhino.Function;
import dev.latvian.mods.rhino.Scriptable;
import org.slf4j.Logger;

import java.util.Arrays;
import java.util.List;

/**
 * Root "mc" utilities: waitTick, sleep, log, warn, error, time, isAborted.
 */
@SuppressWarnings("unused")
public final class McRootApi {
    private static final Logger LOGGER = LogUtils.getLogger();

    public static final List<String> FUNCTIONS = Arrays.asList(
            "waitTick", "sleep", "log", "warn", "error", "time", "isAborted", "setProgress"
    );

    private McRootApi() {}

    public static void waitTick(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int ticks = args.length > 0 ? ((Number) args[0]).intValue() : 1;
        ScriptEngine.waitTicks(ticks);
    }

    public static void sleep(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        long ms = args.length > 0 ? ((Number) args[0]).longValue() : 50L;
        if (ms <= 0) return;
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            if (ScriptEngine.get().isAborted()) throw new RuntimeException("Script aborted");
            try {
                Thread.sleep(Math.min(50L, Math.max(1L, deadline - System.currentTimeMillis())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Script interrupted", e);
            }
        }
        ScriptEngine.resetScriptBudget();
    }

    public static void log(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String msg = joinArgs(cx, args);
        ScriptEngine.get().appendLog(msg);
    }

    public static void warn(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String msg = "[WARN] " + joinArgs(cx, args);
        ScriptEngine.get().appendLog(msg);
        LOGGER.warn(msg);
    }

    public static void error(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String msg = "[ERROR] " + joinArgs(cx, args);
        ScriptEngine.get().appendLog(msg);
        LOGGER.error(msg);
    }

    public static double time(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return System.currentTimeMillis();
    }

    public static boolean isAborted(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.get().isAborted();
    }

    public static void setProgress(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String label = args.length > 0 ? joinArgs(cx, args) : "";
        TelemetryTracker.get().setProgress(label);
    }

    private static String joinArgs(Context cx, Object[] args) {
        if (args == null || args.length == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < args.length; i++) {
            if (i > 0) sb.append(' ');
            sb.append(cx.toString(args[i]));
        }
        return sb.toString();
    }
}
