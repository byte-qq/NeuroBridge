package com.neurobridge.api;

import com.mojang.logging.LogUtils;
import com.neurobridge.script.ScriptEngine;
import org.slf4j.Logger;


/**
 * Root "mc" utilities: waitTick, sleep, log, warn, error, time, isAborted.
 */
@SuppressWarnings("unused")
public final class McRootApi {
    private static final Logger LOGGER = LogUtils.getLogger();


    private McRootApi() {}

    public static void sleepMillis(long ms) {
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

    public static void warnMessage(String text) {
        String msg = "[WARN] " + text;
        ScriptEngine.get().appendLog(msg);
        LOGGER.warn(msg);
    }

    public static void errorMessage(String text) {
        String msg = "[ERROR] " + text;
        ScriptEngine.get().appendLog(msg);
        LOGGER.error(msg);
    }

}
