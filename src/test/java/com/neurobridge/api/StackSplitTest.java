package com.neurobridge.api;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StackSplitTest {
    @Test
    void movesThirtyTwoOfFortyEightWithAtMostEightClicks() {
        List<StackSplit.Step> plan = StackSplit.plan(48, 5, 59, 32);
        check(plan, 48, 5, 64, 32);
        assertTrue(plan.size() <= 8, "clicks: " + plan.size());
    }

    @Test
    void usesOneSplitAndOnePlacementForHalfOfAnOddStack() {
        List<StackSplit.Step> plan = StackSplit.plan(63, 0, 64, 32);
        check(plan, 63, 0, 64, 32);
        assertEquals(2, plan.size());
    }

    @Test
    void movesTheExactAmountIntoEmptyAndNearlyFullSlots() {
        for (int source : new int[]{1, 2, 5, 16, 33, 48, 64}) {
            for (int destination : new int[]{0, 7, 31, 62, 63}) {
                int room = 64 - destination;
                for (int amount = 1; amount <= Math.min(source, room); amount++) {
                    check(StackSplit.plan(source, destination, room, amount), source, destination, 64, amount);
                }
            }
        }
    }

    private static void check(List<StackSplit.Step> plan, int source, int destination, int capacity, int amount) {
        int[] count = {source, destination};
        int cursor = 0;
        for (StackSplit.Step step : plan) {
            assertEquals(new StackSplit.State(count[0], count[1], cursor), step.before());
            int index = step.click().source ? 0 : 1;
            boolean right = step.click().button == 1;
            if (cursor == 0) {
                cursor = right ? (count[index] + 1) / 2 : count[index];
                count[index] -= cursor;
            } else {
                int placed = Math.min(capacity - count[index], right ? 1 : cursor);
                count[index] += placed;
                cursor -= placed;
            }
            assertTrue(count[1] >= destination && count[1] <= destination + amount);
        }
        assertEquals(source - amount, count[0]);
        assertEquals(destination + amount, count[1]);
        assertEquals(0, cursor);
    }
}
