package com.neurobridge.api;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import java.util.Set;

import static com.neurobridge.api.RecipeIngredients.*;

/** One instance per planChain call, including table fallback and deficit probes. */
final class RecipeChainPlanner {
    static final int DEFAULT_LIMIT = 131_072;
    private static final int MAX_CHAIN_DEPTH = 8;
    private static final int MAX_CHAIN_STEPS = 256;

    record Measurement(ChainPlan plan, long catalogReads, long indexed, int search, int diagnostics,
                       int searchNodes, int diagnosticNodes, int copies) {}

    private final String output;
    private final int need;
    private final boolean limited;
    private final VirtualInventory base;
    private int remaining;
    private long catalogReads, indexed;
    private int nodes, copies;
    private int diagnosticStart = -1, searchNodes;
    private boolean needsTable, spaceFailure, tooLarge, depthFailure;

    private RecipeChainPlanner(String output, int need, List<SlotItem> slots, boolean limited, int limit) {
        this.output = output;
        this.need = need;
        this.limited = limited;
        this.remaining = limit;
        this.base = new VirtualInventory(slots);
    }

    static Measurement run(String output, int need, List<SlotItem> slots, List<RecipeEntry> small,
                           List<RecipeEntry> large, boolean table, boolean limited, int limit) {
        if (limit < 0) throw new IllegalArgumentException("Negative search limit");
        if (need <= 0) return new Measurement(success(List.of(), false), 0, 0, 0, 0, 0, 0, 0);
        var planner = new RecipeChainPlanner(output, need, slots, limited, limit);
        return planner.plan(small, large, table, limit);
    }

    private Measurement plan(List<RecipeEntry> small, List<RecipeEntry> large, boolean table, int limit) {
        ChainPlan result;
        try {
            result = search(small, large, table);
        } catch (BudgetExceeded stop) {
            result = failure("search_budget_exhausted");
        }
        int diagnostic = diagnosticStart < 0 ? 0 : diagnosticStart - remaining;
        int primaryNodes = diagnosticStart < 0 ? nodes : searchNodes;
        return new Measurement(result, catalogReads, indexed, limit - remaining - diagnostic, diagnostic,
                primaryNodes, nodes - primaryNodes, copies);
    }

    // Only the outer boundary catches this. Never continue another branch after a denied charge.
    private static final class BudgetExceeded extends RuntimeException {
        BudgetExceeded() { super(null, null, false, false); }
    }

