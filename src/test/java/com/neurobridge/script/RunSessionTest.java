package com.neurobridge.script;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RunSessionTest {
    private static final String FROM = "minecraft:overworld", TO = "minecraft:the_nether";
    private final Object level = new Object(), player = new Object(), connection = new Object();
    private final Object otherLevel = new Object(), clone = new Object();

    private RunSession armed() {
        var session = new RunSession(level, player, connection);
        assertTrue(session.arm(FROM, TO, 120, false));
        return session;
    }

    private RunSession ready() {
        var session = armed();
        session.packet(TO, 90, true, true, true, true);
        return session;
    }

    @Test void explicitlyArmedRawPortalRebindsOnlyOnce() {
        var session = ready();
        assertTrue(session.replace(player, otherLevel, clone, connection, TO, true, true, false));
        assertNull(session.problem(otherLevel, clone, connection, true));
        assertEquals("world_changed", session.problem(level, player, connection, true));
        assertFalse(session.armed());
        assertFalse(session.replace(clone, level, player, connection, FROM, true, true, false));
    }

    @Test void rawWaitCannotSurviveDeathReconnectOrSilentReplacement() {
        var session = new RunSession(level, player, connection);
        assertEquals("death", session.problem(level, player, connection, false));
        assertEquals("world_changed", session.problem(level, clone, connection, true));
        assertEquals("world_changed", session.problem(level, player, new Object(), true));
        assertEquals("world_changed", session.problem(null, null, null, false));
        session.packet(TO, 90, true, true, true, true);
        assertFalse(session.replace(player, otherLevel, clone, connection, TO, true, true, false));
    }

    @Test void flowCannotArmOrInheritARawPortal() {
        var flow = new RunSession(level, player, connection);
        assertFalse(flow.arm(FROM, TO, 120, true));
        assertFalse(ready().replace(player, otherLevel, clone, connection, TO, true, true, true));
    }

    @Test void respawnEvenInAnotherDimensionIsNotAPortal() {
        for (int missing = 0; missing < 5; missing++) {
            var session = armed();
            session.packet(TO, missing == 4 ? 120 : 90, missing != 0, missing != 1, missing != 2, missing != 3);
            assertFalse(session.replace(player, otherLevel, clone, connection, TO, true, true, false));
        }
        assertFalse(armed().replace(player, otherLevel, clone, connection, TO, true, true, false));
    }

    @Test void wrongTargetConnectionProfileOrGenerationRejectsTheClone() {
        assertFalse(ready().replace(player, otherLevel, clone, connection, FROM, true, true, false));
        assertFalse(ready().replace(player, otherLevel, clone, new Object(), TO, true, true, false));
        assertFalse(ready().replace(player, otherLevel, clone, connection, TO, false, true, false));
        assertFalse(ready().replace(player, level, clone, connection, TO, true, true, false));
        assertFalse(ready().replace(new Object(), otherLevel, clone, connection, TO, true, true, false));
        assertFalse(ready().replace(player, otherLevel, clone, connection, TO, true, false, false));
    }
}
