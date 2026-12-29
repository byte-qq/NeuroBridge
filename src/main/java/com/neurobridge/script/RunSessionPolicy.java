package com.neurobridge.script;

/**
 * Pure session-guard policy for ScriptEngine runs.
 * Separates RunSession pinning (death / world_changed / player replacement)
 * from raw GraalJS portal arming and replacement rights.
 */
final class RunSessionPolicy {
    enum Mode {
        NONE,
        CHECK_ONLY,
        RAW_SCRIPT
    }

    private RunSessionPolicy() {}

    static Mode forTarget(ScriptTarget target, boolean checkSession) {
        if (ScriptTarget.GRAAL.equals(target)) return Mode.RAW_SCRIPT;
        return checkSession ? Mode.CHECK_ONLY : Mode.NONE;
    }

    static boolean checksSession(Mode mode) {
        return mode == Mode.CHECK_ONLY || mode == Mode.RAW_SCRIPT;
    }

    static boolean allowsPortal(Mode mode) {
        return mode == Mode.RAW_SCRIPT;
    }

    static String check(Mode mode, RunSession session, Object level, Object player, Object connection, boolean alive) {
        if (!checksSession(mode)) return null;
        return session.problem(level, player, connection, alive);
    }

    static boolean allowsReplacement(Mode mode, RunSession session, Object oldPlayer, Object newLevel,
                                     Object newPlayer, Object connection, String destination,
                                     boolean sameProfile, boolean alive, boolean flowOwned) {
        if (!checksSession(mode)) return true;
        if (!allowsPortal(mode) || session == null) return false;
        return session.replace(oldPlayer, newLevel, newPlayer, connection, destination, sameProfile, alive, flowOwned);
    }
}
