package com.neurobridge.api;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

import static com.neurobridge.api.CraftCapture.*;
import static com.neurobridge.api.CraftSnapshot.*;
import static com.neurobridge.api.RecipeIngredients.SlotItem;
import static org.junit.jupiter.api.Assertions.*;

class CraftCaptureTest {
    record Input(String tag, String... ids) {}
    record Recipe(String id, boolean small, int width, boolean unlocked, Input... inputs) {}
    private static final Input EMPTY = new Input(null);
    private static final Input CUSTOM = new Input(null, "mod");
    private static final Recipe SKIP = new Recipe("unsupported", false, 0, false);

    static final class Fixture implements Source<Recipe, Input, String, String> {
        final List<Recipe> recipes;
        final CraftCapture<Recipe, Input, String, String> cursor = new CraftCapture<>(this);
        int enumerations, candidates, checks, expansions, options, serializations, outputs, book;
        int pins;
        String locked, pinnedLock;
        boolean valid = true;
        Runnable onOption = () -> {};

        Fixture(List<Recipe> recipes) { this.recipes = recipes; }

        @Override public List<Recipe> recipes() {
            enumerations++;
            return List.copyOf(recipes);
        }
        @Override public void pinUnlocks() { pins++; pinnedLock = locked; }
        @Override public Shape<Input> shape(Recipe recipe) {
            candidates++;
            return recipe == SKIP ? null : new Shape<>(recipe.small, true, recipe.width, List.of(recipe.inputs));
        }
        @Override public boolean vanilla(Input input) { checks++; return input != CUSTOM; }
        @Override public boolean empty(Input input) { return input == EMPTY; }
        @Override public String[] expand(Input input) { expansions++; return input.ids; }
        @Override public String id(String stack) { options++; onOption.run(); return stack; }
        @Override public String tag(Input input) { serializations++; return input.tag; }
        @Override public Output<String> output(Recipe r) {
            outputs++;
            return new Output<>(r.id, "end", 2, 16, r.unlocked && !r.id.equals(pins == 0 ? locked : pinnedLock));
        }

        Slice next(long tick, LongSupplier clock) { return cursor.slice(tick, clock, () -> valid); }

        boolean verify() {
            return cursor.sameUnlocks(key -> { book++; return !key.equals(locked); }, () -> valid);
        }

        List<Integer> counts() {
            return List.of(enumerations, candidates, checks, expansions, options, serializations, outputs, book);
        }
    }

    private static Recipe simple(String name) {
        return new Recipe(name, true, 0, true, new Input(null, "raw"));
    }

    // The pre-slicing loop from 1e07fa6, using the same counted Forge boundaries.
    private static List<Pattern> baseline(Fixture source) {
        var patterns = new ArrayList<Pattern>();
        var cache = new IdentityHashMap<Input, Cell>();
        for (Recipe recipe : source.recipes()) {
            var shape = source.shape(recipe);
            if (shape == null || !shape.inputs().stream().allMatch(source::vanilla)) continue;
            var layout = new ArrayList<Cell>();
            for (Input input : shape.inputs()) {
                layout.add(source.empty(input) ? Cell.EMPTY : cache.computeIfAbsent(input, ingredient -> {
                    var items = new ArrayList<String>();
                    for (String stack : source.expand(ingredient)) items.add(source.id(stack));
                    return new Cell(source.tag(ingredient), items);
                }));
            }
            var out = source.output(recipe);
            patterns.add(new Pattern(out.key(), out.item(), out.count(), Math.max(1, out.limit()),
                    out.unlocked(), shape.small(), shape.large(), shape.width(), layout));
        }
        return List.copyOf(patterns);
    }

    private static void compare(List<Recipe> rows, int work, int yields, List<Integer> counts) {
        var original = new Fixture(rows);
        var expected = baseline(original);
        var before = new Fixture(rows);
        var after = new Fixture(rows);
        assertEquals(new Slice(State.COMPLETE, work),
                before.cursor.slice(0, () -> 0, () -> true, Integer.MAX_VALUE));
        int total = 0, max = 0;
        for (int tick = 0; tick <= yields; tick++) {
            var slice = after.next(tick, () -> 0);
            total += slice.work();
            max = Math.max(max, slice.work());
            if (tick < yields) {
                assertEquals(new Slice(State.MORE, LIMIT), slice);
                assertThrows(IllegalStateException.class, after.cursor::patterns);
                assertFalse(after.verify());
                assertEquals(new Slice(State.MORE, 0), after.next(tick, () -> 0));
            } else assertEquals(State.COMPLETE, slice.state());
        }
        assertEquals(0, before.pins);
        assertEquals(yields == 0 ? 0 : 1, after.pins);
        assertEquals(work, total);
        assertEquals(Math.min(work, LIMIT), max);
        assertEquals(expected, after.cursor.patterns());
        assertEquals(original.counts(), after.counts()); // before the extra publication scan
        assertTrue(before.verify());
        assertTrue(after.verify());
        assertEquals(counts, before.counts());
        assertEquals(counts, after.counts());
        assertEquals(before.cursor.patterns(), after.cursor.patterns());
    }

