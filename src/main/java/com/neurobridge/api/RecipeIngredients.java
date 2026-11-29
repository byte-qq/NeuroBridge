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

    private RecipeIngredients() {}

    static int gridIndex(int index, int recipeWidth, int gridWidth) {
        return (index / recipeWidth) * gridWidth + index % recipeWidth;
    }

    static Match match(Ingredient[] ingredients, Map<String, Integer> available) {
        String[] assigned = new String[ingredients.length];
        for (int i = 0; i < ingredients.length; i++) {
            if (ingredients[i] != null) assign(i, ingredients, available, assigned, new HashSet<>());
        }

        Map<Ingredient, int[]> totals = new LinkedHashMap<>();
        for (int i = 0; i < ingredients.length; i++) {
            if (ingredients[i] == null) {
                assigned[i] = "";
                continue;
            }
            int[] counts = totals.computeIfAbsent(ingredients[i], ignored -> new int[2]);
            counts[0]++;
            if (assigned[i] != null) counts[1]++;
        }

        List<Missing> missing = new ArrayList<>();
        totals.forEach((ingredient, counts) -> {
            if (counts[0] > counts[1]) missing.add(new Missing(ingredient.reference(), ingredient.tag(), counts[0], counts[1]));
        });
        return new Match(assigned, List.copyOf(missing));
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
}
