package com.neurobridge.combat;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HuntPolicyTest {
    @Test void slider() {
        assertEquals(4, HuntPolicy.radius(0));
        assertEquals(18, HuntPolicy.radius(0.5));
        assertEquals(32, HuntPolicy.radius(1));
    }

    @Test void passiveRequiresOptInAndStillRespectsRadius() {
        assertFalse(HuntPolicy.accepts(false, false, 4, 8));
        assertTrue(HuntPolicy.accepts(false, true, 64, 8));
        assertTrue(HuntPolicy.accepts(true, false, 64, 8));
        assertFalse(HuntPolicy.accepts(true, true, 65, 8));
    }
}