    @Test void emptyTinyExactAndOneOverChargeEvenUnsupportedEntries() {
        compare(List.of(), 1, 0, List.of(1,0,0,0,0,0,0,0));
        compare(List.of(simple("r")), 7, 0, List.of(1,1,1,1,1,1,1,1));
        compare(Collections.nCopies(2047, SKIP), 2048, 0, List.of(1,2047,0,0,0,0,0,0));
        compare(Collections.nCopies(2048, SKIP), 2049, 1, List.of(1,2048,0,0,0,0,0,0));
        var custom = new Recipe("custom", true, 0, true, new Input(null, "x"), CUSTOM);
        compare(Collections.nCopies(4096, custom), 12289, 6, List.of(1,4096,8192,0,0,0,0,0));
    }

    @Test void largeCatalogAndSingleTagResumeAtTheNextOperation() {
        var many = new ArrayList<Recipe>();
        for (int i = 0; i < 10000; i++) many.add(simple("r" + i));
        compare(many, 60001, 29, List.of(1,10000,10000,10000,10000,10000,10000,10000));
        compare(Collections.nCopies(4096, simple("shared")), 16387, 8, List.of(1,4096,4096,1,1,1,4096,4096));
        String[] ids = new String[8192];
        Arrays.setAll(ids, i -> "item" + i);
        var tag = new Recipe("tag", true, 0, true, new Input("all", ids));
        compare(List.of(tag), 8198, 4, List.of(1,1,1,1,8192,1,1,1));
    }

    @Test void slowOperationsYieldAndCancellationInsideAnExpansionIsTerminal() {
        var f = new Fixture(List.of(simple("a"), simple("b")));
        long[] time = {42};
        f.onOption = () -> time[0] += NANOS;
        assertEquals(new Slice(State.MORE, 5), f.next(8, () -> time[0]));
        assertEquals(0, f.serializations);
        assertEquals(new Slice(State.MORE, 0), f.next(8, () -> 0));
        f.onOption = () -> f.valid = false;
        assertEquals(new Slice(State.INVALID, 6), f.next(9, () -> 0));
        assertEquals(1, f.outputs);
        assertThrows(IllegalStateException.class, f.cursor::patterns);
        assertThrows(IllegalStateException.class, () -> f.next(10, () -> 0));
    }

    @Test void everyOperationCanYieldAndBothGridsKeepOffsetsLimitsLocksAndHints() {
        var input = new Input("raws", "raw", "other", "raw");
        for (boolean small : List.of(true, false)) {
            for (boolean known : List.of(true, false)) {
                var r = new Recipe("r", small, 2, known, EMPTY, input, input, EMPTY);
                Fixture f = new Fixture(List.of(r));
                for (int tick = 0; tick < 30; tick++) {
                    if (f.cursor.slice(tick, () -> 0, () -> true, 1).state() == State.COMPLETE) break;
                }
                List<Pattern> recipes = f.cursor.patterns();
                assertEquals(baseline(new Fixture(List.of(r))), recipes);
                Pattern p = recipes.get(0);
                assertSame(p.cells().get(1), p.cells().get(2));
                assertSame(Cell.EMPTY, p.cells().get(0));
                assertEquals(16, p.limit());
                assertEquals(2, p.count());
                assertEquals(1, f.expansions);
                assertEquals(1, f.serializations);
                assertThrows(UnsupportedOperationException.class, recipes::clear);
                assertThrows(IllegalStateException.class, () -> ((Buffer<Pattern>) recipes).append(p));
                assertThrows(UnsupportedOperationException.class, () -> p.cells().get(1).options().set(0, "x"));
                assertTrue(f.cursor.sameUnlocks(k -> known, () -> true));
                assertFalse(f.cursor.sameUnlocks(k -> !known, () -> true));
                var slots = List.of(new SlotItem("raw", 2, 64), SlotItem.EMPTY);
                var result = new CraftSnapshot(slots, recipes, false, true, true).plan("end", 2);
                if (!known) assertEquals("recipe_locked", result.reason());
                else {
                    assertTrue(result.ok());
                    assertEquals(!small, result.needsTable());
                    assertArrayEquals(small ? new String[]{"", "raw", "raw", ""}
                            : new String[]{"", "raw", "", "raw", "", "", "", "", ""}, result.steps().get(0).grid());
                    var deficit = new CraftSnapshot(List.of(SlotItem.EMPTY), recipes, false, true, true).plan("end", 1);
                    assertEquals(Map.of("#raws", 2), deficit.missing());
                }
            }
        }
    }
}
