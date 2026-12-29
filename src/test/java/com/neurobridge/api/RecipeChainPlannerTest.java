package com.neurobridge.api;

import org.junit.jupiter.api.Test;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;

import static com.neurobridge.api.RecipeChainPlanner.*;
import static com.neurobridge.api.RecipeIngredients.*;
import static com.neurobridge.api.RecipePlanningBaselineTest.*;
import static org.junit.jupiter.api.Assertions.*;

class RecipeChainPlannerTest {
    private static Measurement measure(int need, List<RecipeEntry> small, List<RecipeEntry> large, int limit) {
        return run("end", need, List.of(slot("raw", 2)), small, large, true, false, limit);
    }

    private static void exhausted(Measurement result, boolean table, int limit) {
        check(result.plan(), "search_budget_exhausted", table, Map.of(), List.of());
        assertTrue(result.search() + result.diagnostics() <= limit);
    }

    @Test void exactBoundaryIsInclusiveAndIndependentOnEveryCall() {
        var recipes = List.of(recipe("make", "end", item("raw")));
        int cost = measure(2, recipes, List.of(), DEFAULT_LIMIT).search();
        for (int i = 0; i < 3; i++) {
            var shortByOne = measure(2, recipes, List.of(), cost - 1);
            exhausted(shortByOne, false, cost - 1);
            assertEquals(2, shortByOne.searchNodes());
            assertEquals(0, shortByOne.diagnostics());
            var exact = measure(2, recipes, List.of(), cost);
            assertEquals(cost, exact.search());
            var step = new Step("make", "end", new String[]{"raw", "", "", ""});
            check(exact.plan(), "", false, Map.of(), List.of(), step, step);
        }
    }

    @Test void gridFallbackSharesTheRemainderAndCannotReturnAnEarlierFailure() {
        var small = List.of(recipe("small", "end", item("none")));
        var large = List.of(new RecipeEntry("table", "end", 1, 3, true,
                new Ingredient[]{item("raw"), null, null, null, null, null, null, null, null}, 64));
        int single = measure(1, List.of(), large, DEFAULT_LIMIT).search();
        exhausted(measure(1, List.of(), large, single - 1), true, single - 1);
        var both = measure(1, small, large, DEFAULT_LIMIT);
        assertTrue(both.plan().ok() && both.plan().needsTable());
        assertEquals(2, both.searchNodes());
        assertTrue(both.search() > single);
        exhausted(measure(1, small, large, single), false, single);
        var full = Collections.nCopies(36, slot("raw", 2));
        var blocked = List.of(recipe("blocked", "end", item("raw")));
        exhausted(run("end", 1, full, blocked, large, true, false, single), false, single);
    }

    @Test void manyCompetingOutputsAndALateFeasibleTarget() {
        var recipes = new ArrayList<RecipeEntry>();
        recipes.add(recipe("z", "end", item("raw")));
        for (int i = 0; i < 300; i++) recipes.add(recipe("a" + i, "end", item("raw"), item("absent")));
        var result = measure(1, recipes, List.of(), DEFAULT_LIMIT);
        check(result.plan(), "", false, Map.of(), List.of(), new Step("z", "end", new String[]{"raw", "", "", ""}));
        assertEquals(301, result.searchNodes());
        assertEquals(301, result.copies());
        assertEquals(recipes.size(), result.indexed());
        exhausted(measure(1, recipes, List.of(), result.search() - 1), false, result.search() - 1);
        var rankingOnly = measure(1, recipes, List.of(), 200);
        exhausted(rankingOnly, false, 200);
        assertEquals(0, rankingOnly.searchNodes());
        assertEquals(0, rankingOnly.indexed());
    }

    private static final class WideTag extends AbstractList<String> implements RandomAccess {
        int reads;
        boolean available;
        @Override public int size() { return 1_000_000; }
        @Override public String get(int index) {
            if (++reads > 100) throw new AssertionError("unmetered tag traversal");
            return available && index == 0 ? "raw" : "missing";
        }
    }

    @Test void wideTagIsBoundedEvenAfterAnImmediateMatchAndDuringRanking() {
        for (int n : List.of(1, 2)) {
            var wide = new WideTag();
            wide.available = n == 1;
            var target = recipe("tag", "end", new Ingredient("items", true, wide));
            var result = measure(1, Collections.nCopies(n, target), List.of(), 100);
            exhausted(result, false, 100);
            assertEquals(n == 1 ? 1 : 0, result.searchNodes());
            assertTrue(wide.reads > 0 && wide.reads <= 100);
            assertEquals(0, result.diagnostics());
        }
    }

