package com.neurobridge.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class LandingPredictionTest {
    private record Cell(int x, int y, int z) {}

    private final Set<Cell> pending = new HashSet<>();

    private String evidence() {
        return Landing.evidence(pending, true, -17, -1, -32,
                (level, x, y, z) -> level.contains(new Cell(x, y, z)));
    }

    @Test void feetPendingUntilCleared() {
        Cell feet = new Cell(-17, -1, -32);
        pending.add(feet);
        assertEquals("unverified", evidence());
        pending.remove(feet);
        assertNull(evidence());
    }

    @Test void headAloneBlocksLandingAcrossZero() {
        pending.add(new Cell(-17, 0, -32));
        assertEquals("unverified", evidence());
    }

    @Test void supportAloneBlocksLanding() {
        pending.add(new Cell(-17, -2, -32));
        assertEquals("unverified", evidence());
    }

    @Test void neighboringColumnsAndBlocksOutsideTheBodyDoNotBlockLanding() {
        pending.add(new Cell(-16, -1, -32));
        pending.add(new Cell(-17, -1, -33));
        pending.add(new Cell(-17, 1, -32));
        pending.add(new Cell(-17, -3, -32));
        assertNull(evidence());
    }

    @Test void unavailableCellStopsBeforeConsultingPredictions() {
        assertEquals("unloaded", Landing.evidence(pending, false, 1, 2, 3,
                (level, x, y, z) -> fail("Unavailable cell was queried")));
        assertEquals("no_world", Landing.unsafe(null, false));
    }

    private record Chunk(int x, int z) {
        boolean contains(int chunkX, int chunkZ) {
            return x == chunkX && z == chunkZ;
        }
    }

    @Test void chunkLookupUsesBothAxesAndFloorsNegativeCoordinates() {
        var chunk = new Chunk(-2, 1);
        assertTrue(Landing.loaded(chunk, -32, 16, Chunk::contains));
        assertTrue(Landing.loaded(chunk, -17, 31, Chunk::contains));
        assertFalse(Landing.loaded(chunk, -16, 31, Chunk::contains));
        assertFalse(Landing.loaded(chunk, -17, 32, Chunk::contains));
        assertFalse(Landing.loaded(chunk, -33, 16, Chunk::contains));
        assertTrue(Landing.loaded(new Chunk(0, -1), 0, -1, Chunk::contains));
    }

    @Test void distantUnloadedGoalDefersSearchWithoutReplacingTheReason() {
        var out = new JsonObject();
        out.addProperty("reason", "goal_unmet");
        boolean loaded = Landing.loaded(new Chunk(0, 0), 4096, 0, Chunk::contains);
        assertFalse(Landing.prepareSearch(out, true, loaded, () -> fail("Read a fallback chunk")));
        assertTrue(out.get("unloaded").getAsBoolean());
        assertEquals("goal_unmet", out.get("reason").getAsString());
        assertFalse(out.has("targetColumn"));
    }

    @Test void unloadedDiagnosticsNeverReportFallbackAir() {
        var out = new JsonObject();
        assertFalse(Landing.prepareSearch(out, false, false, () -> fail("Read a fallback chunk")));
        assertFalse(out.has("targetColumn"));
        assertFalse(out.has("unloaded"));
    }

    @Test void loadedGoalEitherStartsSearchOrReadsDiagnostics() {
        var out = new JsonObject();
        assertTrue(Landing.prepareSearch(out, true, true, () -> fail("Unexpected diagnostic read")));
        assertFalse(out.has("unloaded"));
        assertFalse(out.has("targetColumn"));
        var column = new JsonArray();
        column.add("minecraft:stone");
        column.add("minecraft:air");
        assertFalse(Landing.prepareSearch(out, false, true, () -> column));
        assertEquals(column, out.get("targetColumn"));
    }
}
