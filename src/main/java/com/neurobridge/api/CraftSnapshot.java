package com.neurobridge.api;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.RandomAccess;

import static com.neurobridge.api.RecipeIngredients.*;

/** Only detached values cross into the search. Mutable grids belong to a single worker invocation. */
record CraftSnapshot(List<SlotItem> slots, List<Pattern> recipes, boolean tableOpen,
                     boolean tableAvailable, Boolean limited) {
    CraftSnapshot {
        slots = List.copyOf(slots);
        recipes = freeze(recipes);
    }

    // No second O(tag size) or O(catalog size) copy at the end of a slice.
    // The backing store never escapes. All ordinary caller-owned lists are still copied.
    static final class Buffer<E> extends AbstractList<E> implements RandomAccess {
        private final ArrayList<E> data;
        private boolean frozen;

        Buffer(int capacity) { data = new ArrayList<>(capacity); }

        void append(E value) {
            if (frozen) throw new IllegalStateException("Buffer already published");
            data.add(Objects.requireNonNull(value));
        }

        List<E> freeze() {
            frozen = true;
            return this;
        }

        @Override public E get(int index) { return data.get(index); }
        @Override public int size() { return data.size(); }
    }

    private static <E> List<E> freeze(List<E> values) {
        return values instanceof Buffer<E> buffer ? buffer.freeze() : List.copyOf(values);
    }

    record Cell(String tag, List<String> options) {
        static final Cell EMPTY = new Cell(null, List.of());

        Cell {
            options = freeze(options);
        }

        Ingredient describe() {
            List<String> items = options.stream().peek(ignored -> RecipeChainPlanner.checkInterrupted())
                    .distinct().sorted().toList();
            String reference = tag != null ? tag : items.isEmpty() ? "minecraft:air" : items.get(0);
            return new Ingredient(reference, tag != null, items);
        }
    }

    // Width zero is shapeless. Empty cells preserve offsets for shaped recipes.
    record Pattern(String id, String output, int count, int limit, boolean unlocked,
                   boolean small, boolean large, int width, List<Cell> cells) {
        Pattern {
            cells = freeze(cells);
        }

        RecipeEntry project(int size, Map<Cell, Ingredient> descriptions) {
            Ingredient[] grid = new Ingredient[size * size];
            for (int i = 0; i < cells.size(); i++) {
                Cell cell = cells.get(i);
                if (cell != Cell.EMPTY) {
                    grid[gridIndex(i, width == 0 ? size : width, size)] =
                            descriptions.computeIfAbsent(cell, Cell::describe);
                }
            }
            return new RecipeEntry(id, output, count, size, unlocked, grid, limit);
        }
    }

    ChainPlan plan(String item, int deficit) {
        List<RecipeEntry> small = new ArrayList<>();
        List<RecipeEntry> large = new ArrayList<>();
        Map<Cell, Ingredient> descriptions = new IdentityHashMap<>();
        // Preserve the original id order too: sort comparisons are charged by 6A.
        var ordered = new ArrayList<>(recipes);
        ordered.sort((a, b) -> {
            RecipeChainPlanner.checkInterrupted();
            return a.id().compareTo(b.id());
        });
        for (Pattern recipe : ordered) {
            RecipeChainPlanner.checkInterrupted();
            if (!tableOpen && recipe.small()) small.add(recipe.project(2, descriptions));
            if (recipe.large()) large.add(recipe.project(3, descriptions));
        }
        return RecipeIngredients.planChain(item, deficit, slots, small, large, tableAvailable, Boolean.TRUE.equals(limited));
    }
}
