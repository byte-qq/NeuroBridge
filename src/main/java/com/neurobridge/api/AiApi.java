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
            String imageDataUrl = resolveImageDataUrl(cx, object);
            return AiClient.ask(prompt, new AiClient.Options(system, model,
                    temperature == null ? null : temperature.doubleValue(),
                    maxTokens == null ? null : maxTokens.intValue(),
                    reasoningEffort, imageDataUrl));
        }
        String system = missing(options) ? null : cx.toString(options);
        return AiClient.ask(prompt, new AiClient.Options(system, null, null, null));
    }

    public static String planJs(Context cx, Scriptable thisObj, Object[] args, Function fn) {
        String task = prompt(cx, args);
        Boolean visionOverride = null;
        boolean grid = false;
        int maxWidth = 960;
        if (args.length > 1 && !missing(args[1])) {
            if (args[1] instanceof Boolean b) {
                visionOverride = b;
            } else if (args[1] instanceof Scriptable opts) {
                Boolean sc = booleanOption(cx, opts, "screenshot");
                if (sc == null) sc = booleanOption(cx, opts, "vision");
                visionOverride = sc;
                Boolean g = booleanOption(cx, opts, "grid");
                if (g != null) grid = g;
                Number w = numberOption(cx, opts, "maxWidth");
                if (w != null) maxWidth = w.intValue();
            }
        }
        return AiPlanner.planJs(task, visionOverride, grid, maxWidth);
    }

    private static String resolveImageDataUrl(Context cx, Scriptable options) {
        String explicit = stringOption(cx, options, "image");
        if (explicit != null && !explicit.isBlank()) {
            String trimmed = explicit.trim();
            return trimmed.startsWith("data:") ? trimmed : ("data:image/png;base64," + trimmed);
        }
        Boolean screenshot = booleanOption(cx, options, "screenshot");
        if (screenshot == null) screenshot = booleanOption(cx, options, "vision");
        if (!Boolean.TRUE.equals(screenshot)) return null;
        boolean grid = Boolean.TRUE.equals(booleanOption(cx, options, "grid"));
        Number maxW = numberOption(cx, options, "maxWidth");
        int maxWidth = maxW != null ? Math.max(0, maxW.intValue()) : 960;
        String url = GuiApi.captureScreenshotDataUrl(grid, maxWidth);
        if (url == null) throw new AiException("Failed to capture game screenshot.");
        return url;
    }

    private static Boolean booleanOption(Context cx, Scriptable options, String name) {
        Object value = ScriptableObject.getProperty(options, name, cx);
        if (missing(value)) return null;
        if (value instanceof Boolean b) return b;
        return cx.toBoolean(value);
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
