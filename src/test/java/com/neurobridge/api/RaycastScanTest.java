package com.neurobridge.api;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RaycastScanTest {
    private static final double[] EYE = {-984, 71.6, 473};

    @Test
    void summarizesAllEightyRaysInWorldDirections() {
        var result = RaycastScan.scan(new RaycastScan.Query(16, 5, -1, false), EYE, 90, ray -> {
            if (ray.pitch() == 0 && ray.heading() < 45) return hit(4.14, "minecraft:stone");
            if (ray.pitch() == 0 && ray.heading() > 340) return hit(2.84, "minecraft:oak_door");
            if (ray.pitch() == -35 && ray.heading() > 340) return RaycastScan.UNKNOWN;
            if (ray.pitch() == 35 && ray.heading() < 45) return hit(3, "minecraft:grass_block");
            return RaycastScan.MISS;
        });
        assertEquals(270, result.heading());
        assertEquals(80, result.rays());
        assertEquals(8, result.rows().size());
        assertEquals(List.of("dir", "ahead", "up", "down", "block"), result.columns());
        assertArrayEquals(new Object[]{"N", 2.8, "?", 3.0, "minecraft:oak_door"}, result.rows().get(0));
        assertArrayEquals(new Object[]{"E", null, null, null, null}, result.rows().get(2));
    }

    @Test
    void detailsOnlyTheRequestedSectorAndReportsTheExactBlock() {
        var rays = new ArrayList<RaycastScan.Ray>();
        var result = RaycastScan.scan(new RaycastScan.Query(16, 2, RaycastScan.sector("e"), false), EYE, -90, ray -> {
            rays.add(ray);
            return ray.pitch() != 0 ? RaycastScan.MISS : hit(5.2, "minecraft:water");
        });
        assertEquals(90, result.heading());
        assertEquals(4, result.rays());
        assertEquals(List.of(new RaycastScan.Ray(78.75, 0), new RaycastScan.Ray(78.75, 35),
                new RaycastScan.Ray(101.25, 0), new RaycastScan.Ray(101.25, 35)), rays);
        assertArrayEquals(new Object[]{78.75, 0, 5.2, -980, 71, 474, "minecraft:water", "west"}, result.rows().get(0));
        assertArrayEquals(new Object[]{78.75, 35, null}, result.rows().get(1));
    }

    @Test
    void twoLayersUseThirtyTwoRaysAndMarkUnsampledDirections() {
        var result = RaycastScan.scan(new RaycastScan.Query(16, 2, -1, false), EYE, 0, ray -> RaycastScan.MISS);
        assertEquals(180, result.heading());
        assertEquals(32, result.rays());
        assertArrayEquals(new Object[]{"NW", null, "?", null, null}, result.rows().get(7));
        assertThrows(ApiFailure.class, () -> RaycastScan.sector("up"));
    }

    @Test
    void normalizesCameraHeadingAfterMultipleTurnsAndRounding() {
        var query = new RaycastScan.Query(16, 2, -1, false);
        assertEquals(359.9, RaycastScan.scan(query, EYE, -180.12, ray -> RaycastScan.MISS).heading());
        assertEquals(0, RaycastScan.scan(query, EYE, 539.96, ray -> RaycastScan.MISS).heading());
    }

    @Test
    void geometryPreservesBothBearingsAndRanksRealDepthChanges() {
        List<RaycastScan.Ray> rays = new ArrayList<>();
        var query = new RaycastScan.Query(16, 5, -1, true);
        var result = RaycastScan.scan(query, EYE, -180, ray -> {
            rays.add(ray);
            if (ray.pitch() != 0) return RaycastScan.MISS;
            if (ray.heading() == 348.75) return hit(4, "minecraft:stone");
            if (ray.heading() == 56.25) return RaycastScan.UNKNOWN;
            if (ray.heading() == 78.75) return hit(9, "minecraft:oak_planks");
            return RaycastScan.MISS;
        });
        assertEquals(80, rays.size());
        assertEquals(List.of("dir", "left", "right", "up", "down"), result.columns());
        assertArrayEquals(new Object[]{"N", 4.0, null, null, null}, result.rows().get(0));
        assertArrayEquals(new Object[]{"NE", null, "?", null, null}, result.rows().get(1));
        assertArrayEquals(new double[]{348.75, 11.25, 12}, result.geometry().changes().get(0));
        assertArrayEquals(new double[]{348.75, 326.25, 12}, result.geometry().changes().get(1));
        assertFalse(result.geometry().changes().stream().anyMatch(change -> change[1] == 56.25));
    }

    @Test
    void geometryKeepsDifferentMaterialsWhileCondensingNearbyHitsOnOneWall() {
        var query = new RaycastScan.Query(16, 2, -1, true);
        var result = RaycastScan.scan(query, EYE, -180, ray -> {
            if (ray.pitch() != 0) return RaycastScan.MISS;
            if (ray.heading() == 258.75) return westWall(4.9, 486, "minecraft:cobblestone");
            if (ray.heading() == 281.25) return westWall(5, 485, "minecraft:cobblestone");
            if (ray.heading() == 236.25) return westWall(6.3, 489, "minecraft:glass_pane");
            return RaycastScan.MISS;
        });
        var hits = result.geometry().hits();
        assertEquals(2, hits.size());
        assertArrayEquals(new Object[]{258.75, 4.9, -939, 67, 486, "minecraft:cobblestone", "east"}, hits.get(0));
        assertArrayEquals(new Object[]{236.25, 6.3, -939, 67, 489, "minecraft:glass_pane", "east"}, hits.get(1));
        assertEquals(32, result.rays());
    }

    @Test void sightUsesWorldHeadingsAndDistinguishesUnloadedFromClear() {
        var rays = new ArrayList<RaycastScan.Ray>();
        var sight = RaycastScan.sight(ray -> {
            rays.add(ray);
            return switch ((int) ray.heading()) {
                case 0 -> hit(1.24, "minecraft:stone");
                case 90 -> RaycastScan.UNKNOWN;
                case 225 -> hit(4.5, "mod:ore");
                case 270 -> hit(2.1, "minecraft:water");
                default -> RaycastScan.MISS;
            };
        });
        assertEquals(8, rays.size());
        for (int i=0; i<8; i++) assertEquals(new RaycastScan.Ray(i*45,0), rays.get(i));
        assertEquals("stone@1.2", sight.get("N").getAsString());
        assertEquals("?", sight.get("E").getAsString());
        assertEquals("clear@8", sight.get("S").getAsString());
        assertEquals("mod:ore@4.5", sight.get("SW").getAsString());
        assertEquals("water@2.1", sight.get("W").getAsString());
    }

    private static RaycastScan.Sample westWall(double distance, int z, String block) {
        return new RaycastScan.Sample(new RaycastScan.Hit(distance, -939, 67, z, block, "east", false), false);
    }

    private static RaycastScan.Sample hit(double distance, String block) {
        return new RaycastScan.Sample(new RaycastScan.Hit(distance, -980, 71, 474, block, "west", false), false);
    }
}
