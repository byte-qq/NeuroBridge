package com.neurobridge.api;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

import static com.neurobridge.api.CraftSnapshot.*;

/** One client-confined cursor. Only completed, detached patterns may escape. */
final class CraftCapture<R, I, S, K> {
    // At most ~340 simple unique one-cell recipes or 2048 skipped entries per tick.
    // 2 ms leaves most of a 50 ms tick for the game. A single Forge call can overrun.
    static final int LIMIT = 2048;
    static final long NANOS = 2_000_000;

    record Shape<I>(boolean small, boolean large, int width, List<I> inputs) {}
    record Output<K>(K key, String item, int count, int limit, boolean unlocked) {}

    interface Source<R, I, S, K> {
        List<R> recipes();
        void pinUnlocks();
        Shape<I> shape(R recipe); // null for unsupported recipes
        boolean vanilla(I input);
        boolean empty(I input);
        S[] expand(I input);
        String id(S stack);
        String tag(I input);
        Output<K> output(R recipe);
    }

    enum State { MORE, COMPLETE, INVALID }
    record Slice(State state, int work) {}

    private final Source<R, I, S, K> source;
    private IdentityHashMap<I, Cell> cells = new IdentityHashMap<>();
    private final List<K> keys = new ArrayList<>();
    private Buffer<Pattern> patterns;
    private List<R> recipes;
    private int index;
    private Shape<I> shape;
    private int checked;
    private Buffer<Cell> layout;
    private S[] stacks;
    private Buffer<String> options;
    private long lastTick = Long.MIN_VALUE;
    private State state = State.MORE;

    CraftCapture(Source<R, I, S, K> source) {
        this.source = source;
    }

    Slice slice(long tick, LongSupplier clock, BooleanSupplier valid) {
        return slice(tick, clock, valid, LIMIT);
    }

    Slice slice(long tick, LongSupplier clock, BooleanSupplier valid, int limit) {
        if (state != State.MORE) throw new IllegalStateException("Capture already stopped");
        if (tick <= lastTick) return new Slice(State.MORE, 0);
        boolean first = lastTick == Long.MIN_VALUE;
        lastTick = tick;
        long start = clock.getAsLong();
        int work = 0;
        while (work < limit && (work == 0 || clock.getAsLong() - start < NANOS)) {
            if (!valid.getAsBoolean()) {
                state = State.INVALID;
                break;
            }
            advance();
            work++;
            if (index == recipes.size()) {
                state = State.COMPLETE;
                recipes = null;
                cells = null;
                break;
            }
        }
        // Packets cannot run inside a client callback. Pin unread ids before the first
        // yield only. The book API copies the whole set in one indivisible operation.
        if (first && state == State.MORE && valid.getAsBoolean()) source.pinUnlocks();
        if (!valid.getAsBoolean()) state = State.INVALID;
        return new Slice(state, work);
    }

    // One operation per advance, including skipped candidates and repeated/empty cells.
    private void advance() {
        if (recipes == null) {
            recipes = source.recipes();
            patterns = new Buffer<>(recipes.size());
        } else if (shape == null) {
            shape = source.shape(recipes.get(index));
            if (shape == null) index++;
            else checked = 0;
        } else if (checked < shape.inputs().size()) {
            // Validate the entire recipe before expanding even the first ingredient.
            if (!source.vanilla(shape.inputs().get(checked++))) {
                shape = null;
                index++;
            }
        } else if (layout == null || layout.size() < shape.inputs().size()) {
            if (layout == null) layout = new Buffer<>(shape.inputs().size());
            if (!shape.inputs().isEmpty()) readCell(shape.inputs().get(layout.size()));
        } else {
            Output<K> out = source.output(recipes.get(index++));
            keys.add(out.key());
            patterns.append(new Pattern(out.key().toString(), out.item(), out.count(), Math.max(1, out.limit()),
                    out.unlocked(), shape.small(), shape.large(), shape.width(), layout));
            shape = null;
            layout = null;
        }
    }

    private void readCell(I input) {
        if (stacks == null) {
            Cell cached = cells.get(input);
            if (cached != null) layout.append(cached);
            else if (source.empty(input)) layout.append(Cell.EMPTY);
            else {
                stacks = source.expand(input);
                options = new Buffer<>(stacks.length);
            }
        } else if (options.size() < stacks.length) {
            options.append(source.id(stacks[options.size()]));
        } else {
            Cell cell = new Cell(source.tag(input), options);
            cells.put(input, cell);
            layout.append(cell);
            stacks = null;
            options = null;
        }
    }

    List<Pattern> patterns() {
        if (state != State.COMPLETE) throw new IllegalStateException("Incomplete catalog");
        return patterns.freeze();
    }

    // Atomic on the client. A previous tick's partial comparison cannot authorize a send.
    boolean sameUnlocks(Predicate<K> unlocked, BooleanSupplier valid) {
        if (state != State.COMPLETE) return false;
        for (int i = 0; i < keys.size(); i++) {
            if (!valid.getAsBoolean() || unlocked.test(keys.get(i)) != patterns.get(i).unlocked()) return false;
        }
        return valid.getAsBoolean();
    }
}
