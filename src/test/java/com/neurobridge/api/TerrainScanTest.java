package com.neurobridge.api;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static com.neurobridge.api.TerrainScan.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class TerrainScanTest {
    private static final String GRASS = "minecraft:grass_block";
    private static final String SAND = "minecraft:sand";
    private static final String WATER_ID = "minecraft:water";

    @Test
    void parsesBoundedSettings() {
        var defaults = TerrainScan.parse("{\"origin\":[-10,70,-20]}");
        assertEquals(17, defaults.side());
        assertEquals(48, defaults.depth());
        assertEquals(5, defaults.width());
        assertEquals(3, defaults.limit());
        assertFalse(defaults.map());

        var wholeArea = TerrainScan.parse("""
                {"origin":[0,0,0],"radius":32,"depth":64,"width":65,"length":65,"maxRise":63,"limit":10,"map":true}
                """);
        assertEquals(65, wholeArea.side());
        assertEquals(65, wholeArea.length());
        assertTrue(wholeArea.map());

        for (String invalid : List.of(
                "[]", "{}", "{\"origin\":[0,0,\"0\"]}", "{\"origin\":[0,0.5,0]}",
                "{\"origin\":[0,72.000000000000000001,0]}",
                "{\"origin\":[0,0,30000000]}", "{\"origin\":[0,0,0],\"map\":\"true\"}",
                "{\"origin\":[0,0,0],\"radius\":33}", "{\"origin\":[0,0,0],\"depth\":65}",
                "{\"origin\":[0,0,0],\"radius\":1,\"width\":4}", "{\"origin\":[0,0,0],\"limit\":0}")) {
            ApiFailure failure = assertThrows(ApiFailure.class, () -> TerrainScan.parse(invalid), invalid);
            assertEquals("invalid_argument", failure.reason());
        }
    }

    @Test
    void ranksFlatCleanNearbyPlotsAndReportsCoverage() {
        var grass = column(DRY, 63, GRASS, false);
        var grid = grid(5, grass);
        grid[0][0] = column(DRY, 64, GRASS, false);
        grid[2][2] = column(DRY, 63, SAND, true);
        grid[2][3] = column(DRY, 63, SAND, false);
        var query = new TerrainScan.Query(100, 75, -100, 2, 48, 2, 1, 0, 2, false);

        var result = scan(query, grid);

        assertNull(result.rows());
        assertEquals(2, result.candidates().size());
        var best = result.candidates().get(0);
        assertEquals(99, best.x());
        assertEquals(64, best.y());
        assertEquals(-101, best.z());
        assertEquals(2, best.width());
        assertEquals(1, best.length());
        assertEquals(0, best.vegetation());
        assertEquals(0, best.rise());
        assertEquals(1.12, best.distance());
        assertEquals(Map.of(GRASS, 2), best.coverage());
        assertTrue(result.candidates().stream().noneMatch(site -> site.rise() > 0));
    }

    @Test
    void reportsSlopeCliffWaterShoreAndUnknownWithoutOfferingUnsafePlots() {
        var grid = new TerrainScan.Column[][]{
                {column(DRY, 63, GRASS, false), column(DRY, 64, GRASS, false), column(DRY, 68, SAND, true)},
                {column(WATER, 63, WATER_ID, false), column(DRY, 63, SAND, false), unknown(UNLOADED)},
                {unknown(NO_SURFACE), column(BLOCKED, 64, "minecraft:cactus", false), unknown(UNVERIFIED)}
        };
        var query = new TerrainScan.Query(14, 70, 28, 1, 16, 2, 1, 1, 3, true);

        var result = scan(query, grid);

        assertEquals(3, result.unknown());
        assertEquals(1, result.unverified());
        assertEquals(1, result.noSurface());
        assertEquals(1, result.features().water().count());
        assertArrayEquals(new int[]{13, 63, 28}, result.features().water().nearest());
        assertEquals(2, result.features().shore().count());
        assertArrayEquals(new int[]{14, 63, 28}, result.features().shore().nearest());
        assertEquals(3, result.features().slope().count());
        assertEquals(2, result.features().cliff().count());
        assertEquals(1, result.candidates().size());
        assertEquals(1, result.candidates().get(0).rise());
        assertEquals(65, result.candidates().get(0).y());
        assertEquals(List.of(GRASS, SAND, WATER_ID, "minecraft:cactus"), result.palette());
        assertArrayEquals(new int[]{63, 2}, result.rows().get(1).get(0));
        assertNull(result.rows().get(1).get(2));
    }

    @Test
    void countsMixedSurfaceAndPlantsInFootprint() {
        var grid = grid(3, column(DRY, 62, GRASS, false));
        grid[1][1] = column(DRY, 63, GRASS, false);
        grid[2][2] = column(DRY, 62, SAND, true);
        var query = new TerrainScan.Query(0, 66, 0, 1, 8, 3, 3, 1, 1, false);
        var site = scan(query, grid).candidates().get(0);

        assertEquals(64, site.y());
        assertEquals(1, site.vegetation());
        assertEquals(Map.of(GRASS, 8, SAND, 1), site.coverage());
    }

    @Test
    void checksForCancellationBetweenRows() {
        var query = new TerrainScan.Query(0, 66, 0, 1, 8, 1, 1, 1, 3, false);
        var grid = grid(3, column(DRY, 63, SAND, false));
        var calls = new AtomicInteger();
        var stopped = new ApiFailure("interrupted", "Cancelled by test");
        assertSame(stopped, assertThrows(ApiFailure.class, () -> TerrainScan.analyze(query, grid, () -> {
            if (calls.incrementAndGet() == 2) throw stopped;
        })));
    }

    private static TerrainScan.Column column(TerrainScan.Kind kind, int y, String id, boolean vegetation) {
        return new TerrainScan.Column(kind, y, id, vegetation);
    }

    private static TerrainScan.Column unknown(TerrainScan.Kind kind) {
        return TerrainScan.Column.unknown(kind);
    }

    private static TerrainScan.Column[][] grid(int side, TerrainScan.Column column) {
        var grid = new TerrainScan.Column[side][side];
        for (var row : grid) Arrays.fill(row, column);
        return grid;
    }

    private static TerrainScan.Result scan(TerrainScan.Query query, TerrainScan.Column[][] grid) {
        return TerrainScan.analyze(query, grid, () -> {});
    }
}