    static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException("Craft interrupted");
    }

    private void spend(int cost) {
        checkInterrupted();
        if (cost > remaining) throw new BudgetExceeded();
        remaining -= cost;
    }

    private static ChainPlan success(List<Step> steps, boolean table) {
        return new ChainPlan(true, "", List.copyOf(steps), Map.of(), table, List.of());
    }

    private ChainPlan failure(String reason) {
        return new ChainPlan(false, reason, List.of(), Map.of(), needsTable, List.of());
    }

    private ChainPlan search(List<RecipeEntry> small, List<RecipeEntry> large, boolean table) {
        Grid two = new Grid(small);
        List<Step> plan = two.tryTargets();
        if (plan != null) return success(plan, false);

        Grid three = new Grid(large);
        if (!two.hasOutput && !three.hasOutput) return failure("unsupported_recipe");
        if (!two.eligible && !three.eligible) return failure("recipe_locked");
        needsTable = !two.eligible;
        plan = three.tryTargets();
        if (plan != null) {
            needsTable = true;
            return table ? success(plan, true) : failure("need_crafting_table");
        }
        if (spaceFailure) return failure("no_space");
        if (tooLarge) return failure("plan_too_large");
        if (depthFailure) return failure("search_budget_exhausted");

        diagnosticStart = remaining;
        searchNodes = nodes;
        return (three.targets.isEmpty() ? two : three).bestDeficit();
    }

    private int batches(RecipeEntry recipe) {
        return 1 + (need - 1) / recipe.count();
    }

    private VirtualInventory copy(VirtualInventory inv) {
        spend(4);
        copies++;
        return inv.copy();
    }

    private record Ranked(RecipeEntry recipe, int score) {}

    private List<RecipeEntry> prioritize(List<RecipeEntry> recipes, Map<String, Integer> counts) {
        if (recipes.size() < 2) return recipes;
        List<Ranked> ranked = new ArrayList<>();
        for (RecipeEntry recipe : recipes) {
            spend(1);
            int score = 0;
            for (Ingredient ingredient : recipe.grid()) {
                spend(1);
                if (ingredient == null) continue;
                for (String item : ingredient.items()) {
                    spend(1);
                    if (counts.containsKey(item)) {
                        score++;
                        break;
                    }
                }
            }
            ranked.add(new Ranked(recipe, score));
        }
        ranked.sort((a, b) -> {
            spend(1);
            int order = Integer.compare(b.score(), a.score());
            if (order != 0) return order;
            if (a.recipe().unlocked() != b.recipe().unlocked()) return a.recipe().unlocked() ? -1 : 1;
            return a.recipe().id().compareTo(b.recipe().id());
        });
        spend(ranked.size());
        return ranked.stream().map(Ranked::recipe).toList();
    }

    // The existing matcher may revisit alternatives in augmenting paths and in record
    // hashing/equality for missing groups. Charge every read, without changing legacy match().
    private final class MeteredItems extends AbstractList<String> {
        private final List<String> items;

        MeteredItems(List<String> items) {
            if (items instanceof RandomAccess) {
                this.items = items;
            } else {
                this.items = new ArrayList<>();
                for (String item : items) {
                    spend(1);
                    this.items.add(item);
                }
            }
        }

        @Override public int size() { return items.size(); }
        @Override public String get(int index) {
            spend(1);
            return items.get(index);
        }
    }

    private Match assignment(Ingredient[] grid, Map<String, Integer> counts) {
        // Snapshot contract: at most nine cells. The matcher recurses through assigned cells.
        if (grid.length > 9) throw new IllegalArgumentException("Invalid crafting grid");
        Ingredient[] metered = new Ingredient[grid.length];
        for (int i = 0; i < grid.length; i++) {
            Ingredient ing = grid[i];
            if (ing != null) metered[i] = new Ingredient(ing.reference(), ing.tag(), new MeteredItems(ing.items()));
        }
        return match(metered, counts);
    }

    private final class Grid {
        final List<RecipeEntry> catalog;
        List<RecipeEntry> targets = new ArrayList<>();
        boolean hasOutput, eligible;
        Map<String, List<RecipeEntry>> index;

        Grid(List<RecipeEntry> catalog) {
            this.catalog = catalog;
            for (RecipeEntry recipe : catalog) {
                checkInterrupted();
                catalogReads++;
                if (!recipe.output().equals(output) || recipe.count() <= 0) continue;
                hasOutput = true;
                if (limited && !recipe.unlocked()) continue;
                eligible = true;
                if (batches(recipe) > MAX_CHAIN_STEPS) tooLarge = true;
                else targets.add(recipe);
            }
        }

        // Direct crafts never need an intermediate index. Build it at most once per grid.
        List<RecipeEntry> sources(String item) {
            if (index == null) {
                index = new HashMap<>();
                for (RecipeEntry recipe : catalog) {
                    checkInterrupted();
                    catalogReads++;
                    if (recipe.count() <= 0 || (limited && !recipe.unlocked())) continue;
                    indexed++;
                    index.computeIfAbsent(recipe.output(), ignored -> new ArrayList<>()).add(recipe);
                }
            }
            return index.getOrDefault(item, List.of());
        }

        List<Step> tryTargets() {
            if (targets.isEmpty()) return null;
            targets = prioritize(targets, base.counts());
            for (RecipeEntry target : targets) {
                spend(1);
                int batches = batches(target);
                VirtualInventory inv = copy(base);
                List<Step> steps = new ArrayList<>();
                var attempt = new Attempt();
                for (int i = 0; i < batches; i++) {
                    List<Step> batch = attempt.craft(target, inv, Set.of(output), 0, 0);
                    if (batch == null) {
                        spaceFailure |= attempt.noSpace;
                        depthFailure |= attempt.tooDeep;
                        break;
                    }
                    if (steps.size() + batch.size() > MAX_CHAIN_STEPS) {
                        tooLarge = true;
                        break;
                    }
                    spend(batch.size());
                    steps.addAll(batch);
                    if (i + 1 == batches) return steps;
                }
            }
            return null;
        }

        private final class Attempt {
            boolean noSpace, tooDeep;

            List<Step> craft(RecipeEntry recipe, VirtualInventory inv, Set<String> active, int depth, int frames) {
                spend(64);
                nodes++;
                // A continuation retries at the same dependency depth. Bound its stack too.
                if (depth > MAX_CHAIN_DEPTH || frames >= MAX_CHAIN_STEPS) {
                    tooDeep = true;
                    return null;
                }
                Map<String, Integer> counts = inv.counts();
                Match match = assignment(recipe.grid(), counts);
                if (match.missing().isEmpty()) {
                    if (!inv.consumeGrid(match.grid())) return null;
                    if (!inv.addOutput(recipe.output(), recipe.count(), recipe.maxOutputStack())) {
                        noSpace = true;
                        return null;
                    }
                    return List.of(new Step(recipe.id(), recipe.output(), match.grid()));
                }

                Missing missing = match.missing().get(0);
                for (Ingredient ing : recipe.grid()) {
                    if (ing == null || !ing.reference().equals(missing.reference()) || ing.tag() != missing.tag()) continue;
                    List<String> candidates = new ArrayList<>();
                    for (String item : ing.items()) {
                        spend(1);
                        if (!active.contains(item) && !sources(item).isEmpty()) candidates.add(item);
                    }
                    // Every remaining item has the same source bonus. Stable ties retain tag order.
                    candidates.sort((a, b) -> {
                        spend(1);
                        return Integer.compare(counts.getOrDefault(b, 0), counts.getOrDefault(a, 0));
                    });
                    for (String item : candidates) {
                        spend(1);
                        for (RecipeEntry source : prioritize(sources(item), counts)) {
                            VirtualInventory branch = copy(inv);
                            Set<String> path = new HashSet<>(active);
                            path.add(item);
                            List<Step> sub = craft(source, branch, path, depth + 1, frames + 1);
                            if (sub == null) continue;
                            List<Step> rest = craft(recipe, branch, active, depth, frames + 1);
                            if (rest == null) continue;
                            spend(4 + sub.size() + rest.size());
                            inv.replaceWith(branch);
                            List<Step> combined = new ArrayList<>(sub.size() + rest.size());
                            combined.addAll(sub);
                            combined.addAll(rest);
                            return combined;
                        }
                    }
                    break;
                }
                return null;
            }
        }

        ChainPlan bestDeficit() {
            int bestTotal = Integer.MAX_VALUE;
            ChainPlan best = null;
            for (RecipeEntry target : targets) {
                spend(1);
                int batches = batches(target);
                VirtualInventory inv = copy(base);
                Map<String, Integer> missing = new LinkedHashMap<>();
                Set<String> alternatives = new LinkedHashSet<>();
                int total = 0;
                for (int i = 0; i < batches; i++) {
                    spend(1);
                    for (Ingredient ing : target.grid()) {
                        spend(1);
                        if (ing == null || consume(ing, inv)) continue;
                        String key = ing.tag() ? "#" + ing.reference() : ing.reference();
                        if (ing.tag() && ing.items().size() > 1) alternatives.add(key);
                        if (!supply(ing, inv)) {
                            missing.merge(key, 1, Integer::sum);
                            total++;
                        }
                    }
                }
                if (total > 0 && total < bestTotal) {
                    spend(missing.size() + alternatives.size());
                    bestTotal = total;
                    best = new ChainPlan(false, "missing_materials", List.of(), Map.copyOf(missing),
                            needsTable, List.copyOf(alternatives));
                }
            }
            return best != null ? best : new ChainPlan(false, "missing_materials", List.of(),
                    Map.of(output, need), needsTable, List.of());
        }

        private boolean consume(Ingredient ingredient, VirtualInventory inv) {
            for (String item : ingredient.items()) {
                spend(4);
                if (inv.consumeOne(item)) return true;
            }
            return false;
        }

        private boolean supply(Ingredient ingredient, VirtualInventory inv) {
            for (String item : ingredient.items()) {
                spend(1);
                if (item.equals(output)) continue;
                List<RecipeEntry> choices = sources(item);
                if (choices.isEmpty()) continue;
                spend(4);
                for (RecipeEntry source : prioritize(choices, inv.counts())) {
                    VirtualInventory probe = copy(inv);
                    var attempt = new Attempt();
                    List<Step> made = attempt.craft(source, probe, Set.of(output, item), 1, 0);
                    if (made != null && probe.consumeOne(item)) {
                        spend(4);
                        inv.replaceWith(probe);
                        return true;
                    }
                }
            }
            return false;
        }
    }
}
