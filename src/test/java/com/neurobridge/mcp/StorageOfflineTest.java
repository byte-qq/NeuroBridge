package com.neurobridge.mcp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** Deterministic checks only. No timing thresholds in CI. */
class StorageOfflineTest {
    @TempDir Path tempDir;

    @Test
    void sameCodeDelayZeroVs200MsMatchesCountsAndFinalDiskState() throws Exception {
        for (int slots : new int[]{27, 54}) {
            var r0 = StorageBench.runUnchangedScenario(tempDir, slots, 100, 0L);
            var r200 = StorageBench.runUnchangedScenario(tempDir, slots, 100, 200L);
            assertEquals(1, r0.reads());
            assertEquals(1, r0.writes());
            assertEquals(1, r200.reads());
            assertEquals(1, r200.writes());
            assertEquals(r0.readSlots(), r200.readSlots());
            assertEquals(5, r0.finalAppleCount());
            assertEquals(5, r200.finalAppleCount());
        }

        var s20Base = StorageBench.runStreamScenario(tempDir, 20, 50L, 0L);
        var s20Coal = StorageBench.runStreamScenario(tempDir, 20, 50L, 200L);
        assertEquals(20, s20Base.writes());
        assertEquals(5, s20Coal.writes());
        assertEquals(20, s20Base.finalAppleCount());
        assertEquals(20, s20Coal.finalAppleCount());
        assertEquals(1, s20Coal.peakLiveDelayed());

        var s60Base = StorageBench.runStreamScenario(tempDir, 60, 50L, 0L);
        var s60Coal = StorageBench.runStreamScenario(tempDir, 60, 50L, 200L);
        assertEquals(60, s60Base.writes());
        assertEquals(15, s60Coal.writes());
        assertEquals(60, s60Base.finalAppleCount());
        assertEquals(60, s60Coal.finalAppleCount());

        var close = StorageBench.runCloseDuringPending(tempDir, 200L);
        assertEquals(9, close.finalAppleCount());
        assertEquals(1, close.writes());
        assertEquals(1, close.reads());
    }

    @Test
    void indexRoundTripAtSmallAndMaxCapacity() throws Exception {
        for (int size : new int[]{1, StorageIndex.MAX_CONTAINERS}) {
            var data = StorageBench.buildIndex(size);
            Path file = tempDir.resolve("idx-" + size + ".json");
            StorageIndex.write(file, data);
            var back = StorageIndex.read(file);
            assertEquals(size, back.size());
        }
    }
}
