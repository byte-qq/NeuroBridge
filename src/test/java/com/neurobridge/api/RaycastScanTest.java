package com.neurobridge.api;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RaycastScanTest {
    private static final double[] EYE = {-984, 71.6, 473};

    @Test
    void summarizesAllEightyRaysInWorldDirections() {
        var result = RaycastScan.scan(new RaycastScan.Query(16, 5, -1), EYE, ray -> {
            if (ray.pitch() == 0 && ray.heading() < 45) return hit(4.14, "minecraft:stone");
            if (ray.pitch() == 0 && ray.heading() > 340) return hit(2.84, "minecraft:oak_door");
            if (ray.pitch() == -35 && ray.heading() > 340) return RaycastScan.UNKNOWN;
            if (ray.pitch() == 35 && ray.heading() < 45) return hit(3, "minecraft:grass_block");
            return RaycastScan.MISS;
        });
        assertEquals(80, result.rays());
        assertEquals(8, result.rows().size());
        assertEquals(List.of("dir", "ahead", "up", "down", "block"), result.columns());
        assertArrayEquals(new Object[]{"N", 2.8, "?", 3.0, "minecraft:oak_door"}, result.rows().get(0));
        assertArrayEquals(new Object[]{"E", null, null, null, null}, result.rows().get(2));
    }

    @Test
    void detailsOnlyTheRequestedSectorAndReportsTheExactBlock() {
        var rays = new ArrayList<RaycastScan.Ray>();
        var result = RaycastScan.scan(new RaycastScan.Query(16, 2, RaycastScan.sector("e")), EYE, ray -> {
            rays.add(ray);
            return ray.pitch() != 0 ? RaycastScan.MISS : hit(5.2, "minecraft:water");
        });
        assertEquals(4, result.rays());
        assertEquals(List.of(new RaycastScan.Ray(78.75, 0), new RaycastScan.Ray(78.75, 35),
                new RaycastScan.Ray(101.25, 0), new RaycastScan.Ray(101.25, 35)), rays);
        assertArrayEquals(new Object[]{78.75, 0, 5.2, -980, 71, 474, "minecraft:water", "west"}, result.rows().get(0));
        assertArrayEquals(new Object[]{78.75, 35, null}, result.rows().get(1));
    }

    @Test
    void twoLayersUseThirtyTwoRaysAndMarkUnsampledDirections() {
        var result = RaycastScan.scan(new RaycastScan.Query(16, 2, -1), EYE, ray -> RaycastScan.MISS);
        assertEquals(32, result.rays());
        assertArrayEquals(new Object[]{"NW", null, "?", null, null}, result.rows().get(7));
        assertThrows(ApiFailure.class, () -> RaycastScan.sector("up"));
    }

    private static RaycastScan.Sample hit(double distance, String block) {
        return new RaycastScan.Sample(new RaycastScan.Hit(distance, -980, 71, 474, block, "west"), false);
    }
}
