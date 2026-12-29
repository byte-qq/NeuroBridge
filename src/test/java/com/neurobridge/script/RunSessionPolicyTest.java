package com.neurobridge.script;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests the actual production RunSessionPolicy + RunSession decisions in plain JVM fixtures.
 *
 * Note: ScriptEngine.<clinit> initializes com.mojang.logging.LogUtils (absent on the plain JVM
 * test classpath), so live ScriptEngine thread/tick/abort wiring is still verified in Forge.
 */
class RunSessionPolicyTest {
    private static final String FROM = "minecraft:overworld";
    private static final String TO = "minecraft:the_nether";

    private final Object level = new Object();
    private final Object otherLevel = new Object();
    private final Object player = new Object();
    private final Object clone = new Object();
    private final Object connection = new Object();
    private final Object otherConnection = new Object();

    private RunSession armedReadySession() {
        RunSession session = new RunSession(level, player, connection);
        assertTrue(session.arm(FROM, TO, 120, false));
        session.packet(TO, 90, true, true, true, true);
        return session;
    }

    /** Mirrors ScriptEngine.withRun guard gate before executing the read supplier. */
    private static String runGuarded(RunSessionPolicy.Mode mode, RunSession session,
                                     Object lvl, Object ply, Object conn, boolean alive,
                                     AtomicInteger readCalls) {
        String problem = RunSessionPolicy.check(mode, session, lvl, ply, conn, alive);
        if (problem != null) return problem;
        readCalls.incrementAndGet();
        return null;
    }

    @Test
    void targetSelectionSeparatesOrdinaryJavaOptedInReadsAndRawScripts() {
        assertEquals(RunSessionPolicy.Mode.NONE, RunSessionPolicy.forTarget(ScriptTarget.JAVA, false));
        assertEquals(RunSessionPolicy.Mode.CHECK_ONLY, RunSessionPolicy.forTarget(ScriptTarget.JAVA, true));
        assertEquals(RunSessionPolicy.Mode.RAW_SCRIPT, RunSessionPolicy.forTarget(ScriptTarget.GRAAL, false));
        assertEquals(RunSessionPolicy.Mode.RAW_SCRIPT, RunSessionPolicy.forTarget(ScriptTarget.GRAAL, true));

        assertFalse(RunSessionPolicy.checksSession(RunSessionPolicy.Mode.NONE));
        assertFalse(RunSessionPolicy.allowsPortal(RunSessionPolicy.Mode.NONE));

        assertTrue(RunSessionPolicy.checksSession(RunSessionPolicy.Mode.CHECK_ONLY));
        assertFalse(RunSessionPolicy.allowsPortal(RunSessionPolicy.Mode.CHECK_ONLY));

        assertTrue(RunSessionPolicy.checksSession(RunSessionPolicy.Mode.RAW_SCRIPT));
        assertTrue(RunSessionPolicy.allowsPortal(RunSessionPolicy.Mode.RAW_SCRIPT));
    }

    @Test
    void optedInReadChecksLiveDeathNoWorldAndChangedSessionWithoutExecutingReadOnRejection() {
        RunSessionPolicy.Mode optedIn = RunSessionPolicy.forTarget(ScriptTarget.JAVA, true);
        RunSessionPolicy.Mode raw = RunSessionPolicy.forTarget(ScriptTarget.GRAAL, true);
        RunSessionPolicy.Mode ordinary = RunSessionPolicy.forTarget(ScriptTarget.JAVA, false);

        // Live player -> allowed, read executes once.
        RunSession live = new RunSession(level, player, connection);
        AtomicInteger calls = new AtomicInteger();
        assertNull(runGuarded(optedIn, live, level, player, connection, true, calls));
        assertEquals(1, calls.get());

        // No world at first capture -> allowed so API can answer no_world.
        RunSession empty = new RunSession(null, null, null);
        calls.set(0);
        assertNull(runGuarded(optedIn, empty, null, null, null, false, calls));
        assertEquals(1, calls.get());
        // World appears after no_world capture -> world_changed, read skipped.
        calls.set(0);
        assertEquals("world_changed", runGuarded(optedIn, empty, level, player, connection, true, calls));
        assertEquals(0, calls.get());

        // Dead player -> death for both CHECK_ONLY and RAW_SCRIPT, read skipped; NONE skips check.
        calls.set(0);
        assertEquals("death", runGuarded(optedIn, live, level, player, connection, false, calls));
        assertEquals("death", runGuarded(raw, live, level, player, connection, false, calls));
        assertEquals(0, calls.get());
        assertNull(runGuarded(ordinary, live, level, player, connection, false, calls));
        assertEquals(1, calls.get());

        // Changed level / player / connection after capture -> world_changed, read skipped.
        for (Object[] changed : new Object[][]{
                {otherLevel, player, connection},
                {level, clone, connection},
                {level, player, otherConnection}
        }) {
            calls.set(0);
            assertEquals("world_changed", runGuarded(optedIn, live, changed[0], changed[1], changed[2], true, calls));
            assertEquals("world_changed", runGuarded(raw, live, changed[0], changed[1], changed[2], true, calls));
            assertEquals(0, calls.get());
            assertNull(runGuarded(ordinary, live, changed[0], changed[1], changed[2], true, calls));
            assertEquals(1, calls.get());
        }
    }

    @Test
    void playerReplacementBeforeFirstSampleAndPortalPermissionsMatchPolicy() {
        RunSessionPolicy.Mode optedIn = RunSessionPolicy.forTarget(ScriptTarget.JAVA, true);
        RunSessionPolicy.Mode raw = RunSessionPolicy.forTarget(ScriptTarget.GRAAL, true);
        RunSessionPolicy.Mode ordinary = RunSessionPolicy.forTarget(ScriptTarget.JAVA, false);

        // Replacement before first sample (session == null): rejected for CHECK_ONLY and RAW_SCRIPT.
        assertFalse(RunSessionPolicy.allowsReplacement(
                optedIn, null, player, otherLevel, clone, connection, TO, true, true, false));
        assertFalse(RunSessionPolicy.allowsReplacement(
                raw, null, player, otherLevel, clone, connection, TO, true, true, false));
        assertTrue(RunSessionPolicy.allowsReplacement(
                ordinary, null, player, otherLevel, clone, connection, TO, true, true, false));

        // Even with a valid armed portal packet, CHECK_ONLY never inherits portal replacement rights.
        RunSession checkOnlyArmed = armedReadySession();
        assertFalse(RunSessionPolicy.allowsReplacement(
                optedIn, checkOnlyArmed, player, otherLevel, clone, connection, TO, true, true, false));

        // RAW_SCRIPT control still allows the armed portal rebind.
        RunSession rawArmed = armedReadySession();
        assertTrue(RunSessionPolicy.allowsReplacement(
                raw, rawArmed, player, otherLevel, clone, connection, TO, true, true, false));
        assertNull(RunSessionPolicy.check(raw, rawArmed, otherLevel, clone, connection, true));
    }
}
