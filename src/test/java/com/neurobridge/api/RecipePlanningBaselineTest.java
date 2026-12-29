package com.neurobridge.api;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static com.neurobridge.api.RecipeIngredients.*;
import static org.junit.jupiter.api.Assertions.*;

/** Compiles against 006ed2c as well. Compare Step arrays by content, including empty cells. */
class RecipePlanningBaselineTest {
    static Ingredient item(String name) {
        return new Ingredient(name, false, List.of(name));
    }

    static RecipeEntry recipe(String id, String output, Ingredient... cells) {
        return new RecipeEntry(id, output, 1, 2, true, java.util.Arrays.copyOf(cells, 4), 64);
    }

    static SlotItem slot(String item, int count) {
        return new SlotItem(item, count, 64);
    }

    static void check(ChainPlan actual, String reason, boolean table, Map<String, Integer> missing,
                      List<String> alternatives, Step... steps) {
        assertEquals(reason.isEmpty(), actual.ok());
        assertEquals(reason, actual.reason());
        assertEquals(table, actual.needsTable());
        assertEquals(missing, actual.missing());
        assertEquals(alternatives, actual.alternatives());
        assertEquals(steps.length, actual.steps().size());
        for (int i = 0; i < steps.length; i++) {
            Step step = actual.steps().get(i);
            assertEquals(steps[i].recipeId(), step.recipeId());
            assertEquals(steps[i].output(), step.output());
            assertArrayEquals(steps[i].grid(), step.grid());
        }
    }

    @Test void orderedSubcraftAndExactCellReassignmentAcrossBatches() {
        var tag = new Ingredient("wood", true, List.of("oak", "birch"));
        var part = new RecipeEntry("parts", "part", 2, 2, true,
                new Ingredient[]{tag, null, item("oak"), null}, 64);
        var end = recipe("finish", "end", null, item("part"));
        var result = planChain("end", 2, List.of(slot("oak", 1), slot("birch", 1)),
                List.of(end, part), List.of(), false, true);
        var finish = new Step("finish", "end", new String[]{"", "part", "", ""});
        check(result, "", false, Map.of(), List.of(),
                new Step("parts", "part", new String[]{"birch", "", "oak", ""}), finish, finish);
    }

    @Test void stableTagsUnlocksIdAndGridPreference() {
        var tag = new Ingredient("parts", true, List.of("z", "a"));
        var target = recipe("choose", "end", tag);
        var locked = new RecipeEntry("0", "z", 1, 2, false, recipe("0", "z", item("raw")).grid(), 64);
        var sources = List.of(target, recipe("a", "a", item("raw")), recipe("z2", "z", item("raw")),
                locked, recipe("z1", "z", item("raw")));
        var slots = List.of(slot("raw", 1));
        var direct = new RecipeEntry("table", "end", 1, 3, true,
                new Ingredient[]{null, null, null, null, item("raw"), null, null, null, null}, 64);
        for (boolean limited : List.of(true, false)) {
            check(planChain("end", 1, slots, sources, List.of(direct), true, limited), "", false,
                    Map.of(), List.of(), new Step("z1", "z", new String[]{"raw", "", "", ""}),
                    new Step("choose", "end", new String[]{"z", "", "", ""}));
        }
        check(planChain("end", 1, slots, List.of(target), List.of(direct), true, true), "", true,
                Map.of(), List.of(), new Step("table", "end", new String[]{"", "", "", "", "raw", "", "", "", ""}));
        check(planChain("end", 1, slots, List.of(target), List.of(direct), false, true),
                "need_crafting_table", true, Map.of(), List.of());
        check(planChain("z", 1, slots, List.of(locked), List.of(), false, true),
                "recipe_locked", false, Map.of(), List.of());
        check(planChain("z", 1, slots, List.of(locked), List.of(), false, false), "", false,
                Map.of(), List.of(), new Step("0", "z", new String[]{"raw", "", "", ""}));
    }

    @Test void rollbackAfterSubcraftConsumesTheOnlyRequiredRawItem() {
        var target = recipe("assemble", "end", item("part"), item("raw"));
        var bad = recipe("a", "part", item("raw"));
        var good = recipe("b", "part", item("other"));
        var slots = List.of(slot("raw", 1), slot("other", 1));
        check(planChain("end", 1, slots, List.of(target, bad, good), List.of(), false, false),
                "", false, Map.of(), List.of(), new Step("b", "part", new String[]{"other", "", "", ""}),
                new Step("assemble", "end", new String[]{"part", "raw", "", ""}));
        assertEquals(List.of(slot("raw", 1), slot("other", 1)), slots);
    }

    @Test void tableDeficitsWinWithDistinctAlternativesInEncounterOrder() {
        var wood = new Ingredient("wood", true, List.of("oak", "birch"));
        var fuel = new Ingredient("fuel", true, List.of("coal", "charcoal"));
        var table = new RecipeEntry("table", "end", 1, 3, true,
                new Ingredient[]{wood, fuel, wood, null, null, null, null, null, null}, 64);
        // The first wood cell consumes the oak. Fuel is the first unmet tag.
        check(planChain("end", 2, List.of(slot("oak", 1)), List.of(recipe("small", "end", item("x"))),
                List.of(table), false, false), "missing_materials", false,
                Map.of("#wood", 3, "#fuel", 2), List.of("#fuel", "#wood"));
    }

    @Test void spaceOutranksOversizeAndLaterSuccessOutranksBoth() {
        var full = new ArrayList<>(Collections.nCopies(36, slot("raw", 64)));
        full.set(0, slot("other", 1));
        var large = recipe("large", "end", item("raw"));
        var blocked = new RecipeEntry("a", "end", 257, 2, true, large.grid(), 512);
        var fits = new RecipeEntry("b", "end", 257, 2, true, recipe("b", "end", item("other")).grid(), 512);
        check(planChain("end", 257, full, List.of(large, blocked), List.of(), false, false),
                "no_space", false, Map.of(), List.of());
        check(planChain("end", 257, full, List.of(large, blocked, fits), List.of(), false, false),
                "", false, Map.of(), List.of(), new Step("b", "end", new String[]{"other", "", "", ""}));
    }
}
