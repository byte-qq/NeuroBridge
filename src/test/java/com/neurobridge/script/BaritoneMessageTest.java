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
    void detectsTheNoTargetKeywords() {
        assertTrue(BaritoneMessage.isWarning("No blocks found"));
        assertTrue(BaritoneMessage.isWarning("Goal is unreachable"));
        assertTrue(BaritoneMessage.isWarning("Cannot find a valid path"));
        assertTrue(BaritoneMessage.isWarning("Can't find any mineable blocks"));
        assertTrue(BaritoneMessage.isWarning("No valid goal found"));
    }

    @Test
    void detectsWhatEachOpenEndedTaskSaysWhenItGivesUp() {
        // MineProcess
        assertTrue(BaritoneMessage.isWarning("No locations for diamond_ore known, cancelling"));
        assertTrue(BaritoneMessage.isWarning(
                "Unable to find any path to diamond_ore, canceling mine"));
        assertTrue(BaritoneMessage.isWarning(
                "Unable to mine when allowBreak is false and target block is not in allowBreakAnyway!"));
        // BuildCommand / BuilderProcess
        assertTrue(BaritoneMessage.isWarning("Cannot find my_castle.schematic"));
        assertTrue(BaritoneMessage.isWarning("No schematic currently open"));
        assertTrue(BaritoneMessage.isWarning("Schematica is not present"));
        assertTrue(BaritoneMessage.isWarning("Missing materials for at least:"));
        assertTrue(BaritoneMessage.isWarning(
                "Unable to do it. Pausing. resume to resume, cancel to cancel"));
        assertTrue(BaritoneMessage.isWarning("Skipping layer that I cannot construct! Layer #3"));
        // FarmProcess / ExploreProcess / CustomGoalProcess
        assertTrue(BaritoneMessage.isWarning("Farm failed"));
        assertTrue(BaritoneMessage.isWarning("Failed"));
    }

    @Test
    void skippingAnUnreachableMiningCandidateDoesNotEndTheWatch() {
        assertFalse(BaritoneMessage.isWarning(
                "Unable to find any path to oak_log, blacklisting presumably unreachable closest instance..."));
        assertTrue(BaritoneMessage.isWarning("Unable to find any path to oak_log, canceling mine"));
    }

    @Test
    void successMessagesAreNotWarnings() {
        assertFalse(BaritoneMessage.isWarning("Done building"));
        assertFalse(BaritoneMessage.isWarning("Explored all chunks"));
        assertFalse(BaritoneMessage.isWarning("Have 5 valid items"));
        assertFalse(BaritoneMessage.isWarning("Starting layer 2"));
        assertFalse(BaritoneMessage.isWarning("Successfully loaded schematic for building"));
        assertFalse(BaritoneMessage.isWarning("Paused"));
        assertFalse(BaritoneMessage.isWarning("Resumed"));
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
