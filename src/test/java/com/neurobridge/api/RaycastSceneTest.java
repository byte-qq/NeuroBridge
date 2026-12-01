package com.neurobridge.api;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RaycastSceneTest {
    @Test
    void joinsObservedWallPointsAndPreservesTheExactGlassFeature() {
        var result = RaycastScene.scan(24, 5, new double[]{-933.2, 67.6, 486}, -90, ray -> {
            if (ray.heading() == 258.75 && ray.pitch() == 0) return wall(4.9, 67, 486, "minecraft:cobblestone");
            if (ray.heading() == 281.25 && ray.pitch() == 0) return wall(5, 67, 485, "minecraft:cobblestone");
            if (ray.heading() == 281.25 && ray.pitch() == -15) return wall(5.2, 68, 485, "minecraft:cobblestone");
            if (ray.heading() == 236.25 && ray.pitch() == 0) return wall(6.3, 67, 489, "minecraft:glass_pane");
            if (ray.pitch() == 35) return new RaycastScan.Sample(
                    new RaycastScan.Hit(2.8, -934, 65, 486, "minecraft:gravel", "up", false), false);
            return RaycastScan.MISS;
        }, List::of);
        assertEquals(90, result.heading());
        var surface = result.surfaces().get(1);
        assertEquals("wall", surface.kind());
        assertEquals("W", surface.dir());
        assertEquals(4, surface.samples());
        assertArrayEquals(new int[]{-939, 67, 485}, surface.observedBounds()[0]);
        assertArrayEquals(new int[]{-939, 68, 489}, surface.observedBounds()[1]);
        assertArrayEquals(new int[]{-939, 67, 489}, surface.features().get(0).pos());
        assertEquals(1, result.surfaces().get(0).samples());
    }

    @Test
    void refinesTheBoundaryAndDoesNotDescribeUnknownBearingsAsOpen() {
        var rays = new ArrayList<RaycastScan.Ray>();
        var result = RaycastScene.scan(24, 2, new double[]{0, 65.6, 0}, 0, ray -> {
            rays.add(ray);
            if (ray.pitch() != 0) return RaycastScan.MISS;
            if (ray.heading() == 348.75 || ray.heading() == 0) return wall(4, 67, 486, "minecraft:stone");
            if (ray.heading() == 78.75) return RaycastScan.UNKNOWN;
            return RaycastScan.MISS;
        }, () -> List.of(new RaycastScene.VisibleEntity("minecraft:villager", "S", new double[]{0, 64, 8}, 8)));
        assertTrue(rays.contains(new RaycastScan.Ray(0, 0)));
        assertEquals(34, result.rays());
        assertEquals(34, rays.size());
        assertEquals(List.of("E"), result.unknownDirections());
        assertFalse(result.openDirections().stream().anyMatch(open -> open.dir().equals("E") || open.dir().equals("N")));
        assertTrue(result.openDirections().stream().anyMatch(open -> open.dir().equals("S") && open.clearTo() == 24));
        assertTrue(result.depthChanges().stream().anyMatch(change -> change.nearBearing() == 0
                && change.farBearing() == 11.25 && change.farClearTo() == 24));
        assertEquals("minecraft:villager", result.visibleEntities().get(0).type());
    }

    private static RaycastScan.Sample wall(double distance, int y, int z, String block) {
        return new RaycastScan.Sample(new RaycastScan.Hit(distance, -939, y, z, block, "east", false), false);
    }
}
