package com.neurobridge.api;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class RecipeIngredients {
    record Ingredient(String reference, boolean tag, List<String> items) {}
    record Missing(String reference, boolean tag, int need, int have) {}
    record Match(String[] grid, List<Missing> missing) {}
    record Recipe(String id, String output, int count, Ingredient[] grid) {}
    record Step(String recipeId, String output, String[] grid) {}

    record RecipeEntry(String id, String output, int count, int size, boolean unlocked, Ingredient[] grid, int maxOutputStack) {
        Recipe toRecipe() {
            return new Recipe(id, output, count, grid);
        }
    }

    record SlotItem(String id, int count, int maxStack) {
        static final SlotItem EMPTY = new SlotItem("", 0, 64);
    }

    record ChainPlan(boolean ok, String reason, List<Step> steps, Map<String, Integer> missing,
                     boolean needsTable, List<String> alternatives) {}

    private record Simulation(Map<String, Integer> supplies, List<Step> steps) {}

    private RecipeIngredients() {}

    static int gridIndex(int index, int recipeWidth, int gridWidth) {
        return (index / recipeWidth) * gridWidth + index % recipeWidth;
    }

    static Match match(Ingredient[] ingredients, Map<String, Integer> available) {
        String[] assigned = new String[ingredients.length];
        for (int i = 0; i < ingredients.length; i++) {
            if (ingredients[i] != null) assign(i, ingredients, available, assigned, new HashSet<>());
        }

        boolean[] supplied = new boolean[ingredients.length];
        for (int i = 0; i < ingredients.length; i++) {
            if (ingredients[i] == null) assigned[i] = "";
            supplied[i] = assigned[i] != null;
        }
        return new Match(assigned, missing(ingredients, supplied));
    }

    static List<Missing> missing(Ingredient[] ingredients, boolean[] supplied) {
        Map<Ingredient, int[]> totals = new LinkedHashMap<>();
        for (int i = 0; i < ingredients.length; i++) {
            if (ingredients[i] == null) continue;
            int[] counts = totals.computeIfAbsent(ingredients[i], ignored -> new int[2]);
            counts[0]++;
            if (supplied[i]) counts[1]++;
        }

        List<Missing> missing = new ArrayList<>();
        totals.forEach((ingredient, counts) -> {
            if (counts[0] > counts[1]) missing.add(new Missing(ingredient.reference(), ingredient.tag(), counts[0], counts[1]));
        });
        return List.copyOf(missing);
    }

    private static boolean assign(int cell, Ingredient[] ingredients, Map<String, Integer> available,
                                  String[] assigned, Set<String> visited) {
        for (String item : ingredients[cell].items()) {
            int count = available.getOrDefault(item, 0);
            if (count == 0 || !visited.add(item)) continue;
            for (String other : assigned) {
                if (item.equals(other)) count--;
            }
            if (count > 0) {
                assigned[cell] = item;
                return true;
            }
            for (int i = 0; i < assigned.length; i++) {
                if (item.equals(assigned[i]) && assign(i, ingredients, available, assigned, visited)) {
                    assigned[cell] = item;
                    return true;
                }
            }
        }
        return false;
    }

    static List<Step> plan(List<Recipe> targets, Map<String, Integer> available,
                           Map<String, List<Recipe>> intermediates) {
        PlanSearch search = new PlanSearch(intermediates);
        for (Recipe target : targets) {
            Simulation feasible = search.complete(target, available, Set.of(target.output()), 16);
            if (feasible != null) return feasible.steps();
        }
        return List.of();
    }

    private static final class PlanSearch {
        private final Map<String, List<Recipe>> intermediates;
        private int searchesRemaining = 256;

        PlanSearch(Map<String, List<Recipe>> intermediates) {
            this.intermediates = intermediates;
        }

        Simulation complete(Recipe recipe, Map<String, Integer> supplies, Set<String> active, int stepsLeft) {
            if (stepsLeft < 1 || searchesRemaining-- <= 0) return null;
            Match assignment = match(recipe.grid(), supplies);
            if (assignment.missing().isEmpty()) {
                Map<String, Integer> remaining = new java.util.HashMap<>(supplies);
                for (String item : assignment.grid()) {
                    if (!item.isEmpty()) remaining.computeIfPresent(item, (id, count) -> count == 1 ? null : count - 1);
                }
                remaining.merge(recipe.output(), recipe.count(), Integer::sum);
                return new Simulation(remaining, List.of(new Step(recipe.id(), recipe.output(), assignment.grid())));
            }

            Missing missing = assignment.missing().get(0);
            for (Ingredient ingredient : recipe.grid()) {
                if (ingredient == null || !ingredient.reference().equals(missing.reference()) || ingredient.tag() != missing.tag()) continue;
                for (String item : ingredient.items()) {
                    if (active.contains(item)) continue;
                    for (Recipe source : intermediates.getOrDefault(item, List.of())) {
                        Set<String> dependencyPath = new HashSet<>(active);
                        dependencyPath.add(item);
                        Simulation supplied = complete(source, supplies, dependencyPath, stepsLeft - 1);
                        if (supplied == null) continue;
                        Simulation finished = complete(recipe, supplied.supplies(), active, stepsLeft - supplied.steps().size());
                        if (finished != null) {
                            List<Step> order = new ArrayList<>(supplied.steps());
                            order.addAll(finished.steps());
                            return new Simulation(finished.supplies(), order);
                        }
                    }
                }
                break;
            }
            return null;
        }
    }

    static ChainPlan planChain(String targetOutput, int needCount, List<SlotItem> inventorySlots,
                               List<RecipeEntry> recipes2x2, List<RecipeEntry> recipes3x3,
                               boolean tableAvailable, boolean limitedCrafting) {
        return RecipeChainPlanner.run(targetOutput, needCount, inventorySlots, recipes2x2, recipes3x3,
                tableAvailable, limitedCrafting, RecipeChainPlanner.DEFAULT_LIMIT).plan();
    }

    static final class VirtualInventory {
        private final List<SlotItem> slots;

        VirtualInventory(List<SlotItem> initial) {
            this.slots = new ArrayList<>(36);
            for (int i = 0; i < 36; i++) {
                SlotItem item = i < initial.size() && initial.get(i) != null ? initial.get(i) : SlotItem.EMPTY;
                this.slots.add(item);
            }
        }

        VirtualInventory copy() {
            return new VirtualInventory(slots);
        }

        void replaceWith(VirtualInventory other) {
            slots.clear();
            slots.addAll(other.slots);
        }

        Map<String, Integer> counts() {
            Map<String, Integer> map = new LinkedHashMap<>();
            for (SlotItem slot : slots) {
                if (slot.count() > 0 && !slot.id().isEmpty()) {
                    map.merge(slot.id(), slot.count(), (a, b) -> (int) Math.min(Integer.MAX_VALUE, (long) a + b));
                }
            }
            return map;
        }

        boolean consumeOne(String itemId) {
            int bestIdx = -1;
            int smallest = Integer.MAX_VALUE;
            for (int i = 0; i < slots.size(); i++) {
                SlotItem s = slots.get(i);
                if (s.count() > 0 && s.id().equals(itemId) && (bestIdx < 0 || s.count() < smallest)) {
                    smallest = s.count();
                    bestIdx = i;
                }
            }
            if (bestIdx < 0) return false;
            SlotItem s = slots.get(bestIdx);
            slots.set(bestIdx, s.count() == 1 ? SlotItem.EMPTY : new SlotItem(s.id(), s.count() - 1, s.maxStack()));
            return true;
        }

        boolean consumeGrid(String[] grid) {
            VirtualInventory checkpoint = copy();
            for (String item : grid) {
                if (item == null || item.isEmpty()) continue;
                if (!consumeOne(item)) {
                    replaceWith(checkpoint);
                    return false;
                }
            }
            return true;
        }

        boolean addOutput(String itemId, int amount, int maxStack) {
            int cap = Math.max(1, maxStack);
            int left = amount;
            VirtualInventory checkpoint = copy();
            for (int i = 0; i < slots.size() && left > 0; i++) {
                SlotItem s = slots.get(i);
                if (s.count() > 0 && s.id().equals(itemId) && s.count() < cap) {
                    int add = Math.min(left, cap - s.count());
                    slots.set(i, new SlotItem(itemId, s.count() + add, cap));
                    left -= add;
                }
            }
            for (int i = 0; i < slots.size() && left > 0; i++) {
                SlotItem s = slots.get(i);
                if (s.count() == 0 || s.id().isEmpty()) {
                    int add = Math.min(left, cap);
                    slots.set(i, new SlotItem(itemId, add, cap));
                    left -= add;
                }
            }
            if (left > 0) {
                replaceWith(checkpoint);
                return false;
            }
            return true;
        }
    }
}
