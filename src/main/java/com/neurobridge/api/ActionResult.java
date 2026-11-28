package com.neurobridge.api;

import com.google.gson.JsonObject;
import dev.latvian.mods.rhino.Context;
import dev.latvian.mods.rhino.Scriptable;

final class ActionResult {
    static final String OK = "";
    static final String NO_WORLD = "no_world";
    static final String CHUNK_NOT_LOADED = "chunk_not_loaded";
    static final String UNKNOWN_ID = "unknown_id";
    static final String OUT_OF_REACH = "out_of_reach";
    static final String BLOCKED = "blocked";
    static final String CONFIG_DISABLED = "config_disabled";
    static final String TIMEOUT = "timeout";
    static final String NOT_VERIFIED = "not_verified";
    static final String INVALID_ARGUMENT = "invalid_argument";

    private ActionResult() {}

    static Scriptable result(Context cx, Scriptable scope, String reason, Object... payload) {
        Scriptable obj = cx.newObject(scope);
        obj.put(cx, "ok", obj, reason.isEmpty());
        obj.put(cx, "reason", obj, reason);
        for (int i = 0; i < payload.length; i += 2) {
            obj.put(cx, (String) payload[i], obj, payload[i + 1]);
        }
        return obj;
    }

    static JsonObject jsonResult(String reason) {
        JsonObject obj = new JsonObject();
        obj.addProperty("ok", reason.isEmpty());
        obj.addProperty("reason", reason);
        return obj;
    }

    static String verified(boolean observed) {
        return observed ? OK : NOT_VERIFIED;
    }

    static boolean integer(Object value) {
        return value instanceof Number n && n.intValue() == n.doubleValue();
    }

    static boolean finiteNumber(Object value) {
        return value instanceof Number n && Double.isFinite(n.doubleValue());
    }
}
