package com.neurobridge.mcp;

import com.neurobridge.mcp.XaeroAreaSearch.Spot;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class XaeroAreaSearchTest {
    @Test
    void combinesOffsetConditionsAndSkipsUnknownBlocksEvenForExclusions() {
        Map<Spot, String> blocks = new HashMap<>();
        for (int x = -17; x <= -15; x++) blocks.put(new Spot(x, 65, 0), "minecraft:gravel");
        blocks.put(new Spot(-16, 66, 0), "minecraft:air");
        blocks.put(new Spot(-15, 66, 0), "minecraft:water");
        var area = area(-18, -2, 5, new Spot(-17, 65, 0), new Spot(-16, 65, 0), new Spot(-15, 65, 0));
        var query = new XaeroAreaSearch.Query(-16, 0, 2, null, 3, List.of(
                new XaeroAreaSearch.At(0, 0, 0, Set.of("minecraft:gravel", "minecraft:dirt_path"), false),
                new XaeroAreaSearch.At(1, 0, 0, Set.of("minecraft:gravel"), false),
                new XaeroAreaSearch.At(0, 1, 0, Set.of("minecraft:water"), true)), List.of());

        var result = XaeroAreaSearch.search(query, -16, 0, area, points -> select(points, blocks));
        assertEquals(3, result.mappedColumns());
        assertEquals(List.of(new Spot(-16, 65, 0)), result.matches());
    }

    @Test
    void findsTheNearestAnchorWithDifferentMarkersAtTheirOwnMappedHeights() {
        Spot first = new Spot(0, 70, 0);
        Spot second = new Spot(1, 69, 0);
        Spot path = new Spot(2, 68, 0);
        Spot bell = new Spot(3, 73, 1);
        Spot hay = new Spot(2, 71, -1);
        var area = area(-4, -4, 9, first, second, path, bell, hay);
        Map<Spot, String> blocks = Map.of(first, "minecraft:grass_block", second, "minecraft:grass_block",
                path, "minecraft:dirt_path", bell, "minecraft:bell", hay, "minecraft:hay_block");
        var query = new XaeroAreaSearch.Query(0, 0, 2, null, 1, List.of(), List.of(
                new XaeroAreaSearch.Near(2, 1, Set.of("minecraft:bell")),
                new XaeroAreaSearch.Near(2, 2, Set.of("minecraft:dirt_path", "minecraft:hay_block"))));

        var result = XaeroAreaSearch.search(query, 0, 0, area, points -> select(points, blocks));
        assertEquals(3, result.mappedColumns());
        assertEquals(List.of(new Spot(1, 69, 0)), result.matches());
    }

    private static XaeroCache.Area area(int x, int z, int width, Spot... points) {
        int[] heights = new int[width * width];
        Arrays.fill(heights, XaeroCache.NO_HEIGHT);
        for (Spot point : points) {
            heights[(point.z() - z) * width + point.x() - x] = point.y();
        }
        return new XaeroCache.Area(x, z, width, heights);
    }

    private static Map<Spot, String> select(List<Spot> points, Map<Spot, String> available) {
        Map<Spot, String> blocks = new HashMap<>();
        for (Spot pos : points) {
            String block = available.get(pos);
            if (block != null) blocks.put(pos, block);
        }
        return blocks;
    }
}
