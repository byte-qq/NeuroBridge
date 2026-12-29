package com.neurobridge.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.neurobridge.mcp.ChestInspection.Discovery;
import com.neurobridge.mcp.ChestRegistry.ChestEntry;
import com.neurobridge.mcp.CollectCheckpoint.Point;
import com.neurobridge.mcp.TakeJournal.Order;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ChestInspectionSummaryTest {
    private static final UUID PLAYER = UUID.fromString("11111111-1111-1111-1111-111111111111");

    @BeforeEach
    void reset() {
        ChestRegistry.clearForTests();
    }

    @Test
    void defaultResponseRetainsFullChestsAndItemsWhileSummaryOmitsItemCatalog() {
        var c1 = new ChestEntry(new Point(10, 64, 10), null, "chest", "inspected",
                Map.of("minecraft:bread", 6, "minecraft:coal", 12), null);
        var c2 = new ChestEntry(new Point(12, 64, 10), new Point(13, 64, 10), "double_chest", "inspected",
                Map.of("minecraft:coal", 4, "minecraft:iron_ingot", 3), null);
        var record = ChestRegistry.registerScan("sp:w", "minecraft:overworld", PLAYER, List.of(c1, c2));
        var discovery = new Discovery(record.chests, 0, false);

        JsonObject full = ChestInspection.formatResponse(record, discovery, null, 42L, false, null);
        assertTrue(full.get("ok").getAsBoolean());
        assertEquals(record.scanId, full.get("scanId").getAsString());
        assertFalse(full.has("summary"));
        assertEquals(2, full.getAsJsonArray("chests").size());
        assertEquals(6, full.getAsJsonArray("chests").get(0).getAsJsonObject()
                .getAsJsonObject("items").get("minecraft:bread").getAsInt());

        JsonObject summary = ChestInspection.formatResponse(record, discovery, null, 42L, true, null);
        assertTrue(summary.get("ok").getAsBoolean());
        assertEquals(record.scanId, summary.get("scanId").getAsString());
        assertTrue(summary.get("summary").getAsBoolean());
        assertTrue(summary.get("complete").getAsBoolean());
        assertEquals(2, summary.get("inspected").getAsInt());
        assertEquals(0, summary.get("empty").getAsInt());
        assertEquals(0, summary.get("unreachable").getAsInt());
        assertEquals(0, summary.get("uninspected").getAsInt());
        assertEquals(3, summary.get("distinctItems").getAsInt());
        assertEquals(25, summary.get("totalItems").getAsInt());
        assertFalse(summary.has("chests"));
        assertFalse(summary.has("failures"));
        assertFalse(summary.has("failureReasons"));
        assertEquals(42L, summary.get("elapsedMs").getAsLong());
    }

    @Test
    void emptyScanSummaryIsCompleteAndReportsZeroCounts() {
        var emptyChest = new ChestEntry(new Point(0, 64, 0), null, "barrel", "empty", Map.of(), null);
        var record = ChestRegistry.registerScan("sp:w", "minecraft:overworld", PLAYER, List.of(emptyChest));
        var discovery = new Discovery(record.chests, 0, false);

        JsonObject summary = ChestInspection.formatResponse(record, discovery, null, 15L, true, null);
        assertTrue(summary.get("ok").getAsBoolean());
        assertTrue(summary.get("complete").getAsBoolean());
        assertEquals(0, summary.get("inspected").getAsInt());
        assertEquals(1, summary.get("empty").getAsInt());
        assertEquals(0, summary.get("distinctItems").getAsInt());
        assertEquals(0, summary.get("totalItems").getAsInt());
        assertFalse(summary.has("chests"));
    }

    @Test
    void incompleteAndAbortedScansRetainCompletenessFailuresAndSafetySignals() {
        List<ChestEntry> entries = new ArrayList<>();
        entries.add(new ChestEntry(new Point(1, 64, 1), null, "chest", "inspected",
                Map.of("minecraft:torch", 8), null));
        entries.add(new ChestEntry(new Point(2, 64, 1), null, "chest", "unreachable",
                Map.of(), "out_of_reach"));
        for (int i = 0; i < 9; i++) {
            entries.add(new ChestEntry(new Point(3 + i, 64, 1), null, "chest", "uninspected",
                    Map.of(), "combat"));
        }
        var record = ChestRegistry.registerScan("sp:w", "minecraft:overworld", PLAYER, entries);
        var discovery = new Discovery(record.chests, 2, true);
        JsonObject safetyState = new JsonObject();
        safetyState.addProperty("hp", 12.5);
        JsonArray pos = new JsonArray();
        pos.add(1.0);
        pos.add(64.0);
        pos.add(1.0);
        safetyState.add("pos", pos);

        JsonObject summary = ChestInspection.formatResponse(record, discovery, "combat", 120L, true, safetyState);
        assertFalse(summary.get("ok").getAsBoolean());
        assertEquals("combat", summary.get("reason").getAsString());
        assertFalse(summary.get("complete").getAsBoolean());
        assertTrue(summary.get("truncated").getAsBoolean());
        assertEquals(2, summary.get("unloadedChunks").getAsInt());
        assertEquals(1, summary.get("inspected").getAsInt());
        assertEquals(1, summary.get("unreachable").getAsInt());
        assertEquals(9, summary.get("uninspected").getAsInt());
        assertEquals(1, summary.getAsJsonObject("failureReasons").get("out_of_reach").getAsInt());
        assertEquals(9, summary.getAsJsonObject("failureReasons").get("combat").getAsInt());
        assertEquals(8, summary.getAsJsonArray("failures").size());
        assertEquals(2, summary.get("failuresOmitted").getAsInt());
        assertEquals(12.5, summary.getAsJsonObject("state").get("hp").getAsDouble());
        assertFalse(summary.has("chests"));
    }

    @Test
    void summaryScanPreservesFullRegistrySourcesForSubsequentTake(@TempDir Path tempDir) {
        var c1 = new ChestEntry(new Point(10, 64, 10), null, "chest", "inspected",
                Map.of("minecraft:bread", 6), null);
        var c2 = new ChestEntry(new Point(12, 64, 10), null, "chest", "unreachable",
                Map.of(), "out_of_reach");
        var record = ChestRegistry.registerScan("sp:w", "minecraft:overworld", PLAYER, List.of(c1, c2));

        JsonObject summary = ChestInspection.formatResponse(
                record, new Discovery(record.chests, 0, false), null, 20L, true, null);
        assertFalse(summary.has("chests"));

        var order = new Order(UUID.randomUUID(), summary.get("scanId").getAsString(),
                "sp:w", "minecraft:overworld", PLAYER, Map.of("minecraft:bread", 4));
        TakeJournal journal = TakeJournal.open(tempDir, order, true);
        assertEquals(1, journal.sources().size());
        assertEquals(c1.pos(), journal.sources().get(0).pos());
        assertEquals(Map.of("minecraft:bread", 4), journal.remaining());
    }
}
