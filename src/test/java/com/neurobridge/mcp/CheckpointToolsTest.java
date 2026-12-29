package com.neurobridge.mcp;

import com.google.gson.JsonParser;
import com.neurobridge.mcp.CheckpointTools.Coordinates;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CheckpointToolsTest {
    @Test
    void allCoordinatesAreOptionalTogether() {
        assertNull(coordinates("{}"));
        assertEquals(new Coordinates(-3, -20, 41), coordinates("""
                {"x":-3,"y":-20,"z":41}
                """));
    }

    @Test
    void rejectsPartialFractionalAndNonNumericCoordinates() {
        for (String args : List.of(
                "{\"x\":1}",
                "{\"x\":2.5,\"y\":1,\"z\":1}",
                "{\"x\":2147483648,\"y\":1,\"z\":1}",
                "{\"x\":null,\"y\":1,\"z\":1}",
                "{\"x\":\"1\",\"y\":1,\"z\":1}")) {
            assertThrows(IllegalArgumentException.class, () -> coordinates(args), args);
        }
    }

    private static Coordinates coordinates(String args) {
        return CheckpointTools.coordinates(JsonParser.parseString(args).getAsJsonObject());
    }
}
