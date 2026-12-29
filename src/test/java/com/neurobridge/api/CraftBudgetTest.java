package com.neurobridge.api;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.neurobridge.api.RecipeIngredients.*;

class CraftBudgetTest {
    private static RecipeEntry recipe(String input, String output, int yield) {
        return new RecipeEntry(input + "_to_" + output, output, yield, 2, true,
                new Ingredient[]{new Ingredient(input, false, List.of(input)), null, null, null}, 64);
    }

    private static ChainPlan plan(int target, RecipeEntry... recipes) {
        return planChain("end", target, Collections.nCopies(6, new SlotItem("raw", 64, 64)),
                List.of(recipes), List.of(), false, false);
    }

    @Test void stepLimitIsInclusiveAndCountsBatches() {
        var single = recipe("raw", "end", 1);
        for (int n : List.of(255, 256)) assertEquals(n, plan(n, single).steps().size());
        var large = plan(257, single);
        assertEquals("plan_too_large", large.reason());
        assertTrue(large.missing().isEmpty());
        var multi = recipe("raw", "end", 4);
        assertEquals(256, plan(1024, multi).steps().size());
        assertEquals("plan_too_large", plan(1025, multi).reason());
        assertTrue(plan(257, single, multi).ok());
    }

    @Test void intermediatesConsumeTheSameBudget() {
        var first = recipe("raw", "part", 1);
        var last = recipe("part", "end", 1);
        assertEquals(256, plan(128, first, last).steps().size());
        assertEquals("plan_too_large", plan(129, first, last).reason());
        assertEquals("missing_materials", plan(1, last).reason());
    }

    @Test void depthExhaustionDoesNotInventMissingMaterials() {
        var recipes = new ArrayList<RecipeEntry>();
        String from = "raw";
        for (int i = 0; i < 9; i++) {
            recipes.add(recipe(from, "part" + i, 1));
            from = "part" + i;
        }
        recipes.add(recipe(from, "end", 1));
        var result = plan(1, recipes.toArray(RecipeEntry[]::new));
        assertEquals("search_budget_exhausted", result.reason());
        assertTrue(result.missing().isEmpty());
    }
}
