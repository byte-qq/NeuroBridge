package com.neurobridge.api;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.RandomAccess;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static com.neurobridge.api.RecipeIngredients.*;

/** Standalone synthetic inputs. Compile unchanged against each revision. */
final class RecipePlanningFixture {
    record Input(String name, int need, List<SlotItem> slots, List<RecipeEntry> recipes) {
        ChainPlan plan() {
            return planChain("end", need, slots, recipes, List.of(), false, false);
        }
    }

    private static final class Reads {
        long catalog, search, diagnostic;
        final StackWalker walker = StackWalker.getInstance();

        void alternative() {
            // Only instrument the counter pass. Both versions use this diagnostic entry point.
            if (walker.walk(frames -> frames.anyMatch(f -> f.getMethodName().equals("bestDeficit")))) diagnostic++;
            else search++;
        }
    }

    private static final class Traced<T> extends AbstractList<T> implements RandomAccess {
        private final List<T> values;
        private final Runnable read;

        Traced(List<T> values, Runnable read) {
            this.values = values;
            this.read = read;
        }

        @Override public int size() { return values.size(); }
        @Override public T get(int index) {
            read.run();
            return values.get(index);
        }
    }

    private static RecipeEntry entry(String id, String output, Ingredient ingredient) {
        return new RecipeEntry(id, output, 1, 2, true, new Ingredient[]{ingredient, null, null, null}, 64);
    }

    private static Input input(String name, Reads reads) {
        var recipes = new ArrayList<RecipeEntry>();
        boolean direct = name.equals("unrelated");
        boolean probes = name.equals("probes");
        List<String> options = direct ? List.of("raw") : probes ? List.of("part", "other") :
                IntStream.range(0, 16).mapToObj(i -> "absent" + i).toList();
        if (reads != null) options = new Traced<>(options, reads::alternative);
        Ingredient ingredient = new Ingredient(direct ? "raw" : "tag", !direct, options);
        if (direct) {
            for (int i = 0; i < 20_000; i++) recipes.add(entry("r" + i, "other" + i, ingredient));
            recipes.add(entry("direct", "end", ingredient));
        } else if (probes) {
            recipes.add(entry("target", "end", ingredient));
            List<String> cycle = List.of("end");
            if (reads != null) cycle = new Traced<>(cycle, reads::alternative);
            Ingredient dependency = new Ingredient("end", false, cycle);
            for (int i = 0; i < 12; i++) recipes.add(entry("r" + i, "part", dependency));
        } else {
            for (int i = 0; i < 1536; i++) recipes.add(entry("r" + i, "end", ingredient));
        }
        return new Input(name, probes ? 256 : 1, List.of(new SlotItem("raw", 1, 64)),
                reads == null ? recipes : new Traced<>(recipes, () -> reads.catalog++));
    }

    static void scenarios(Consumer<Input> consumer) {
        for (String name : List.of("unrelated", "competing", "probes")) consumer.accept(input(name, null));
    }

    public static void main(String[] args) {
        scenarios(sample -> {
            Reads reads = new Reads();
            ChainPlan counted = input(sample.name(), reads).plan();
            System.out.printf("%s result=%s catalog=%d searchReads=%d diagnosticReads=%d%n",
                    sample.name(), counted.ok() ? "ok" : counted.reason(), reads.catalog, reads.search, reads.diagnostic);
            if (args.length == 0) return;
            long[] times = new long[21];
            for (int i = -10; i < times.length; i++) {
                long start = System.nanoTime();
                ChainPlan result = sample.plan();
                long elapsed = System.nanoTime() - start;
                if (i >= 0) times[i] = elapsed;
                if (!result.reason().equals(counted.reason())) throw new AssertionError(sample.name());
            }
            Arrays.sort(times);
            System.out.printf("%s p50=%d ns p95=%d ns%n", sample.name(), times[10], times[19]);
        });
    }
}
