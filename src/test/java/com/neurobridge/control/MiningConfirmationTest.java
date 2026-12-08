package com.neurobridge.control;

import org.junit.jupiter.api.Test;

import static com.neurobridge.control.MiningConfirmation.Status.CONFIRMED;
import static com.neurobridge.control.MiningConfirmation.Status.INTERRUPTED;
import static com.neurobridge.control.MiningConfirmation.Status.PENDING;
import static com.neurobridge.control.MiningConfirmation.Status.REJECTED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MiningConfirmationTest {
    @Test
    void continuesNormalMiningUntilTheClientPredictsAir() {
        var mining = new MiningConfirmation();
        mining.observe(false, false, true);
        assertTrue(mining.canContinue());

        mining.observe(true, true, false);
        assertEquals(PENDING, mining.status());
        assertFalse(mining.canContinue());

        mining.observe(true, false, false);
        assertEquals(CONFIRMED, mining.status());
        assertFalse(mining.canContinue());
    }

    @Test
    void aRevertedPredictionEndsTheAttemptWithoutRetryingTheBlock() {
        var mining = new MiningConfirmation();
        mining.observe(true, true, false);
        mining.observe(false, true, true);
        assertEquals(PENDING, mining.status());
        assertFalse(mining.canContinue());

        mining.observe(false, false, true);
        assertEquals(REJECTED, mining.status());
        assertFalse(mining.canContinue());
    }

    @Test
    void neverContinuesMiningAReplacementBlock() {
        var mining = new MiningConfirmation();
        mining.observe(false, false, false);
        assertEquals(REJECTED, mining.status());
        assertFalse(mining.canContinue());
    }

    @Test
    void interruptDoesNotReplaceAnAlreadyConfirmedResult() {
        var interrupted = new MiningConfirmation();
        interrupted.interrupt();
        interrupted.observe(true, false, false);
        assertEquals(INTERRUPTED, interrupted.status());

        var complete = new MiningConfirmation();
        complete.observe(true, false, false);
        complete.interrupt();
        assertEquals(CONFIRMED, complete.status());
    }
}
