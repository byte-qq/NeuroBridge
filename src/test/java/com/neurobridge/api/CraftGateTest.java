package com.neurobridge.api;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class CraftGateTest {
    @Test
    void beforeOpenChecksLiveThenEmptyThenSnapshotAndStopsAtFirstFailure() {
        List<String> order = new ArrayList<>();
        var gate = new CraftGate(
                () -> { order.add("live"); return null; },
                () -> { order.add("snapshot"); return null; },
                () -> { order.add("empty"); return null; });
        assertNull(gate.beforeOpen());
        assertEquals(List.of("live", "empty", "snapshot"), order);

        // Simultaneous failures: live wins over empty and snapshot.
        List<String> liveOrder = new ArrayList<>();
        var liveFails = new CraftGate(
                () -> { liveOrder.add("live"); return "world_changed"; },
                () -> { liveOrder.add("snapshot"); return "inventory_changed"; },
                () -> { liveOrder.add("empty"); return "cursor_occupied"; });
        assertEquals("world_changed", liveFails.beforeOpen());
        assertEquals(List.of("live"), liveOrder);

        // Empty wins over snapshot when live is clean.
        List<String> emptyOrder = new ArrayList<>();
        var emptyFails = new CraftGate(
                () -> { emptyOrder.add("live"); return null; },
                () -> { emptyOrder.add("snapshot"); return "inventory_changed"; },
                () -> { emptyOrder.add("empty"); return "craft_grid_occupied"; });
        assertEquals("craft_grid_occupied", emptyFails.beforeOpen());
        assertEquals(List.of("live", "empty"), emptyOrder);
    }

    @Test
    void refusalIsStickyAndBlocksLaterChecksDispatchesAndFailureSamples() {
        AtomicReference<String> live = new AtomicReference<>(null);
        AtomicReference<String> empty = new AtomicReference<>("cursor_occupied");
        AtomicReference<String> snapshot = new AtomicReference<>(null);
        AtomicInteger calls = new AtomicInteger();
        var gate = new CraftGate(
                () -> { calls.incrementAndGet(); return live.get(); },
                snapshot::get,
                empty::get);

        assertEquals("cursor_occupied", gate.beforeOpen());
        int afterFirst = calls.get();

        // Even after everything recovers or a different live failure happens, original refusal sticks.
        empty.set(null);
        live.set("world_changed");
        snapshot.set("inventory_changed");
        assertEquals("cursor_occupied", gate.check());
        assertEquals("cursor_occupied", gate.beforeOpen());
        assertEquals("cursor_occupied", gate.beforeFailureSample());
        AtomicBoolean sent = new AtomicBoolean();
        assertFalse(gate.dispatch(() -> sent.set(true)));
        assertFalse(sent.get());
        assertEquals(afterFirst, calls.get(), "live supplier must not be re-queried after refusal");
    }

    @Test
    void dispatchBeforeStartRunsFullOpenGateAndNeverSetsStartedOnRefusal() {
        AtomicReference<String> snapshot = new AtomicReference<>("inventory_changed");
        AtomicInteger sends = new AtomicInteger();
        var gate = new CraftGate(() -> null, snapshot::get, () -> null);

        assertFalse(gate.dispatch(sends::incrementAndGet));
        assertEquals(0, sends.get());
        assertEquals("inventory_changed", gate.beforeFailureSample());
    }

    @Test
    void dispatchAfterFirstSendChecksLiveAndEmptyWithoutSnapshotAndBeforeFailureSampleSkipsEmpty() {
        List<String> order = new ArrayList<>();
        AtomicReference<String> empty = new AtomicReference<>(null);
        AtomicInteger snapshotCalls = new AtomicInteger();
        var gate = new CraftGate(
                () -> { order.add("live"); return null; },
                () -> { snapshotCalls.incrementAndGet(); order.add("snapshot"); return null; },
                () -> { order.add("empty"); return empty.get(); });

        assertTrue(gate.dispatch(() -> order.add("send1")));
        assertEquals(List.of("live", "empty", "snapshot", "send1"), order);
        assertEquals(1, snapshotCalls.get());

        // Second dispatch: inventory snapshot is no longer rechecked, only live -> empty.
        order.clear();
        assertTrue(gate.dispatch(() -> order.add("send2")));
        assertEquals(List.of("live", "empty", "send2"), order);
        assertEquals(1, snapshotCalls.get());

        // After started, beforeFailureSample checks live only (skips snapshot and empty).
        order.clear();
        empty.set("craft_grid_occupied");
        assertNull(gate.beforeFailureSample());
        assertEquals(List.of("live"), order);

        // Next dispatch still catches dirty grid before sending.
        order.clear();
        assertFalse(gate.dispatch(() -> order.add("send3")));
        assertEquals(List.of("live", "empty"), order);
        assertEquals("craft_grid_occupied", gate.check());
    }

    @Test
    void exceptionInsideSendLeavesStartedFalseButMarksMayHaveMutatedBeforeSend() {
        AtomicInteger snapshotCalls = new AtomicInteger();
        AtomicBoolean attemptCallback = new AtomicBoolean();
        var gate = new CraftGate(() -> null, () -> {
            snapshotCalls.incrementAndGet();
            return null;
        }, () -> null, () -> attemptCallback.set(true));

        assertFalse(gate.mayHaveMutated());
        assertThrows(IllegalStateException.class, () -> gate.dispatch(() -> {
            assertTrue(attemptCallback.get(), "mutation flag must be raised before send runs");
            throw new IllegalStateException("send failed");
        }));
        assertTrue(gate.mayHaveMutated());
        assertEquals(1, snapshotCalls.get());

        // Because started was not set, beforeFailureSample still re-runs beforeOpen (including snapshot).
        assertNull(gate.beforeFailureSample());
        assertEquals(2, snapshotCalls.get());
    }

    @Test
    void mayHaveMutatedStaysFalseOnRefusalAndSticksTrueAcrossLaterFailures() {
        AtomicReference<String> live = new AtomicReference<>(null);
        AtomicReference<String> empty = new AtomicReference<>("cursor_occupied");
        AtomicBoolean attemptCallback = new AtomicBoolean();
        var gate = new CraftGate(live::get, () -> null, empty::get, () -> attemptCallback.set(true));

        assertFalse(gate.dispatch(() -> fail("must not send")));
        assertFalse(gate.mayHaveMutated());
        assertFalse(attemptCallback.get());

        // Fresh gate: first dispatch succeeds, later refusal leaves mayHaveMutated sticky true.
        AtomicReference<String> secondLive = new AtomicReference<>(null);
        AtomicBoolean secondAttempt = new AtomicBoolean();
        var sentGate = new CraftGate(secondLive::get, () -> null, () -> null, () -> secondAttempt.set(true));
        assertTrue(sentGate.dispatch(() -> assertTrue(secondAttempt.get())));
        assertTrue(sentGate.mayHaveMutated());
        secondLive.set("menu_changed");
        assertFalse(sentGate.dispatch(() -> fail("must not send after menu_changed")));
        assertEquals("menu_changed", sentGate.check());
        assertTrue(sentGate.mayHaveMutated());
    }

    @Test
    void liveOwnershipFailureFromReusedContainerIdBlocksDispatchWithoutSending() {
        Object originalMenu = new Object();
        int reusedContainerId = 7;
        record MenuRef(Object identity, int containerId) {}
        AtomicReference<MenuRef> active = new AtomicReference<>(new MenuRef(originalMenu, reusedContainerId));
        AtomicBoolean sent = new AtomicBoolean();
        var gate = new CraftGate(
                () -> active.get().identity() == originalMenu ? null : "menu_changed",
                () -> null,
                () -> null);

        // Replace menu object while keeping identical containerId.
        active.set(new MenuRef(new Object(), reusedContainerId));
        assertFalse(gate.dispatch(() -> sent.set(true)));
        assertFalse(sent.get());
        assertEquals("menu_changed", gate.check());
    }
}