    @Test void cyclicTagAndDiagnosticProbesShareOneIndexAndBudget() {
        var tag = new Ingredient("loop", true, List.of("end", "part", "other"));
        var recipes = List.of(recipe("target", "end", tag), recipe("cycle", "part", item("end")));
        var result = measure(20, recipes, List.of(), DEFAULT_LIMIT);
        check(result.plan(), "missing_materials", false, Map.of("#loop", 20), List.of("#loop"));
        assertEquals(2, result.searchNodes());
        assertEquals(20, result.diagnosticNodes());
        assertEquals(recipes.size(), result.indexed());
        assertEquals(2L * recipes.size(), result.catalogReads());
        assertTrue(result.diagnostics() > result.search());
        int cost = result.search() + result.diagnostics();
        assertEquals(result, measure(20, recipes, List.of(), cost));
        exhausted(measure(20, recipes, List.of(), cost - 1), false, cost - 1);
        var partial = measure(20, recipes, List.of(), result.search() + 200);
        exhausted(partial, false, result.search() + 200);
        assertTrue(partial.diagnosticNodes() > 0 && partial.diagnosticNodes() < 20);
    }

    @Test void diagnosticCannotLeakAnEarlierBestDeficit() {
        var recipes = List.of(recipe("a", "end", item("x")), recipe("b", "end", item("y"), item("z")));
        var result = measure(10, recipes, List.of(), DEFAULT_LIMIT);
        check(result.plan(), "missing_materials", false, Map.of("x", 10), List.of());
        int limit = result.search() + result.diagnostics() - 1;
        exhausted(measure(10, recipes, List.of(), limit), false, limit);
    }

    @Test void veryLargeBatchArithmeticAndDefinitiveResultsWithoutSearch() {
        var target = recipe("tiny", "end", item("raw"));
        var huge = new RecipeEntry("huge", "end", Integer.MAX_VALUE, 2, true, target.grid(), Integer.MAX_VALUE);
        var locked = new RecipeEntry("locked", "end", 1, 2, false, target.grid(), 1);
        check(measure(Integer.MAX_VALUE, List.of(target), List.of(), 0).plan(),
                "plan_too_large", false, Map.of(), List.of());
        check(measure(Integer.MAX_VALUE, List.of(target, huge), List.of(), DEFAULT_LIMIT).plan(),
                "", false, Map.of(), List.of(), new Step("huge", "end", new String[]{"raw", "", "", ""}));
        check(measure(0, List.of(target), List.of(), 0).plan(), "", false, Map.of(), List.of());
        check(measure(1, List.of(), List.of(), 0).plan(), "unsupported_recipe", false, Map.of(), List.of());
        check(run("end", 1, List.of(), List.of(locked), List.of(), true, true, 0).plan(),
                "recipe_locked", false, Map.of(), List.of());
        assertTrue(planChain("end", 1, Collections.nCopies(2, slot("raw", Integer.MAX_VALUE)),
                List.of(target), List.of(), false, false).ok());
    }

    @Test void unrelatedCatalogIsOnlyScannedForTargetsAndLaterGridIsSkipped() {
        var small = new ArrayList<>(Collections.nCopies(20_000, recipe("other", "other", item("x"))));
        var direct = recipe("direct", "end", item("raw"));
        small.add(direct);
        var minimal = measure(1, List.of(direct), List.of(), DEFAULT_LIMIT);
        var result = measure(1, small, small, minimal.search());
        assertEquals(small.size(), result.catalogReads());
        assertEquals(0, result.indexed());
        assertEquals(minimal.search(), result.search());
        assertTrue(result.plan().ok());
    }

    @Test void partialBatchFailureLeavesTheNextTargetItsOriginalSupplies() {
        var first = recipe("a", "end", item("raw"), item("raw"));
        var next = recipe("b", "end", item("raw"));
        var step = new Step("b", "end", new String[]{"raw", "", "", ""});
        check(measure(2, List.of(first, next), List.of(), DEFAULT_LIMIT).plan(),
                "", false, Map.of(), List.of(), step, step);
    }

    /** Extra new-only counters for the standalone fixture, outside the timed samples. */
    public static void main(String[] args) {
        RecipePlanningFixture.scenarios(input -> {
            var m = run("end", input.need(), input.slots(), input.recipes(), List.of(), false, false, DEFAULT_LIMIT);
            System.out.printf("%s catalog=%d indexed=%d search=%d diagnostic=%d nodes=%d/%d copies=%d%n",
                    input.name(), m.catalogReads(), m.indexed(), m.search(), m.diagnostics(), m.searchNodes(),
                    m.diagnosticNodes(), m.copies());
        });
    }
}
