package com.neurobridge.mcp;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static com.neurobridge.mcp.CollectCheckpoint.*;
import static org.junit.jupiter.api.Assertions.*;

class CollectProcedureTest {
    @Test
    void reconcilesOnlyMatchingBoundedDeltas() {
        Run run = new Run(1, UUID.randomUUID(), UUID.randomUUID(), "minecraft:overworld",
                List.of(new Step("minecraft:stone", 8, new Point(1, 64, 2))),
                List.of(0), new Evidence(2, 20, 5));
        assertSame(run, reconcile(run, new Evidence(5, 20, 0), true));
        assertSame(run, reconcile(run, new Evidence(8, 14, 0), true));
        Run partial = reconcile(run, new Evidence(5, 17, 0), false);
        assertEquals(List.of(3), partial.collected());
        assertNull(partial.pending());
        assertNull(reconcile(run, new Evidence(2, 20, 0), true).pending());
        assertSame(run, reconcile(run, new Evidence(2, 20, 0), false));
    }
}
