package com.neurobridge.script;

/**
 * Shrinks a running script to something recognizable in an error payload. The caller needs enough
 * to tell which script owns the engine, not a second copy of the script itself.
 */
final class ScriptPreview {
    static final int MAX_CHARS = 120;

    private ScriptPreview() {}

    static String of(String code) {
        if (code == null) return "";
        String flat = code.replaceAll("\\s+", " ").trim();
        if (flat.length() <= MAX_CHARS) return flat;
        int cut = MAX_CHARS;
        if (Character.isHighSurrogate(flat.charAt(cut - 1))) cut--;
        return flat.substring(0, cut) + "…";
    }
}
