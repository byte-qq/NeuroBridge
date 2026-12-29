package com.neurobridge.script;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Classification of raw Baritone commands, shared by the JS bridge and the MCP tools.
 *
 * <p>Kept free of Minecraft classes so the rules can be unit tested without a running
 * client. {@link #processGetter(String)} names the {@code baritone.api.IBaritone} accessor
 * for the process a verb starts; that is how {@code baritone/command} tells "the task
 * started" apart from "Baritone accepted the line and did nothing".
 */
public final class BaritoneVerbs {

    /**
     * Ticks {@code baritone/command} waits for a process to take control before calling the
     * command refused. Long enough for {@code mine} to install its goal, short enough that a
     * caller is not left guessing.
     */
    public static final int START_GRACE_TICKS = 5;

    private static final Map<String, String> PROCESS_GETTERS = Map.ofEntries(
            Map.entry("mine", "getMineProcess"),
            Map.entry("farm", "getFarmProcess"),
            Map.entry("explore", "getExploreProcess"),
            Map.entry("build", "getBuilderProcess"),
            Map.entry("tunnel", "getBuilderProcess"),
            Map.entry("follow", "getFollowProcess"),
            Map.entry("goto", "getCustomGoalProcess"),
            Map.entry("goal", "getCustomGoalProcess"),
            Map.entry("path", "getCustomGoalProcess"),
            Map.entry("thisway", "getCustomGoalProcess"),
            Map.entry("axis", "getCustomGoalProcess"),
            Map.entry("come", "getCustomGoalProcess"),
            Map.entry("surface", "getCustomGoalProcess")
    );

    /** Verbs whose success is exactly "nothing is running any more". */
    private static final Set<String> IDLE_TERMINAL = Set.of("stop", "cancel", "forcecancel");

    private BaritoneVerbs() {}

    /** Strips an optional leading {@code #} and surrounding whitespace. */
    public static String normalize(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        return trimmed.startsWith("#") ? trimmed.substring(1).trim() : trimmed;
    }

    /** Lower-cased first word of a normalised command, or an empty string. */
    public static String verb(String normalized) {
        if (normalized == null) return "";
        String trimmed = normalized.trim();
        if (trimmed.isEmpty()) return "";
        int space = trimmed.indexOf(' ');
        String first = space < 0 ? trimmed : trimmed.substring(0, space);
        return first.toLowerCase(Locale.ROOT);
    }

    /**
     * Whether the verb is a cancellation. For these, Baritone being idle after the call is
     * success rather than a refusal.
     */
    public static boolean isIdleTerminal(String verb) {
        return verb != null && IDLE_TERMINAL.contains(verb.toLowerCase(Locale.ROOT));
    }

    /**
     * The {@code IBaritone} getter for the process this verb starts, or {@code null} when the
     * verb has no dedicated process (for example {@code cancel}, {@code set} or {@code pause}).
     */
    public static String processGetter(String verb) {
        if (verb == null) return null;
        return PROCESS_GETTERS.get(verb.toLowerCase(Locale.ROOT));
    }
}
