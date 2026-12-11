package com.neurobridge.mcp;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static com.neurobridge.mcp.SmeltCheckpoint.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class SmeltProcedureTest {
    private static Run run() {
        return new Run(1, UUID.randomUUID(), UUID.randomUUID(), "minecraft:overworld",
                new Parameters(new Point(0, 64, 0), new Point(1, 64, 0), new Point(2, 64, 0), 16),
                Stage.WITHDRAW, 0, 0, 0, 0, null);
    }

    @Test
    void requiresMatchingDeltasBeforeAdvancing() {
        var before = new Evidence(0, 0, 16, 0, 0, 0);
        var run = run().withIntent(before);
        assertEquals(0, confirmedDelta(run, before, new Evidence(12, 0, 16, 0, 0, 0)));
        assertEquals(12, confirmedDelta(run, before, new Evidence(12, 0, 4, 0, 0, 0)));
        run = run.confirm(12);
        assertEquals(Stage.WITHDRAW, run.stage());
        assertEquals(4, run.remaining());
        assertNull(run.pending());
        assertEquals(Stage.LOAD, run.confirm(4).stage());
    }

    @Test
    void reconcilesLoadingEvenWhenTheFurnaceHasStartedWorking() {
        var run = run().confirm(16);
        var before = new Evidence(16, 0, 0, 0, 0, 0);
        var after = new Evidence(0, 0, 0, 15, 1, 0);
        assertEquals(16, confirmedDelta(run, before, after));
        assertEquals(Stage.COLLECT, run.confirm(16).stage());
    }
}
