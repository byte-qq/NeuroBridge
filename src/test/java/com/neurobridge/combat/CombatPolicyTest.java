package com.neurobridge.combat;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The combat rules that decide whether the guard fights, backs off or leaves the agent alone.
 */
class CombatPolicyTest {

    private static final CombatPolicy.Limits LIMITS = CombatPolicy.Limits.defaults();

    private static CombatPolicy.Threat mob(String type, double distance, boolean targeting) {
        return new CombatPolicy.Threat(1, type, distance, targeting, false, true, false);
    }

    private static CombatPolicy.Threat mob(int id, String type, double distance, boolean targeting) {
        return new CombatPolicy.Threat(id, type, distance, targeting, false, true, false);
    }

    private static CombatPolicy.Threat creeper(double distance, boolean targeting) {
        return new CombatPolicy.Threat(9, "creeper", distance, targeting, true, true, false);
    }

    @Test
    void nothingNearbyMeansIdle() {
        assertEquals(CombatPolicy.Action.IDLE, CombatPolicy.decide(List.of(), 20.0, LIMITS).action());
        assertNull(CombatPolicy.decide(List.of(), 20.0, LIMITS).target());
    }

    @Test
    void ignoresMobsThatAreNeitherTargetingNorClose() {
        CombatPolicy.Decision decision = CombatPolicy.decide(List.of(mob("zombie", 6.0, false)), 20.0, LIMITS);
        assertEquals(CombatPolicy.Action.IDLE, decision.action());
    }

    @Test
    void fightsAMobThatTargetsThePlayerInReach() {
        CombatPolicy.Decision decision = CombatPolicy.decide(List.of(mob("zombie", 3.0, true)), 20.0, LIMITS);
        assertEquals(CombatPolicy.Action.ENGAGE, decision.action());
        assertEquals("zombie", decision.target().type());
        assertTrue(decision.reason().startsWith("engaging"));
    }

    @Test
    void fightsAnAdjacentMobEvenIfItHasNoTarget() {
        // A mob that is already in reach is a threat regardless of what it is thinking.
        assertEquals(CombatPolicy.Action.ENGAGE,
                CombatPolicy.decide(List.of(mob("zombie", 2.5, false)), 20.0, LIMITS).action());
    }

    @Test
    void doesNotChaseAndDoesNotFightThroughWalls() {
        CombatPolicy.Threat behindWall = new CombatPolicy.Threat(1, "zombie", 3.0, true, false, false, false);
        assertEquals(CombatPolicy.Action.IDLE,
                CombatPolicy.decide(List.of(behindWall), 20.0, LIMITS).action());
        assertEquals(CombatPolicy.Action.IDLE,
                CombatPolicy.decide(List.of(mob("zombie", 4.4, true)), 20.0, LIMITS).action());
    }

    @Test
    void backsAwayFromACreeperBeforeItCanExplode() {
        CombatPolicy.Decision decision = CombatPolicy.decide(List.of(creeper(4.0, true)), 20.0, LIMITS);
        assertEquals(CombatPolicy.Action.RETREAT, decision.action());
        assertTrue(decision.reason().startsWith("creeper"));
    }

    @Test
    void distantCreeperIsNotYetAProblem() {
        assertEquals(CombatPolicy.Action.IDLE,
                CombatPolicy.decide(List.of(creeper(6.0, true)), 20.0, LIMITS).action());
    }

    @Test
    void lowHealthMeansRetreatNotHeroics() {
        CombatPolicy.Decision decision = CombatPolicy.decide(List.of(mob("zombie", 3.0, true)), 7.0, LIMITS);
        assertEquals(CombatPolicy.Action.RETREAT, decision.action());
        assertTrue(decision.reason().startsWith("health"));
    }

    @Test
    void crowdPlusBruisesMeansRetreat() {
        List<CombatPolicy.Threat> crowd = List.of(
                mob(1, "zombie", 2.5, true),
                mob(2, "skeleton", 3.0, true),
                mob(3, "zombie", 3.1, true));
        assertEquals(CombatPolicy.Action.RETREAT,
                CombatPolicy.decide(crowd, 15.0, LIMITS).action());
        // At full health the same crowd is a fight.
        assertEquals(CombatPolicy.Action.ENGAGE,
                CombatPolicy.decide(crowd, 20.0, LIMITS).action());
    }

