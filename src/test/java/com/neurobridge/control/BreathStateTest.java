package com.neurobridge.control;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BreathStateTest {
    @Test void onlyLowSubmergedAirTriggersAndRecoveryRequiresEvidence() {
        var s = new BreathState();
        s.tick(false,0,300); assertFalse(s.active);
        s.tick(true,181,300); assertFalse(s.active);
        s.tick(true,180,300); assertTrue(s.active);
        for (int i=0;i<5;i++) s.tick(false,180,300);
        assertTrue(s.active);
        s.tick(false,184,300); s.tick(false,188,300);
        s.tick(true,187,300); assertTrue(s.active);
        s.tick(false,191,300); s.tick(false,195,300); s.tick(false,199,300);
        assertFalse(s.active); assertEquals("breathing_restored",s.reason);
    }
    @Test void manualWinsAndGuardRearms() {
        var s = new BreathState();
        s.tick(true,-2,300); s.manual();
        for (int i=0;i<40;i++) s.tick(true,0,300);
        assertFalse(s.active); assertEquals("manual_input",s.reason);
        s.tick(true,0,300); assertTrue(s.active);
    }
}
