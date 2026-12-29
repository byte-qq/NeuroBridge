package com.neurobridge.api;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Finds the shortest pickup-click sequence for moving part of a stack into one compatible slot. */
final class StackSplit {
    static final int MAX_SOURCE = 64;

    enum Click {
        SOURCE_LEFT(true, 0), SOURCE_RIGHT(true, 1),
        DESTINATION_LEFT(false, 0), DESTINATION_RIGHT(false, 1);

        final boolean source;
        final int button;

        Click(boolean source, int button) {
            this.source = source;
            this.button = button;
        }
    }

    record State(int source, int destination, int carried) {}

    record Step(State before, Click click) {}

    private StackSplit() {}

    static List<Step> plan(int source, int destination, int room, int amount) {
        if (source > MAX_SOURCE || amount < 1 || amount > source || amount > room) {
            throw new IllegalArgumentException("Invalid stack split");
        }
        State start = new State(source, destination, 0);
        State goal = new State(source - amount, destination + amount, 0);
        int capacity = destination + room;
        ArrayDeque<State> queue = new ArrayDeque<>();
        Map<State, Step> previous = new HashMap<>();
        queue.add(start);
        previous.put(start, null);
        Click[] clicks = Click.values();

        while (!queue.isEmpty()) {
            State state = queue.remove();
            if (state.equals(goal)) {
                List<Step> steps = new ArrayList<>();
                for (Step step = previous.get(goal); step != null; step = previous.get(step.before())) {
                    steps.add(step);
                }
                Collections.reverse(steps);
                return steps;
            }
            for (Click click : clicks) {
                State next = after(state, click, capacity);
                if (next.destination() > goal.destination() || previous.containsKey(next)) continue;
                previous.put(next, new Step(state, click));
                queue.add(next);
            }
        }
        throw new IllegalStateException("No click sequence for a valid stack split");
    }

    private static State after(State state, Click click, int capacity) {
        int source = state.source();
        int destination = state.destination();
        int carried = state.carried();
        if (click.source) {
            // With an empty cursor, pick up all or round a half-stack up. Otherwise return all or one.
            int pickedUp = carried == 0 ? (click.button == 0 ? source : (source + 1) / 2)
                    : -(click.button == 0 ? carried : 1);
            return new State(source - pickedUp, destination, carried + pickedUp);
        }
        // Only place into the destination, so its original items stay put even if interrupted.
        int placed = Math.min(capacity - destination, Math.min(carried, click.button == 0 ? carried : 1));
        return new State(source, destination + placed, carried - placed);
    }
}
