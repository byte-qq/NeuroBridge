package com.neurobridge.api;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SnapshotPayloadTest {
    @Test void agentStatusOnlyIncludesPollingFields() {
        JsonObject snapshot = JsonParser.parseString("""
                {"pos":{"x":1.025,"y":64,"z":0},"hp":20,"hunger":20,"lightLevel":15,"phase":"day",
                 "timeOfDay":0,"blocks":[],"passive":[],"hostile":[],
                 "inventory":[{"id":"minecraft:bread","count":16},{"id":"minecraft:stick","count":4}]}
                """).getAsJsonObject();
        JsonObject guard = new JsonObject();
        guard.addProperty("state", "idle");

        JsonObject out = SnapshotPayload.agent(snapshot, guard);
        assertEquals(2, out.getAsJsonObject("inventory").get("types").getAsInt());
        assertEquals(20, out.getAsJsonObject("inventory").get("count").getAsInt());
        assertEquals("idle", out.getAsJsonObject("combat").get("state").getAsString());
        assertFalse(out.has("hostile"));
        assertFalse(out.has("blocks"));
        assertFalse(out.has("passive"));
    }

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

    @Test void rawLightLayersStayOutOfTheMcpSnapshot() {
        JsonObject snapshot = JsonParser.parseString("""
                {"pos":{"x":0,"y":64,"z":0},"hp":20,"lightLevel":4,
                 "skyLight":15,"blockLight":0,"skyDarkening":11,
                 "blocks":[],"passive":[],"hostile":[],"inventory":[]}
                """).getAsJsonObject();

        JsonObject out = SnapshotPayload.world(snapshot);
        assertEquals(4, out.get("lightLevel").getAsInt());
        assertFalse(out.has("skyLight"));
        assertFalse(out.has("blockLight"));
        assertFalse(out.has("skyDarkening"));
    }
}
