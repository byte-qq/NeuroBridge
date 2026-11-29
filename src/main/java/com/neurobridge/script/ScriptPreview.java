package com.neurobridge.script;

/**
 * Shrinks text to something recognizable in a payload. The caller needs enough to tell which script,
 * or which result, it is looking at - not a second copy of it.
 */
public final class ScriptPreview {
    static final int MAX_CHARS = 120;

    /** A script result is cut much longer than a script body; it is data the agent asked for. */
    public static final int RESULT_MAX_CHARS = 400;

    private ScriptPreview() {}

    static String of(String code) {
        return of(code, MAX_CHARS);
    }

    /** Flattens whitespace and cuts to {@code maxChars}, never splitting a surrogate pair. */
    public static String of(String text, int maxChars) {
        if (text == null) return "";
        String flat = text.replaceAll("\\s+", " ").trim();
        if (flat.length() <= maxChars) return flat;
        int cut = Math.max(0, maxChars);
        if (cut > 0 && Character.isHighSurrogate(flat.charAt(cut - 1))) cut--;
        return flat.substring(0, cut) + "\u2026";
    }
}
