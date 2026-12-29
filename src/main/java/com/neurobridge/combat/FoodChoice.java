package com.neurobridge.combat;

import java.util.Set;

/**
 * Shared autonomous food eligibility rules for both {@code CombatGuard} recovery and
 * {@code InventoryApi}/{@code PlayerApi.eatSmart} automatic selection.
 * Explicit slot or item requests in {@code PlayerApi.eatSmart} bypass this class.
 *
 * <p>Higher scores win; negative scores exclude the stack from autonomous eating.
 * Both callers use strict {@code >} comparisons, so ties favor the lower slot index.
 *
 * <p>Intended differences between autonomous modes:
 * <ul>
 *   <li>Combat recovery ({@link #score}): always scans slots 0..35, ranks safe food by
 *       {@code 2 + min(nutrition, 20 - hunger)}, and allows raw meat/fish only at
 *       {@code hunger <= 6 || health <= critical} with score {@code 1}.</li>
 *   <li>Auto-eat ({@link #autoEatScore}): scans slots 0..8 or 0..35 according to
 *       {@code includeMainInv}, ranks safe food by
 *       {@code 1 + nutrition + nutrition * saturationModifier * 2.0} plus {@code +0.25}
 *       for hotbar slots, and keeps emergency raw food strictly below all safe food
 *       ({@code 0.5} hotbar / {@code 0.25} main inventory) at the same emergency threshold.</li>
 * </ul>
 */
public final class FoodChoice {
    public static final int EMERGENCY_HUNGER = 6;
    private static final String RAW_CHICKEN = "minecraft:chicken";
    private static final Set<String> RAW = Set.of("minecraft:mutton", "minecraft:beef", "minecraft:porkchop",
            "minecraft:rabbit", "minecraft:cod", "minecraft:salmon");
    private static final Set<String> RESERVED = Set.of("minecraft:golden_apple", "minecraft:enchanted_golden_apple",
            "minecraft:chorus_fruit", "minecraft:suspicious_stew", "minecraft:pufferfish",
            "minecraft:spider_eye", "minecraft:poisonous_potato", "minecraft:rotten_flesh");

    public enum Eligibility {
        DISALLOWED,
        RAW_EMERGENCY,
        SAFE
    }

    private FoodChoice() {}

    /**
     * Classifies an item strictly by its full namespaced ID. Raw chicken is always disallowed
     * even when {@code effects == false}; modded items are never matched by unqualified path.
     */
    public static Eligibility eligibility(String id, int nutrition, boolean effects,
                                          int hunger, double health, double critical) {
        if (id == null || nutrition <= 0 || effects || RESERVED.contains(id) || RAW_CHICKEN.equals(id)) {
            return Eligibility.DISALLOWED;
        }
        if (RAW.contains(id)) {
            return hunger <= EMERGENCY_HUNGER || health <= critical
                    ? Eligibility.RAW_EMERGENCY
                    : Eligibility.DISALLOWED;
        }
        return Eligibility.SAFE;
    }

    /** CombatGuard recovery score: higher wins, {@code -1} excludes the stack. */
    public static int score(String id, int nutrition, boolean effects, int hunger, double health, double critical) {
        return switch (eligibility(id, nutrition, effects, hunger, health, critical)) {
            case DISALLOWED -> -1;
            case RAW_EMERGENCY -> 1;
            case SAFE -> 2 + Math.min(nutrition, 20 - hunger);
        };
    }

    /**
     * Auto-eat ({@code InventoryApi.findBestFoodSlot} / {@code PlayerApi.eatSmart}) score:
     * higher wins, {@code -1.0} excludes the stack. Safe food always outranks emergency raw food.
     */
    public static double autoEatScore(String id, int nutrition, float saturationModifier, boolean effects,
                                      int slot, int hunger, double health, double critical) {
        return switch (eligibility(id, nutrition, effects, hunger, health, critical)) {
            case DISALLOWED -> -1.0;
            case RAW_EMERGENCY -> slot < 9 ? 0.5 : 0.25;
            case SAFE -> 1.0 + nutrition + nutrition * saturationModifier * 2.0 + (slot < 9 ? 0.25 : 0.0);
        };
    }
}