    @Test
    void picksTheNearestReachableThreat() {
        List<CombatPolicy.Threat> threats = List.of(
                mob(1, "zombie", 3.0, true),
                mob(2, "skeleton", 2.0, true));
        CombatPolicy.Decision decision = CombatPolicy.decide(threats, 20.0, LIMITS);
        assertEquals(CombatPolicy.Action.ENGAGE, decision.action());
        assertEquals(2, decision.target().id());
    }

    @Test
    void reasonsAreShortEnoughForAnEventLog() {
        String reason = CombatPolicy.decide(List.of(mob("zombie", 3.0, true)), 20.0, LIMITS).reason();
        assertTrue(reason.length() < 60, reason);
    }

    @Test
    void walksTowardsAShooterThatIsTargetingFromAcrossTheRoom() {
        CombatPolicy.Threat skeleton = new CombatPolicy.Threat(4, "skeleton", 9.0, true, false, true, true);
        CombatPolicy.Decision decision = CombatPolicy.decide(List.of(skeleton), 20.0, LIMITS);
        assertEquals(CombatPolicy.Action.ENGAGE, decision.action());
        assertTrue(decision.reason().startsWith("approaching"));
    }

    @Test
    void doesNotWalkTowardsAMeleeMobOutOfReach() {
        CombatPolicy.Threat zombie = new CombatPolicy.Threat(5, "zombie", 9.0, true, false, true, false);
        assertEquals(CombatPolicy.Action.IDLE,
                CombatPolicy.decide(List.of(zombie), 20.0, LIMITS).action());
    }

    @Test
    void doesNotWalkTowardsAShooterPastTheApproachRadius() {
        CombatPolicy.Threat skeleton = new CombatPolicy.Threat(6, "skeleton", 14.0, true, false, true, true);
        assertEquals(CombatPolicy.Action.IDLE,
                CombatPolicy.decide(List.of(skeleton), 20.0, LIMITS).action());
    }

    @Test
    void walksTowardsAShooterEvenBeforeItAcquiresATarget() {
        // A skeleton that can see the player will start shooting; the guard should not wait
        // for getTarget() to flip, which is what a longer approach radius exposed.
        CombatPolicy.Threat skeleton = new CombatPolicy.Threat(7, "skeleton", 9.0, false, false, true, true);
        CombatPolicy.Decision decision = CombatPolicy.decide(List.of(skeleton), 20.0, LIMITS);
        assertEquals(CombatPolicy.Action.ENGAGE, decision.action());
        assertTrue(decision.reason().startsWith("approaching"));
    }

    @Test
    void doesNotWalkTowardsAShooterWithoutLineOfSight() {
        CombatPolicy.Threat behindWall = new CombatPolicy.Threat(8, "skeleton", 6.0, true, false, false, true);
        assertEquals(CombatPolicy.Action.IDLE,
                CombatPolicy.decide(List.of(behindWall), 20.0, LIMITS).action());
    }

    @Test
    void walksTowardsAShooterWhileAMeleeMobIsAlsoInSight() {
        // The scan returns everything inside the approach radius, so a visible zombie must not
        // mask the skeleton behind it and leave the player standing in the open.
        List<CombatPolicy.Threat> threats = List.of(
                new CombatPolicy.Threat(11, "zombie", 5.0, false, false, true, false),
                new CombatPolicy.Threat(12, "skeleton", 9.0, false, false, true, true));
        CombatPolicy.Decision decision = CombatPolicy.decide(threats, 20.0, LIMITS);
        assertEquals(CombatPolicy.Action.ENGAGE, decision.action());
        assertEquals(12, decision.target().id());
        assertTrue(decision.reason().startsWith("approaching"));
    }

    @Test
    void approachesTheNearestShooterWhenSeveralAreVisible() {
        List<CombatPolicy.Threat> threats = List.of(
                new CombatPolicy.Threat(21, "skeleton", 10.5, false, false, true, true),
                new CombatPolicy.Threat(22, "pillager", 7.5, false, false, true, true));
        assertEquals(22, CombatPolicy.decide(threats, 20.0, LIMITS).target().id());
    }
}