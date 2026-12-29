package com.neurobridge.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class StorageInputTest {
    private static JsonObject json(String raw) {
        return JsonParser.parseString(raw).getAsJsonObject();
    }

    @Test
    void inspectAcceptsDefaultsAliasesCoordinatesAndSummary() {
        var defaults = StorageInput.parseInspect(json("{}"));
        assertEquals(new StorageInput.InspectArgs(24, 24, 60, true, false, null, null, null), defaults);

        var scanAlias = StorageInput.parseInspect(json(
                "{\"action\":\"scan\",\"radius\":12,\"limit\":8,\"seconds\":45,\"walk\":false,\"summary\":true,\"x\":10,\"y\":64,\"z\":-20}"));
        assertEquals(new StorageInput.InspectArgs(12, 8, 45, false, true, 10, 64, -20), scanAlias);

        var timeoutPrecedence = StorageInput.parseInspect(json(
                "{\"action\":\"inspect\",\"timeout\":10,\"seconds\":280}"));
        assertEquals(10, timeoutPrecedence.timeout());
    }

    @Test
    void inspectRejectsUnknownMalformedAndPartialCoordinates() {
        for (String payload : List.of(
                "{\"action\":\"take\"}",
                "{\"radius\":0}",
                "{\"radius\":65}",
                "{\"radius\":1.5}",
                "{\"limit\":0}",
                "{\"limit\":65}",
                "{\"timeout\":0}",
                "{\"timeout\":281}",
                "{\"seconds\":281}",
                "{\"timeout\":10,\"seconds\":281}",
                "{\"walk\":\"true\"}",
                "{\"summary\":\"true\"}",
                "{\"summary\":null}",
                "{\"x\":10,\"y\":64}",
                "{\"x\":10,\"z\":20}",
                "{\"x\":10.5,\"y\":64,\"z\":20}",
                "{\"x\":10,\"y\":2049,\"z\":20}",
                "{\"scanId\":\"v1\"}",
                "{\"items\":[\"coal\"]}",
                "{\"compact\":true}",
                "{\"unknown\":1}"
        )) {
            assertThrows(IllegalArgumentException.class, () -> StorageInput.parseInspect(json(payload)), payload);
        }
    }

    @Test
    void takeAcceptsValidPayloadsAndLegacyAliases() {
        UUID runId = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee");
        var basic = StorageInput.parseTake(json(
                "{\"action\":\"take\",\"scanId\":\"v1\",\"items\":{\"bread\":6,\"iron_ingot\":3},\"seconds\":45}"));
        assertEquals("v1", basic.scanId());
        assertEquals(Map.of("bread", 6, "iron_ingot", 3), basic.rawItems());
        assertNull(basic.runId());
        assertEquals(45, basic.timeout());

        var withRunId = StorageInput.parseTake(json(
                "{\"scanId\":\"v1\",\"items\":{\"coal\":2304},\"runId\":\"" + runId + "\",\"timeout\":15,\"seconds\":280}"));
        assertEquals(runId, withRunId.runId());
        assertEquals(15, withRunId.timeout());

        var nullRunId = StorageInput.parseTake(json(
                "{\"scanId\":\"v1\",\"items\":{\"coal\":1},\"runId\":null}"));
        assertNull(nullRunId.runId());
        assertEquals(90, nullRunId.timeout());
    }

    @Test
    void takeRejectsMissingMalformedAndCrossActionFields() {
        for (String payload : List.of(
                "{}",
                "{\"items\":{\"bread\":1}}",
                "{\"scanId\":\"\",\"items\":{\"bread\":1}}",
                "{\"scanId\":123,\"items\":{\"bread\":1}}",
                "{\"scanId\":\"v1\"}",
                "{\"scanId\":\"v1\",\"items\":{}}",
                "{\"scanId\":\"v1\",\"items\":[\"bread\"]}",
                "{\"scanId\":\"v1\",\"items\":{\"bread\":0}}",
                "{\"scanId\":\"v1\",\"items\":{\"bread\":2305}}",
                "{\"scanId\":\"v1\",\"items\":{\"bread\":1.5}}",
                "{\"scanId\":\"v1\",\"items\":{\"bread\":\"1\"}}",
                "{\"scanId\":\"v1\",\"items\":{\"\":1}}",
                "{\"scanId\":\"v1\",\"items\":{\"bread\":1},\"runId\":\"not-a-uuid\"}",
                "{\"scanId\":\"v1\",\"items\":{\"bread\":1},\"timeout\":281}",
                "{\"scanId\":\"v1\",\"items\":{\"bread\":1},\"seconds\":0}",
                "{\"scanId\":\"v1\",\"items\":{\"bread\":1},\"radius\":10}",
                "{\"scanId\":\"v1\",\"items\":{\"bread\":1},\"summary\":true}",
                "{\"scanId\":\"v1\",\"items\":{\"bread\":1},\"action\":\"inspect\"}"
        )) {
            assertThrows(IllegalArgumentException.class, () -> StorageInput.parseTake(json(payload)), payload);
        }
    }

    @Test
    void findRejectsCrossActionAndUnknownParameters() {
        for (String payload : List.of(
                "{\"action\":\"find\",\"item\":\"coal\",\"scanId\":\"v1\"}",
                "{\"action\":\"find\",\"item\":\"coal\",\"summary\":true}",
                "{\"action\":\"find\",\"item\":\"coal\",\"compact\":\"true\"}",
                "{\"action\":\"find\",\"item\":\"coal\",\"extra\":1}"
        )) {
            assertThrows(IllegalArgumentException.class, () -> StorageQuery.parse(json(payload)), payload);
        }
        assertDoesNotThrow(() -> StorageQuery.parse(json("{\"items\":[\"coal\"],\"compact\":true,\"limit\":5}")));
    }
}
