package com.neurobridge.script;

import java.util.*;
import org.graalvm.polyglot.Value;

/** Snapshot one call on the worker, while the JS watchdog still covers property access. */
final class GuestArguments {
    private final Value isUndefined;
    private int nodes = ScriptLimits.NODES;
    private int chars = ScriptLimits.CHARACTERS;

    GuestArguments(Value isUndefined) { this.isUndefined = isUndefined; }

    Object[] copy(Value[] args) {
        if (args.length > ScriptLimits.ARGUMENTS) throw invalid();
        Object[] result = new Object[args.length];
        for (int i = 0; i < args.length; i++) result[i] = read(args[i], 0);
        return result;
    }

    private IllegalArgumentException invalid() {
        return new IllegalArgumentException("Unsupported or oversized script argument");
    }

    private String string(String s) {
        if ((chars -= s.length()) < 0) throw invalid();
        return s;
    }

    private Object read(Value v, int depth) {
        if (depth > ScriptLimits.DEPTH || --nodes < 0 || v == null) throw invalid();
        if (v.isNull()) return isUndefined.execute(v).asBoolean() ? ScriptUndefined.VALUE : null;
        if (v.isBoolean()) return v.asBoolean();
        if (v.isString()) return string(v.asString());
        if (v.isNumber() && v.fitsInDouble() && Double.isFinite(v.asDouble())) return v.asDouble();
        if (v.canExecute() || v.isHostObject() || v.isProxyObject()) throw invalid();
        if (v.hasArrayElements()) {
            long length = v.getArraySize();
            if (length > nodes) throw invalid();
            var out = new ArrayList<Object>((int) length);
            for (int i = 0; i < length; i++) out.add(read(v.getArrayElement(i), depth + 1));
            return Collections.unmodifiableList(out);
        }
        if (v.hasMembers()) {
            var out = new LinkedHashMap<String,Object>();
            for (String key : v.getMemberKeys())
                out.put(string(key), read(v.getMember(key), depth + 1));
            return Collections.unmodifiableMap(out);
        }
        throw invalid();
    }
}
