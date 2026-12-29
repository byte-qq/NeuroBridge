package com.neurobridge.combat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@code /nb combat <word>} and the MCP tools are allowed to store in {@code combatMode}.
 */
class CombatModeTest {

    @Test
    void acceptsTheCanonicalWords() {
        assertEquals(CombatMode.AUTO, CombatMode.parse("auto"));
        assertEquals(CombatMode.ADVISORY, CombatMode.parse("advisory"));
        assertEquals(CombatMode.OFF, CombatMode.parse("off"));
    }

    @Test
    void acceptsWhatAPersonWouldType() {
        assertEquals(CombatMode.AUTO, CombatMode.parse("on"));
        assertEquals(CombatMode.AUTO, CombatMode.parse("fight"));
        assertEquals(CombatMode.OFF, CombatMode.parse("stop"));
        assertEquals(CombatMode.OFF, CombatMode.parse("none"));
        assertEquals(CombatMode.ADVISORY, CombatMode.parse("dry-run"));
        assertEquals(CombatMode.ADVISORY, CombatMode.parse("report"));
    }

    @Test
    void ignoresCaseAndSurroundingSpace() {
        assertEquals(CombatMode.OFF, CombatMode.parse("  OFF "));
        assertEquals(CombatMode.AUTO, CombatMode.parse("On"));
    }

    @Test
    void refusesWordsItDoesNotKnow() {
        assertNull(CombatMode.parse("sometimes"));
        assertNull(CombatMode.parse(""));
        assertNull(CombatMode.parse(null));
    }

    @Test
    void canonicalValuesAreTheOnlyOnesStored() {
        for (String word : new String[]{"auto", "advisory", "off", "on", "stop", "dry"}) {
            assertTrue(CombatMode.isCanonical(CombatMode.parse(word)), word);
        }
        assertFalse(CombatMode.isCanonical("sometimes"));
        assertFalse(CombatMode.isCanonical(null));
    }
}
