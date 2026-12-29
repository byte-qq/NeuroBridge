package com.neurobridge.api;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.neurobridge.api.CraftCapture.*;
import static com.neurobridge.api.CraftSnapshot.*;
import static com.neurobridge.api.RecipeIngredients.ChainPlan;
import static com.neurobridge.api.RecipeIngredients.SlotItem;

/** Deterministic fixtures for offline regression tests. */
public final class CraftBench {
    private CraftBench() {}

    record Input(String tag, String... ids) {}
    record Recipe(String id, boolean small, int width, boolean unlocked, String output, int count, Input... inputs) {}

    static final class BenchSource implements Source<Recipe, Input, String, String> {
        final List<Recipe> recipes;
        int enumerations, candidates, checks, expansions, options, serializations, outputs, pins, bookChecks;

        BenchSource(List<Recipe> recipes) {
            this.recipes = recipes;
        }

        @Override public List<Recipe> recipes() {
            enumerations++;
            return List.copyOf(recipes);
        }

        @Override public void pinUnlocks() {
            pins++;
        }

        @Override public Shape<Input> shape(Recipe recipe) {
            candidates++;
            return new Shape<>(recipe.small, true, recipe.width, List.of(recipe.inputs));
        }

        @Override public boolean vanilla(Input input) {
            checks++;
            return true;
        }

        @Override public boolean empty(Input input) {
            return input.ids.length == 0;
        }

        @Override public String[] expand(Input input) {
            expansions++;
            return input.ids;
        }

        @Override public String id(String stack) {
            options++;
            return stack;
        }

        @Override public String tag(Input input) {
            serializations++;
            return input.tag;
        }

        @Override public Output<String> output(Recipe r) {
            outputs++;
            return new Output<>(r.id, r.output, r.count, 64, r.unlocked);
        }

        boolean verifyUnlocks(CraftCapture<Recipe, Input, String, String> cursor) {
            return cursor.sameUnlocks(key -> {
                bookChecks++;
                return true;
            }, () -> true);
        }
    }

    record Scenario(String name, List<Recipe> recipes, List<SlotItem> slots, String target, int need) {}
    record Stats(int n, long p50, long p95, long max, double mean, boolean sparseTail) {}

    record DeterministicResult(int totalWork, int maxSliceWork, int yields, int pins, int publishChecks,
                               int enumerations, int candidates, int checks, int expansions, int options,
                               int serializations, int outputs, List<Pattern> patterns, ChainPlan plan) {}

    static DeterministicResult runDeterministic(Scenario scenario, boolean sliced) {
        BenchSource source = new BenchSource(scenario.recipes);
        CraftCapture<Recipe, Input, String, String> cursor = new CraftCapture<>(source);
        int totalWork = 0;
        int maxSlice = 0;
        int yields = 0;
        int tick = 0;
        int limit = sliced ? LIMIT : Integer.MAX_VALUE;
        while (true) {
            Slice slice = cursor.slice(tick++, () -> 0L, () -> true, limit);
            totalWork += slice.work();
            maxSlice = Math.max(maxSlice, slice.work());
            if (slice.state() == State.COMPLETE) break;
            if (slice.state() != State.MORE) throw new IllegalStateException("Unexpected state: " + slice.state());
            yields++;
        }
        List<Pattern> patterns = cursor.patterns();
        if (!source.verifyUnlocks(cursor)) throw new IllegalStateException("Unlock verification failed");
        ChainPlan plan = new CraftSnapshot(scenario.slots, patterns, false, true, false)
                .plan(scenario.target, scenario.need);
        return new DeterministicResult(totalWork, maxSlice, yields, source.pins, source.bookChecks,
                source.enumerations, source.candidates, source.checks, source.expansions, source.options,
                source.serializations, source.outputs, patterns, plan);
    }

