package com.neurobridge.combat;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RecoveryTest {
    @Test void lowHealthDoesNotReverseAtMeleeBoundary() {
        for (double d : new double[]{3.1,3.3,3.7,3.1}) {
            var threats=List.of(new CombatPolicy.Threat(1,"skeleton",d,false,false,true,true));
            var limits=CombatPolicy.Limits.defaults();
            assertEquals(CombatPolicy.Action.RETREAT,CombatPolicy.decide(threats,8,limits).action());
            assertEquals(CombatPolicy.Action.ENGAGE,CombatPolicy.decide(threats,20,limits).action());
        }
    }

    @Test void reserveMeatUntilUrgentAndPreferCookedFood() {
        assertEquals(-1,FoodChoice.score("minecraft:mutton",2,false,15,14,8));
        int raw=FoodChoice.score("minecraft:mutton",2,false,15,8,8);
        assertTrue(raw>0);
        assertTrue(FoodChoice.score("minecraft:mutton",2,false,6,20,8)>0);
        assertTrue(FoodChoice.score("minecraft:cooked_mutton",6,false,15,8,8)>raw);
        assertTrue(FoodChoice.score("minecraft:bread",5,false,15,20,8)>0);
        assertTrue(FoodChoice.score("minecraft:chicken",2,true,1,1,8)<0);
        assertEquals(-1,FoodChoice.score("minecraft:chicken",2,false,1,1,8));
        assertEquals(-1,FoodChoice.score("minecraft:chicken",2,false,6,8,8));
        assertEquals(-1,FoodChoice.score("minecraft:chicken",2,false,15,8,8));
        assertTrue(FoodChoice.score("minecraft:golden_apple",4,false,1,1,8)<0);
    }

    @Test void autonomousAutoEatSharesSafetyRulesWithCombatGuard() {
        // Ordinary food ranks by nutrition + saturation with a slight hotbar boost.
        double breadMain = FoodChoice.autoEatScore("minecraft:bread", 5, 0.6f, false, 12, 15, 20, 8);
        double breadHotbar = FoodChoice.autoEatScore("minecraft:bread", 5, 0.6f, false, 2, 15, 20, 8);
        double steakMain = FoodChoice.autoEatScore("minecraft:cooked_beef", 8, 0.8f, false, 12, 15, 20, 8);
        assertTrue(breadHotbar > breadMain);
        assertTrue(steakMain > breadHotbar);

        // Raw meat/fish is blocked outside emergency thresholds and ranked below any safe food inside them.
        assertEquals(-1.0, FoodChoice.autoEatScore("minecraft:beef", 3, 0.3f, false, 0, 15, 14, 8));
        assertEquals(-1.0, FoodChoice.autoEatScore("minecraft:salmon", 2, 0.1f, false, 0, 7, 8.1, 8));
        double rawEmergencyHotbar = FoodChoice.autoEatScore("minecraft:beef", 3, 0.3f, false, 0, 6, 20, 8);
        double rawEmergencyHealth = FoodChoice.autoEatScore("minecraft:beef", 3, 0.3f, false, 12, 15, 8, 8);
        double weakestSafeMain = FoodChoice.autoEatScore("minecraft:melon_slice", 1, 0.0f, false, 12, 6, 8, 8);
        assertTrue(rawEmergencyHotbar > 0);
        assertTrue(rawEmergencyHealth > 0);
        assertTrue(rawEmergencyHotbar > rawEmergencyHealth);
        assertTrue(weakestSafeMain > rawEmergencyHotbar, "safe food must always outrank emergency raw food");

        // Unconditional raw chicken ban even when effects == false and player is critical.
        assertEquals(-1.0, FoodChoice.autoEatScore("minecraft:chicken", 2, 0.3f, false, 0, 1, 1, 8));
        assertEquals(-1, FoodChoice.score("minecraft:chicken", 2, false, 1, 1, 8));
        assertEquals(FoodChoice.Eligibility.DISALLOWED, FoodChoice.eligibility("minecraft:chicken", 2, false, 1, 1, 8));

        // Reserved and harmful vanilla items are blocked in both modes even in an emergency.
        for (String blocked : List.of(
                "minecraft:golden_apple",
                "minecraft:enchanted_golden_apple",
                "minecraft:chorus_fruit",
                "minecraft:suspicious_stew",
                "minecraft:pufferfish",
                "minecraft:spider_eye",
                "minecraft:poisonous_potato",
                "minecraft:rotten_flesh")) {
            assertEquals(-1, FoodChoice.score(blocked, 4, false, 1, 1, 8), blocked);
            assertEquals(-1.0, FoodChoice.autoEatScore(blocked, 4, 0.6f, false, 0, 1, 1, 8), blocked);
        }

        // Effect-bearing food, non-positive nutrition, and null ID are excluded.
        assertEquals(-1, FoodChoice.score("minecraft:bread", 5, true, 1, 1, 8));
        assertEquals(-1.0, FoodChoice.autoEatScore("minecraft:bread", 5, 0.6f, true, 0, 1, 1, 8));
        assertEquals(-1.0, FoodChoice.autoEatScore("minecraft:bread", 0, 0.6f, false, 0, 1, 1, 8));
        assertEquals(-1.0, FoodChoice.autoEatScore(null, 5, 0.6f, false, 0, 1, 1, 8));

        // Modded items sharing vanilla paths are NOT matched by unqualified name.
        for (String modded : List.of("mod:chicken", "mod:rotten_flesh", "mod:golden_apple", "mod:mutton")) {
            assertEquals(FoodChoice.Eligibility.SAFE, FoodChoice.eligibility(modded, 4, false, 15, 20, 8), modded);
            assertTrue(FoodChoice.score(modded, 4, false, 15, 20, 8) > 0, modded);
            assertTrue(FoodChoice.autoEatScore(modded, 4, 0.5f, false, 0, 15, 20, 8) > 0, modded);
        }

        // No safe candidate returns -1 in both selectors.
        var onlyUnsafe = List.of(
                new Candidate(0, "minecraft:rotten_flesh", 4, 0.1f, false),
                new Candidate(1, "minecraft:chicken", 2, 0.3f, false),
                new Candidate(2, "minecraft:golden_apple", 4, 1.2f, false),
                new Candidate(3, "minecraft:bread", 5, 0.6f, true));
        assertEquals(-1, selectCombatSlot(onlyUnsafe, 1, 1, 8));
        assertEquals(-1, selectAutoEatSlot(onlyUnsafe, 1, 1, 8));

        // Deterministic tie handling: lower slot index wins in both modes.
        var tiedHotbar = List.of(
                new Candidate(2, "minecraft:bread", 5, 0.6f, false),
                new Candidate(5, "minecraft:bread", 5, 0.6f, false));
        assertEquals(2, selectCombatSlot(tiedHotbar, 10, 20, 8));
        assertEquals(2, selectAutoEatSlot(tiedHotbar, 10, 20, 8));

        // Emergency raw in hotbar loses to weakest safe food in main inventory.
        var mixedEmergency = List.of(
                new Candidate(0, "minecraft:beef", 3, 0.3f, false),
                new Candidate(12, "minecraft:melon_slice", 1, 0.0f, false));
        assertEquals(12, selectCombatSlot(mixedEmergency, 6, 8, 8));
        assertEquals(12, selectAutoEatSlot(mixedEmergency, 6, 8, 8));
    }

    private record Candidate(int slot, String id, int nutrition, float saturationModifier, boolean effects) {}

    private static int selectCombatSlot(List<Candidate> candidates, int hunger, double health, double critical) {
        int bestSlot = -1, bestScore = -1;
        for (Candidate c : candidates) {
            int s = FoodChoice.score(c.id(), c.nutrition(), c.effects(), hunger, health, critical);
            if (s > bestScore) { bestScore = s; bestSlot = c.slot(); }
        }
        return bestSlot;
    }

    private static int selectAutoEatSlot(List<Candidate> candidates, int hunger, double health, double critical) {
        int bestSlot = -1;
        double bestScore = -1.0;
        for (Candidate c : candidates) {
            double s = FoodChoice.autoEatScore(c.id(), c.nutrition(), c.saturationModifier(), c.effects(),
                    c.slot(), hunger, health, critical);
            if (s > bestScore) { bestScore = s; bestSlot = c.slot(); }
        }
        return bestSlot;
    }
}
