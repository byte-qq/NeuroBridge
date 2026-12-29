package com.neurobridge.api;

import com.neurobridge.api.PlayerApi.BlockRead;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static com.neurobridge.api.PlayerApi.BlockRead.*;
import static org.junit.jupiter.api.Assertions.*;

class PlayerBlockReadTest {
    private enum Cell { SUPPORT, TARGET, HEAD, OTHER }

    private final Set<Cell> loaded = new HashSet<>(Set.of(Cell.SUPPORT, Cell.TARGET, Cell.HEAD));
    private final Set<Cell> pending = new HashSet<>();

    private BlockRead interact() {
        return BlockRead.interaction(Cell.SUPPORT, Cell.TARGET, loaded::contains, pending::contains);
    }

    private BlockRead place(Cell head) {
        return BlockRead.placement(Cell.TARGET, head, loaded::contains, pending::contains);
    }

    @Test void placementObservesDestinationWhileInteractionAlsoObservesSupport() {
        pending.add(Cell.SUPPORT);
        assertEquals(READ, place(null));
        assertEquals(WAIT, interact());
        pending.clear();
        pending.add(Cell.TARGET);
        assertEquals(WAIT, place(null));
        assertEquals(WAIT, interact());
        pending.clear();
        pending.add(Cell.OTHER);
        assertEquals(READ, place(null));
        assertEquals(READ, interact());
    }

    @Test void onlyBedsRequireTheHeadAndTargetTakesPrecedence() {
        pending.add(Cell.HEAD);
        assertEquals(READ, place(null));
        assertEquals(WAIT, place(Cell.HEAD));
        loaded.remove(Cell.HEAD);
        assertEquals(UNLOADED, place(Cell.HEAD));
        pending.add(Cell.TARGET);
        assertEquals(WAIT, place(Cell.HEAD));
        loaded.remove(Cell.TARGET);
        assertEquals(UNLOADED, place(Cell.HEAD));
    }

    @Test void interactionRequiresBothChunksBeforeCheckingEitherPrediction() {
        pending.add(Cell.SUPPORT);
        loaded.remove(Cell.TARGET);
        assertEquals(UNLOADED, interact());
        loaded.add(Cell.TARGET);
        loaded.remove(Cell.SUPPORT);
        assertEquals(UNLOADED, interact());
    }

    @Test void interactionWithoutBlockHitUsesOnlyNonBlockEvidence() {
        assertEquals(READ, BlockRead.interaction(null, null,
                p -> fail("No chunk to check"), p -> fail("No prediction to check")));
    }
}
