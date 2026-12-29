package com.neurobridge.combat;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How the guard picks the direction it walks when it moves the player itself.
 */
class EscapeRouteTest {

    private static final double SAFE_FALL = 3.0;
    private static final double RISKY_FALL = 10.0;

    private static EscapeRoute.Candidate step(double yaw, boolean lethal, double drop) {
        return new EscapeRoute.Candidate(yaw, lethal, drop);
    }

    private static EscapeRoute.Candidate flat(double yaw) {
        return step(yaw, false, 0.0);
    }

    @Test
    void keepsRunningStraightAwayWhenNothingIsInTheWay() {
        List<EscapeRoute.Candidate> candidates = List.of(flat(0.0), flat(45.0), flat(-45.0));
        assertEquals(0, EscapeRoute.pick(candidates, SAFE_FALL, RISKY_FALL));
    }

    @Test
    void takesTheDiagonalWhenLavaIsDirectlyBehind() {
        List<EscapeRoute.Candidate> candidates = List.of(
                step(0.0, true, 0.0),
                flat(45.0),
                flat(-45.0));
        assertEquals(1, EscapeRoute.pick(candidates, SAFE_FALL, RISKY_FALL));
    }

    @Test
    void prefersAShortDropOverALongOneWhenNothingIsFlat() {
        List<EscapeRoute.Candidate> candidates = List.of(
                step(0.0, false, 8.0),
                step(45.0, false, 2.0),
                step(-45.0, false, 12.0));
        assertEquals(1, EscapeRoute.pick(candidates, SAFE_FALL, RISKY_FALL));
    }

    @Test
    void takesTheSmallestOfTheUnsafeDrops() {
        List<EscapeRoute.Candidate> candidates = List.of(
                step(0.0, false, 8.0),
                step(45.0, false, 6.0),
                step(-45.0, false, 9.5));
        assertEquals(1, EscapeRoute.pick(candidates, SAFE_FALL, RISKY_FALL));
    }

    @Test
    void refusesAFallItCannotSurvive() {
        // Every way out is deeper than the risky limit: standing still is the better bet.
        List<EscapeRoute.Candidate> candidates = List.of(
                step(0.0, false, 12.0),
                step(45.0, false, 20.0),
                step(-45.0, false, 15.0));
        assertEquals(-1, EscapeRoute.pick(candidates, SAFE_FALL, RISKY_FALL));
    }

    @Test
    void skipsAnUnknownLandingButTakesAMeasuredDropWithinTheRiskBudget() {
        var unknown = step(0.0, false, Double.POSITIVE_INFINITY);
        var measured = step(45.0, false, 6.0);
        assertEquals(1, EscapeRoute.pick(List.of(unknown, measured), SAFE_FALL, RISKY_FALL));
        assertEquals(-1, EscapeRoute.pick(List.of(unknown), SAFE_FALL, RISKY_FALL));
        assertFalse(EscapeRoute.acceptable(unknown, SAFE_FALL));
    }

    @Test
    void neverChoosesLavaOverAFall() {
        List<EscapeRoute.Candidate> candidates = List.of(
                step(0.0, true, 0.0),
                step(45.0, false, 9.0));
        assertEquals(1, EscapeRoute.pick(candidates, SAFE_FALL, RISKY_FALL));
    }

    @Test
    void returnsNoHeadingWhenEveryWayIsLava() {
        List<EscapeRoute.Candidate> candidates = List.of(
                step(0.0, true, 0.0),
                step(45.0, true, 0.0),
                step(-45.0, true, 0.0));
        assertEquals(-1, EscapeRoute.pick(candidates, SAFE_FALL, RISKY_FALL));
    }

    @Test
    void returnsNoHeadingForAnEmptyScan() {
        assertEquals(-1, EscapeRoute.pick(List.of(), SAFE_FALL, RISKY_FALL));
        assertEquals(-1, EscapeRoute.pick(null, SAFE_FALL, RISKY_FALL));
    }

    @Test
    void airOverACliffIsNotAcceptable() {
        assertFalse(EscapeRoute.acceptable(step(0.0, false, 4.0), SAFE_FALL));
        assertTrue(EscapeRoute.acceptable(step(0.0, false, 3.0), SAFE_FALL));
        assertFalse(EscapeRoute.acceptable(step(0.0, true, 0.0), SAFE_FALL));
    }

    @Test
    void riskyFallKeepsTheLandingInsideHalfTheHealth() {
        // Half of 20 health is 10 damage, which vanilla gives for a 13-block fall; the cap wins.
        assertEquals(10.0, EscapeRoute.riskyFall(20.0, 10.0), 1.0E-9);
        // At six health a fall may cost at most three, so six blocks.
        assertEquals(6.0, EscapeRoute.riskyFall(6.0, 10.0), 1.0E-9);
        assertEquals(4.0, EscapeRoute.riskyFall(2.0, 10.0), 1.0E-9);
        // The cap never raises what the health allows.
        assertEquals(13.0, EscapeRoute.riskyFall(20.0, 20.0), 1.0E-9);
        assertEquals(3.0, EscapeRoute.riskyFall(0.0, 10.0), 1.0E-9);
    }

    @Test
    void offsetsWrapAroundTheYawCircle() {
        assertEquals(-170.0F, EscapeRoute.offsetYaw(170.0F, 20.0D), 0.001F);
        assertEquals(170.0F, EscapeRoute.offsetYaw(-170.0F, -20.0D), 0.001F);
        assertEquals(0.0F, EscapeRoute.offsetYaw(180.0F, 180.0D), 0.001F);
    }

    @Test
    void yawZeroFacesPositiveZ() {
        assertEquals(0.0D, EscapeRoute.dirX(0.0F), 1.0E-9D);
        assertEquals(1.0D, EscapeRoute.dirZ(0.0F), 1.0E-9D);
        // A Minecraft yaw of -90 looks towards +X.
        assertEquals(1.0D, EscapeRoute.dirX(-90.0F), 1.0E-9D);
        assertEquals(0.0D, EscapeRoute.dirZ(-90.0F), 1.0E-9D);
    }
}
