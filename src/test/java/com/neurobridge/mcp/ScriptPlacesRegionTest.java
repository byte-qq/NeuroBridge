package com.neurobridge.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import com.neurobridge.api.RegionBounds;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ScriptPlacesRegionTest {
    private static JsonArray parse(String json) {
        return JsonParser.parseString(json).getAsJsonArray();
    }

    @Test
    void namedRegionsAllowLargeBoxesWithinVerticalPolicy() {
        int maxH = RegionBounds.MAX_HORIZONTAL;
        int maxY = RegionBounds.MAX_VERTICAL;
        var large = ScriptPlaces.box(parse("[-100,-" + maxY + ",-100,100," + maxY + ",100]"));
        assertEquals(6, large.size());
        assertEquals(-maxY, large.get(1).getAsInt());
        assertEquals(maxY, large.get(4).getAsInt());

        var extreme = ScriptPlaces.box(parse("[" + (-maxH) + ",0," + (-maxH) + "," + maxH + ",0," + maxH + "]"));
        assertEquals(-maxH, extreme.get(0).getAsInt());
        assertEquals(maxH, extreme.get(3).getAsInt());
    }

    @Test
    void namedRegionsRejectReversedMalformedAndOutOfRangeBounds() {
        for (String bad : new String[]{
                "[0,0,0,0,0]",
                "[0,0,0,0,0,0,0]",
                "[1,0,0,0,0,0]",
                "[0,1,0,0,0,0]",
                "[1,0,1,0,0,0]",
                "[0,2049,0,0,2049,0]",
                "[0,-2049,0,0,-2049,0]",
                "[30000001,0,0,30000001,0,0]",
                "[0.5,0,0,1,0,0]",
                "[\"0\",0,0,1,0,0]"
        }) {
            assertThrows(IllegalArgumentException.class, () -> ScriptPlaces.box(parse(bad)), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> ScriptPlaces.box(null));
    }
}
