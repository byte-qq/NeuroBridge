package com.neurobridge.api;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Deterministic checks only. No timing thresholds in CI. */
class CraftOfflineTest {
    @Test
    void singlePassAndSlicedProduceEquivalentPatternsPlansAndWorkCounts() {
        List<CraftBench.Scenario> scenarios = CraftBench.buildScenarios();
        assertEquals(6, scenarios.size());
        for (CraftBench.Scenario s : scenarios) {
            var single = CraftBench.runDeterministic(s, false);
            var sliced = CraftBench.runDeterministic(s, true);
            assertEquals(single.patterns(), sliced.patterns(), s.name() + " patterns");
            assertEquals(single.plan().ok(), sliced.plan().ok(), s.name() + " plan ok");
            assertEquals(single.plan().steps().size(), sliced.plan().steps().size(), s.name() + " steps");
            assertEquals(single.totalWork(), sliced.totalWork(), s.name() + " work");
            assertEquals(0, single.yields());
            assertEquals(0, single.pins());
            if (single.totalWork() > CraftCapture.LIMIT) {
                assertTrue(sliced.yields() > 0, s.name() + " should yield");
                assertEquals(1, sliced.pins(), s.name() + " should pin unlocks once");
                assertTrue(sliced.maxSliceWork() <= CraftCapture.LIMIT, s.name() + " slice limit");
            }
            assertEquals(s.recipes().size(), sliced.publishChecks(), s.name() + " publish unlock checks");
        }
    }

    @Test
    void nearestRankPercentileAndSparseTailFlag() {
        var small = CraftBench.summarize(new long[]{30, 10, 20});
        assertEquals(3, small.n());
        assertEquals(20, small.p50());
        assertEquals(30, small.p95());
        assertEquals(30, small.max());
        assertTrue(small.sparseTail());

        long[] twenty = new long[20];
        for (int i = 0; i < 20; i++) twenty[i] = (i + 1) * 10L;
        var full = CraftBench.summarize(twenty);
        assertEquals(100, full.p50());
        assertEquals(190, full.p95());
        assertEquals(200, full.max());
        assertFalse(full.sparseTail());
    }
}
