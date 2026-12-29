package com.neurobridge.api;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CraftEvidenceTest {
    @Test void replacementAfterLastBatchCannotReadAnotherInventoryOrReplan() {
        var progress = CraftEvidence.sample(null, 2, 8, () -> 5, null);
        for (String reason : new String[]{"world_changed", "death", "manual_input", "menu_changed", "cleanup_required"}) {
            var result = CraftEvidence.sample(reason, progress.have(), 8,
                    () -> fail("foreign inventory"), deficit -> fail("foreign recipes"));
            assertEquals(reason, result.interruption());
            assertEquals(5, result.have());
            assertNull(result.missing());
        }
    }

    @Test void anUnavailableHintPreservesTheJustConfirmedCount() {
        var result = CraftEvidence.sample(null, 2, 10, () -> 7, n -> {
            throw new java.util.concurrent.CancellationException();
        });
        assertEquals(7, result.have());
        assertEquals("diagnostic_interrupted", result.interruption());
        assertNull(result.missing());
    }

    @Test void replanUsesTheDeficitFromTheSameSample() {
        var partial = CraftEvidence.sample(null, 2, 10, () -> 7, n -> "missing " + n);
        assertNull(partial.interruption());
        assertEquals("missing 3", partial.missing());
        var complete = CraftEvidence.sample(null, 2, 10, () -> 11, n -> fail("no deficit"));
        assertEquals(11, complete.have());
        assertNull(complete.missing());
    }
}
