package com.neurobridge.api;

import com.neurobridge.script.ScriptEngine;
import dev.latvian.mods.rhino.Context;
import dev.latvian.mods.rhino.ScriptRuntime;

import java.util.function.Supplier;

final class ApiRead {
    private ApiRead() {}

    static <T> T read(Context cx, Supplier<T> query) {
        try {
            return ScriptEngine.submitToGameThread(query);
        } catch (RuntimeException error) {
            if (error instanceof Unavailable || error.getCause() instanceof Unavailable) {
                throw ScriptRuntime.constructError(cx, "Error", error.getMessage());
            }
            throw error;
        }
    }

    static final class Unavailable extends RuntimeException {
        Unavailable(String message) {
            super(message);
        }
    }
}
