package com.neurobridge.api;

import com.neurobridge.script.ScriptEngine;
import com.google.gson.JsonElement;
import dev.latvian.mods.rhino.Context;
import dev.latvian.mods.rhino.NativeArray;
import dev.latvian.mods.rhino.Scriptable;

import java.util.function.Supplier;

final class ApiRead {
    private ApiRead() {}

    static <T> T read(Context cx, Supplier<T> query) {
        return ScriptEngine.submitToGameThread(query);
    }

    static Object toJs(Context cx, Scriptable scope, JsonElement entry) {
        if (entry.isJsonNull()) return null;
        if (entry.isJsonArray()) {
            NativeArray array = (NativeArray) cx.newArray(scope, 0);
            int index = 0;
            for (JsonElement element : entry.getAsJsonArray()) {
                array.put(cx, index++, array, toJs(cx, scope, element));
            }
            return array;
        }
        if (entry.isJsonObject()) {
            Scriptable obj = cx.newObject(scope);
            entry.getAsJsonObject().entrySet().forEach(property ->
                    obj.put(cx, property.getKey(), obj, toJs(cx, scope, property.getValue())));
            return obj;
        }
        var value = entry.getAsJsonPrimitive();
        if (value.isBoolean()) return value.getAsBoolean();
        if (value.isNumber()) return value.getAsDouble();
        return value.getAsString();
    }

}
