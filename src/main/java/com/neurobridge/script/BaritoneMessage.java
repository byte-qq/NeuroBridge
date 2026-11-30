package com.neurobridge.script;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Classification of Baritone log lines for {@link TelemetryTracker}.
 *
 * <p>Kept free of Minecraft classes so the parsing rules can be unit tested
 * without a running client.
 */
public final class BaritoneMessage {

    private static final Pattern COLOUR_CODE = Pattern.compile("\u00A7.");

    private static final List<String> WARNING_MARKERS = List.of(
            // Generic pathing and task failures.
            "unable to path",
            "pathing failed",
            "no path",
            "no valid",
            "cannot path",
            "failed",
            "error",
            "stuck",
            "not enough",
            "illegal state",
            // MineProcess: it cancels once every candidate is unreachable or unknown.
            "unable to find any path",
            "no locations",
            "canceling mine",
            "unable to mine",
            // BuilderProcess: what it says right before pausing or skipping a layer.
            "missing materials",
            "unable to do it",
            "no schematic",
            "cannot construct",
            "schematica is not present",
            "litematica is not present",
            // Shared "nothing to do" wording.
            "no blocks",
            "unreachable",
            "cannot find",
            "can't find"
    );

    private BaritoneMessage() {}

    /**
     * Removes Minecraft colour codes and surrounding whitespace.
     *
     * @return cleaned line, or an empty string when the input is null or blank
     */
    public static String clean(String raw) {
        if (raw == null) return "";
        return COLOUR_CODE.matcher(raw).replaceAll("").trim();
    }

    /**
     * Whether a cleaned line looks like a pathing failure worth surfacing to the
     * caller of {@code br.waitUntil()}.
     */
    public static boolean isWarning(String cleaned) {
        if (cleaned == null || cleaned.isEmpty()) return false;
        String lower = cleaned.toLowerCase(Locale.ROOT);
        // MineProcess skips that candidate and continues the active task.
        if (lower.contains(", blacklisting presumably unreachable closest instance")) return false;
        for (String marker : WARNING_MARKERS) {
            if (lower.contains(marker)) return true;
        }
        return false;
    }
}
