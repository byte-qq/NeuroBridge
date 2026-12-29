package com.neurobridge.mcp;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.neurobridge.api.ApiFailure;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class StatusDeltaTest {
    private static JsonObject json(String raw) {
        return JsonParser.parseString(raw).getAsJsonObject();
    }

    @Test
    void validatesFieldsSinceAndChatCursorBeforeExpensiveWork() {
        for (String badFields : List.of(
                "{\"fields\":\"\"}",
                "{\"fields\":\"pos,unknown\"}",
                "{\"fields\":123}")) {
            assertThrows(IllegalArgumentException.class, () -> StatusDelta.requestedFields(json(badFields)), badFields);
        }
        assertEquals(StatusDelta.FIELDS, StatusDelta.requestedFields(json("{}")));
        assertEquals(Set.of("pos", "hp"), StatusDelta.requestedFields(json("{\"fields\":\"pos,hp\"}")));

        assertThrows(IllegalArgumentException.class, () -> StatusDelta.validateSince(json("{\"since\":\"\"}")));
        assertThrows(IllegalArgumentException.class, () -> StatusDelta.validateSince(json("{\"since\":1}")));
        assertDoesNotThrow(() -> StatusDelta.validateSince(json("{\"since\":\"0\"}")));

        assertEquals("invalid_argument", assertThrows(ApiFailure.class,
                () -> ChatInbox.validateSummaryCursor(json("{\"chatAfterId\":\"bad\"}"))).reason());
        assertDoesNotThrow(() -> ChatInbox.validateSummaryCursor(
                json("{\"chatAfterId\":\"11111111-1111-1111-1111-111111111111:0\"}")));
    }

    @Test
    void selectiveProjectionMatchesFullProjectionAcrossUnchangedChangedRemovedFieldAndWorldChanges() {
        StatusDelta fullDelta = new StatusDelta();
        StatusDelta narrowDelta = new StatusDelta();
        Object world1 = new Object();
        Object world2 = new Object();

        JsonObject tick1Full = json("{\"pos\":{\"x\":1.0,\"y\":64.0,\"z\":2.0},\"hp\":20.0,\"biome\":\"minecraft:plains\",\"hostile\":[{\"id\":\"zombie\",\"distance\":3.2}]}");
        JsonObject tick1Narrow = json("{\"pos\":{\"x\":1.0,\"y\":64.0,\"z\":2.0},\"hostile\":[{\"id\":\"zombie\",\"distance\":3.2}]}");

        JsonObject r1Full = fullDelta.project(world1, tick1Full, json("{\"fields\":\"pos,hostile\",\"since\":\"0\"}"));
        JsonObject r1Narrow = narrowDelta.project(world1, tick1Narrow, Set.of("pos", "hostile"), json("{\"fields\":\"pos,hostile\",\"since\":\"0\"}"));
        assertTrue(r1Narrow.get("reset").getAsBoolean());
        assertEquals(r1Full.get("pos"), r1Narrow.get("pos"));
        assertEquals(r1Full.get("hostile"), r1Narrow.get("hostile"));

        // Unchanged data -> only rev, preserves rev token.
        String rev1Full = r1Full.get("rev").getAsString();
        String rev1Narrow = r1Narrow.get("rev").getAsString();
        JsonObject r2Full = fullDelta.project(world1, tick1Full, json("{\"fields\":\"pos,hostile\",\"since\":\"" + rev1Full + "\"}"));
        JsonObject r2Narrow = narrowDelta.project(world1, tick1Narrow, Set.of("pos", "hostile"), json("{\"fields\":\"pos,hostile\",\"since\":\"" + rev1Narrow + "\"}"));
        assertEquals(rev1Narrow, r2Narrow.get("rev").getAsString());
        assertEquals(1, r2Narrow.size());
        assertEquals(r2Full.keySet(), r2Narrow.keySet());

        // Hostile disappears, pos changes -> hostile becomes explicit JsonNull removal delta.
        JsonObject tick3Full = json("{\"pos\":{\"x\":2.0,\"y\":64.0,\"z\":2.0},\"hp\":19.0,\"biome\":\"minecraft:plains\"}");
        JsonObject tick3Narrow = json("{\"pos\":{\"x\":2.0,\"y\":64.0,\"z\":2.0}}");
        JsonObject r3Full = fullDelta.project(world1, tick3Full, json("{\"fields\":\"pos,hostile\",\"since\":\"" + rev1Full + "\"}"));
        JsonObject r3Narrow = narrowDelta.project(world1, tick3Narrow, Set.of("pos", "hostile"), json("{\"fields\":\"pos,hostile\",\"since\":\"" + rev1Narrow + "\"}"));
        assertEquals(r3Full.get("pos"), r3Narrow.get("pos"));
        assertEquals(JsonNull.INSTANCE, r3Narrow.get("hostile"));
        assertFalse(r3Narrow.has("hp"));

        // Field-set change resets stream.
        String rev3Narrow = r3Narrow.get("rev").getAsString();
        JsonObject tick4 = json("{\"pos\":{\"x\":2.0,\"y\":64.0,\"z\":2.0},\"hp\":19.0}");
        JsonObject r4 = narrowDelta.project(world1, tick4, Set.of("pos", "hp"), json("{\"fields\":\"pos,hp\",\"since\":\"" + rev3Narrow + "\"}"));
        assertTrue(r4.get("reset").getAsBoolean());
        assertEquals(19.0, r4.get("hp").getAsDouble());

        // World change resets stream.
        String rev4 = r4.get("rev").getAsString();
        JsonObject r5 = narrowDelta.project(world2, tick4, Set.of("pos", "hp"), json("{\"fields\":\"pos,hp\",\"since\":\"" + rev4 + "\"}"));
        assertTrue(r5.get("reset").getAsBoolean());
        assertNotEquals(rev4, r5.get("rev").getAsString());

        // Unfiltered and since-only preserve full status / full field-set identity; script/status keeps startedAtMs.
        assertSame(tick1Full, narrowDelta.project(world2, tick1Full, StatusDelta.FIELDS, json("{}")));
        JsonObject emptyProjection = narrowDelta.project(world2, tick1Full, Set.of(), json("{}"));
        assertEquals(0, emptyProjection.size());
        JsonObject sinceOnly = narrowDelta.project(world2, tick1Full, json("{\"since\":\"0\"}"));
        assertTrue(sinceOnly.get("reset").getAsBoolean());
        assertEquals("minecraft:plains", sinceOnly.get("biome").getAsString());
        assertTrue(sinceOnly.has("rev"));
        assertFalse(tick1Full.has("rev"));
        assertEquals(12, StatusDelta.FIELDS.size());

        JsonObject scriptStatus = json("{\"running\":true,\"startedAtMs\":42}");
        JsonObject scriptDelta = narrowDelta.stream(world2, "script/status", scriptStatus, json("{\"since\":\"0\"}"));
        assertEquals(42L, scriptDelta.get("startedAtMs").getAsLong());
    }
}
