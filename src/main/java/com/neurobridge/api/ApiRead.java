package com.neurobridge.api;

import com.neurobridge.script.ScriptEngine;
import dev.latvian.mods.rhino.Context;

import java.util.function.Supplier;

final class ApiRead {
    private ApiRead() {}

    static <T> T read(Context cx, Supplier<T> query) {
        return ScriptEngine.submitToGameThread(query);
    }
}
