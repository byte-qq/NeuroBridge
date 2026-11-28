package com.neurobridge.api;

import com.neurobridge.ai.AiClient;
import com.neurobridge.ai.AiClient.AiException;
import com.neurobridge.ai.AiPlanner;
import dev.latvian.mods.rhino.Context;
import dev.latvian.mods.rhino.Function;
import dev.latvian.mods.rhino.Scriptable;
import dev.latvian.mods.rhino.ScriptableObject;
import dev.latvian.mods.rhino.Undefined;

import java.util.List;

public final class AiApi {
    public static final List<String> FUNCTIONS = List.of("isConfigured", "ask", "planJs");

    private AiApi() {}

    public static boolean isConfigured(Context cx, Scriptable thisObj, Object[] args, Function fn) {
        return AiClient.isConfigured();
    }

    public static String ask(Context cx, Scriptable thisObj, Object[] args, Function fn) {
        String prompt = prompt(cx, args);
        Object options = args.length > 1 ? args[1] : null;
        if (options instanceof Scriptable object) {
            String system = stringOption(cx, object, "system");
            String model = stringOption(cx, object, "model");
            String reasoningEffort = stringOption(cx, object, "reasoningEffort");
            Number temperature = numberOption(cx, object, "temperature");
            Number maxTokens = numberOption(cx, object, "maxTokens");
            if (maxTokens != null && (maxTokens.doubleValue() < 1 || maxTokens.doubleValue() != maxTokens.intValue())) {
                throw new AiException("maxTokens must be a positive integer.");
            }
            return AiClient.ask(prompt, new AiClient.Options(system, model,
                    temperature == null ? null : temperature.doubleValue(),
                    maxTokens == null ? null : maxTokens.intValue(),
                    reasoningEffort));
        }
        String system = missing(options) ? null : cx.toString(options);
        return AiClient.ask(prompt, new AiClient.Options(system, null, null, null));
    }

    public static String planJs(Context cx, Scriptable thisObj, Object[] args, Function fn) {
        return AiPlanner.planJs(prompt(cx, args));
    }

    private static String prompt(Context cx, Object[] args) {
        if (args.length == 0 || missing(args[0])) throw new AiException("AI prompt is empty.");
        String prompt = cx.toString(args[0]);
        if (prompt.isBlank()) throw new AiException("AI prompt is empty.");
        return prompt;
    }

    private static String stringOption(Context cx, Scriptable options, String name) {
        Object value = ScriptableObject.getProperty(options, name, cx);
        return missing(value) ? null : cx.toString(value);
    }

    private static Number numberOption(Context cx, Scriptable options, String name) {
        Object value = ScriptableObject.getProperty(options, name, cx);
        if (missing(value)) return null;
        if (value instanceof Number number) return number;
        throw new AiException(name + " must be a number.");
    }

    private static boolean missing(Object value) {
        return value == null || value == Undefined.instance || value == Scriptable.NOT_FOUND;
    }
}
