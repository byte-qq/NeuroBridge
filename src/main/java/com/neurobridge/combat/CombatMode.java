package com.neurobridge.combat;

import java.util.Locale;

/**
 * The three values {@code combatMode} accepts, with the spellings a human or an agent may type.
 *
 * <p>The config stores {@link #AUTO}, {@link #ADVISORY} or {@link #OFF} and nothing else; parsing
 * lives here so {@code /nb combat} and the MCP tools cannot drift apart.
 */
public final class CombatMode {

    public static final String AUTO = "auto";
    public static final String ADVISORY = "advisory";
    public static final String OFF = "off";

    private CombatMode() {}

    /** The canonical mode for {@code raw}, or null when the word means nothing here. */
    public static String parse(String raw) {
        if (raw == null) return null;
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "on", "auto", "true", "fight", "enable", "enabled" -> AUTO;
            case "advisory", "advise", "dry", "dry-run", "dryrun", "report" -> ADVISORY;
            case "off", "false", "none", "disabled", "stop" -> OFF;
            default -> null;
        };
    }

    /** True when {@code mode} is one of the three canonical values. */
    public static boolean isCanonical(String mode) {
        return AUTO.equals(mode) || ADVISORY.equals(mode) || OFF.equals(mode);
    }
}
