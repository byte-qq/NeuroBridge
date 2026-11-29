package com.neurobridge.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BlockFaceSamplesTest {
    @Test
    void coversAllSixFacesFromInsideTheShape() {
        var points = BlockFaceSamples.POINTS;
        assertEquals(new BlockFaceSamples.Point(0.5, 0.5, 0.5), points.get(0));
        assertTrue(points.stream().allMatch(p -> inside(p.x()) && inside(p.y()) && inside(p.z())));
        for (double face : new double[]{0.02, 0.98}) {
            assertEquals(9, points.stream().filter(p -> p.x() == face).count());
            assertEquals(9, points.stream().filter(p -> p.y() == face).count());
            assertEquals(9, points.stream().filter(p -> p.z() == face).count());
        }
    }

    private static boolean inside(double coordinate) {
        return coordinate > 0 && coordinate < 1;
    }
}
