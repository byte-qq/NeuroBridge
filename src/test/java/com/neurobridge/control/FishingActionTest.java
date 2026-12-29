package com.neurobridge.control;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FishingActionTest {
    @Test
    void distinguishesGoalMetForTargetedCatchPartialTimeoutAndCancellation() {
        assertTrue(FishingAction.isGoalMet(
                "minecraft:cod", 2, Map.of("minecraft:cod", 2), "target_reached", false));
        assertFalse(FishingAction.isGoalMet(
                "minecraft:cod", 2, Map.of("minecraft:cod", 1), "timeout", false));
        assertFalse(FishingAction.isGoalMet(
                "minecraft:cod", 2, Map.of("minecraft:salmon", 3), "timeout", false));
        assertFalse(FishingAction.isGoalMet(
                "minecraft:cod", 2, Map.of(), "timeout", false));
        assertFalse(FishingAction.isGoalMet(
                "minecraft:cod", 2, Map.of("minecraft:cod", 1), "cancelled", false));
        assertFalse(FishingAction.isGoalMet(
                "minecraft:cod", 2, Map.of("minecraft:cod", 1), "waiting", true));
    }

    @Test
    void handlesAnyItemCountAndTimedOnlyFishing() {
        assertTrue(FishingAction.isGoalMet(
                null, 3, Map.of("minecraft:cod", 2, "minecraft:salmon", 1), "target_reached", false));
        assertFalse(FishingAction.isGoalMet(
                null, 3, Map.of("minecraft:cod", 2), "timeout", false));

        assertTrue(FishingAction.isGoalMet(null, 0, Map.of(), "timeout", false));
        assertFalse(FishingAction.isGoalMet(null, 0, Map.of(), "cancelled", false));
        assertFalse(FishingAction.isGoalMet(null, 0, Map.of(), "rod_broken", false));
        assertFalse(FishingAction.isGoalMet(null, 0, Map.of(), "waiting", true));
    }
}
