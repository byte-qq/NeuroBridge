package com.neurobridge.script;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Parsing rules for Baritone log lines. Pure logic, so it runs without a client.
 */
class BaritoneMessageTest {

    private static final String SS = "\u00A7";

    @Test
    void nullBecomesEmpty() {
        assertEquals("", BaritoneMessage.clean(null));
    }

    @Test
    void blankBecomesEmpty() {
        assertEquals("", BaritoneMessage.clean("   "));
    }

    @Test
    void colourOnlyLineBecomesEmpty() {
        assertEquals("", BaritoneMessage.clean(SS + "7"));
    }

    @Test
    void stripsColourCodes() {
        assertEquals("Unable to path", BaritoneMessage.clean(SS + "cUnable to path" + SS + "r"));
    }

    @Test
    void trimsAfterStrippingColourCodes() {
        assertEquals("Pathing complete", BaritoneMessage.clean("  " + SS + "aPathing complete  "));
    }

    @Test
    void stripsConsecutiveColourCodes() {
        assertEquals("Unable to path", BaritoneMessage.clean(SS + "c" + SS + "lUnable to path"));
    }

    @Test
    void detectsTheDocumentedWarningKeywords() {
        assertTrue(BaritoneMessage.isWarning("Unable to path to goal"));
        assertTrue(BaritoneMessage.isWarning("Pathing failed"));
        assertTrue(BaritoneMessage.isWarning("No path to that location"));
        assertTrue(BaritoneMessage.isWarning("Cannot path here"));
        assertTrue(BaritoneMessage.isWarning("Calculator failed"));
        assertTrue(BaritoneMessage.isWarning("Internal error while pathing"));
        assertTrue(BaritoneMessage.isWarning("Stuck, recalculating"));
        assertTrue(BaritoneMessage.isWarning("Not enough blocks"));
    }

    @Test
    void matchingIsCaseInsensitive() {
        assertTrue(BaritoneMessage.isWarning("UNABLE TO PATH"));
        assertTrue(BaritoneMessage.isWarning("pathing FAILED"));
    }

    @Test
    void normalLinesAreNotWarnings() {
        assertFalse(BaritoneMessage.isWarning("Pathing complete"));
        assertFalse(BaritoneMessage.isWarning("Goal reached in 12.4s"));
        assertFalse(BaritoneMessage.isWarning(""));
        assertFalse(BaritoneMessage.isWarning(null));
    }
}
