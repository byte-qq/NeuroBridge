package com.neurobridge.control;

import org.junit.jupiter.api.Test;

import static com.neurobridge.control.MiningConfirmation.Status.*;
import static com.neurobridge.control.PlayerController.sameMiningSession;
import static org.junit.jupiter.api.Assertions.*;

class MiningPredictionTest {
    @Test void matchingDimensionCannotSubstituteForCapturedLevel() {
        record Level(String dimension) {}
        var level = new Level("overworld");
        var player = new Object();
        var mode = new Object();
        assertTrue(sameMiningSession(level, player, mode, level, player, mode));
        assertFalse(sameMiningSession(level, player, mode, new Level("overworld"), player, mode));
        assertFalse(sameMiningSession(level, player, mode, level, new Object(), mode));
        assertFalse(sameMiningSession(level, player, mode, level, player, new Object()));
    }

    @Test void lateRemovalCannotConfirmAnInterruptedAttemptOrItsReplacement() {
        var previous = new MiningConfirmation();
        previous.observe(true, true, false);
        previous.interrupt();
        var current = new MiningConfirmation();
        previous.observe(true, false, false);
        current.observe(false, false, true);
        assertEquals(INTERRUPTED, previous.status());
        assertEquals(PENDING, current.status());
        assertTrue(current.canContinue());
    }
}