    static List<Scenario> buildScenarios() {
        List<Scenario> list = new ArrayList<>();
        List<SlotItem> rawSlot = List.of(new SlotItem("minecraft:oak_log", 1, 64));

        // 1. Small single recipe
        list.add(new Scenario("small_1",
                List.of(new Recipe("minecraft:oak_planks", true, 0, true, "minecraft:oak_planks", 4,
                        new Input(null, "minecraft:oak_log"))),
                rawSlot, "minecraft:oak_planks", 4));

        // 2. Small chain catalog (16 recipes including log->planks->stick)
        List<Recipe> small16 = new ArrayList<>();
        small16.add(new Recipe("minecraft:oak_planks", true, 0, true, "minecraft:oak_planks", 4,
                new Input("minecraft:oak_logs", "minecraft:oak_log")));
        small16.add(new Recipe("minecraft:stick", true, 1, true, "minecraft:stick", 4,
                new Input("minecraft:planks", "minecraft:oak_planks"),
                new Input("minecraft:planks", "minecraft:oak_planks")));
        for (int i = 0; i < 14; i++) {
            small16.add(new Recipe("bench:filler_" + i, true, 0, true, "bench:out_" + i, 1,
                    new Input(null, "bench:in_" + i)));
        }
        list.add(new Scenario("small_16", small16, rawSlot, "minecraft:stick", 4));

        // 3. 1k distinct recipes
        list.add(new Scenario("distinct_1k", distinctRecipes(1_000), rawSlot, "minecraft:oak_planks", 4));

        // 4. 10k distinct recipes
        list.add(new Scenario("distinct_10k", distinctRecipes(10_000), rawSlot, "minecraft:oak_planks", 4));

        // 5. Large tag (8192 options)
        String[] tagOptions = new String[8_192];
        for (int i = 0; i < tagOptions.length - 1; i++) {
            tagOptions[i] = "bench:tag_item_" + i;
        }
        tagOptions[tagOptions.length - 1] = "minecraft:oak_log";
        list.add(new Scenario("large_tag_8192",
                List.of(new Recipe("bench:big_tag", true, 0, true, "minecraft:oak_planks", 4,
                        new Input("bench:huge_tag", tagOptions))),
                rawSlot, "minecraft:oak_planks", 4));

        // 6. 4096 recipes sharing the same Input instance (IdentityHashMap reuse)
        Input shared = new Input(null, "minecraft:oak_log");
        List<Recipe> shared4k = new ArrayList<>(4_096);
        for (int i = 0; i < 4_095; i++) {
            shared4k.add(new Recipe("bench:shared_" + i, true, 0, true, "bench:out_" + i, 1, shared));
        }
        shared4k.add(new Recipe("minecraft:oak_planks", true, 0, true, "minecraft:oak_planks", 4, shared));
        list.add(new Scenario("shared_4096", shared4k, rawSlot, "minecraft:oak_planks", 4));

        return list;
    }

    private static List<Recipe> distinctRecipes(int count) {
        List<Recipe> recipes = new ArrayList<>(count);
        for (int i = 0; i < count - 1; i++) {
            recipes.add(new Recipe("bench:r_" + i, true, 0, true, "bench:out_" + i, 1,
                    new Input(null, "bench:in_" + i)));
        }
        recipes.add(new Recipe("minecraft:oak_planks", true, 0, true, "minecraft:oak_planks", 4,
                new Input(null, "minecraft:oak_log")));
        return recipes;
    }

    static Stats summarize(long[] values) {
        int n = values.length;
        if (n == 0) return new Stats(0, 0, 0, 0, 0.0, true);
        long[] copy = Arrays.copyOf(values, n);
        Arrays.sort(copy);
        long sum = 0;
        for (long v : copy) sum += v;
        return new Stats(n, percentile(copy, 50), percentile(copy, 95), copy[n - 1],
                (double) sum / n, n < 20);
    }

    private static long percentile(long[] sorted, int pct) {
        int idx = (int) Math.ceil((pct / 100.0) * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, idx))];
    }
}
