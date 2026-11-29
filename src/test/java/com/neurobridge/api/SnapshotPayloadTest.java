package com.neurobridge.api;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SnapshotPayloadTest {
    @Test void groupsPassiveMobsAndCapsNearestHostiles() {
        JsonObject snapshot = JsonParser.parseString("""
                {"pos":{"x":-12.278,"y":63,"z":4.004},"hp":19.375,
                 "passive":[{"id":"minecraft:chicken","distance":2.52},{"id":"farm:chicken","distance":3.91},
                            {"id":"minecraft:chicken","distance":1.24}],
                 "hostile":[{"id":"minecraft:zombie","distance":1.123},{"id":"minecraft:skeleton","distance":2},
                            {"id":"minecraft:zombie","distance":3},{"id":"minecraft:zombie","distance":4},
                            {"id":"minecraft:zombie","distance":5},{"id":"minecraft:zombie","distance":6}],
                 "blocks":[],"inventory":[{"id":"minecraft:bread","count":5},{"id":"food:bread","count":6}]}
                """).getAsJsonObject();

        JsonObject out = SnapshotPayload.world(snapshot);
        assertEquals(5, out.getAsJsonArray("hostile").size());
        assertEquals(1, out.get("more").getAsInt());
        assertEquals(1.1, out.getAsJsonArray("hostile").get(0).getAsJsonObject().get("distance").getAsDouble());
        assertEquals(2, out.getAsJsonArray("passive").size());
        JsonObject chicken = out.getAsJsonArray("passive").get(0).getAsJsonObject();
        assertEquals("chicken", chicken.get("id").getAsString());
        assertEquals(2, chicken.get("count").getAsInt());
        assertEquals(1.2, chicken.get("nearest").getAsDouble());
        assertFalse(out.has("blocks"));
        assertEquals(-12.3, out.getAsJsonObject("pos").get("x").getAsDouble());
        assertEquals(19.4, out.get("hp").getAsDouble());
        assertEquals("bread", out.getAsJsonArray("inventory").get(0).getAsJsonObject().get("id").getAsString());
        assertEquals("food:bread", out.getAsJsonArray("inventory").get(1).getAsJsonObject().get("id").getAsString());
    }
}
