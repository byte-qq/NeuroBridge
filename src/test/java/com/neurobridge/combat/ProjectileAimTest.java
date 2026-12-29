package com.neurobridge.combat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProjectileAimTest {

    @Test
    void arrowFlyingStraightAtThePlayerIsIncoming() {
        // Moving +x, player is at +x from the arrow.
        assertTrue(ProjectileAim.incoming(1.0, 0.0, 0.0, 4.0, 0.0, 0.0));
    }

    @Test
    void arrowWithAGravityDropStillCountsAsIncoming() {
        assertTrue(ProjectileAim.incoming(1.0, -0.4, 0.0, 4.0, -1.2, 0.0));
    }

    @Test
    void arrowCrossingThePathIsNotIncoming() {
        assertFalse(ProjectileAim.incoming(1.0, 0.0, 0.0, 0.0, 0.0, 1.0));
    }

    @Test
    void arrowFlyingAwayIsNotIncoming() {
        assertFalse(ProjectileAim.incoming(1.0, 0.0, 0.0, -4.0, 0.0, 0.0));
    }

    @Test
    void stuckProjectileWithNoVelocityIsIgnored() {
        assertFalse(ProjectileAim.incoming(0.0, 0.0, 0.0, 3.0, 0.0, 0.0));
    }

    @Test
    void zeroDistanceIsIgnored() {
        assertFalse(ProjectileAim.incoming(1.0, 0.0, 0.0, 0.0, 0.0, 0.0));
    }
}
