package com.neurobridge.mcp;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ScreenshotTargetTest {
    @Test
    void acceptsAnOptionalFiniteWorldPosition() {
        assertNull(ScreenshotTarget.parse(null));
        assertEquals(new ScreenshotTarget(-930.5, 68.5, 471.5),
                ScreenshotTarget.parse(JsonParser.parseString("[-930.5,68.5,471.5]")));
        for (String invalid : new String[]{"null", "[]", "[1,2]", "[1,2,3,4]", "[1,\"2\",3]", "[1,2,1e1000]"}) {
            assertThrows(IllegalArgumentException.class, () -> ScreenshotTarget.parse(JsonParser.parseString(invalid)));
        }
    }

    @Test
    void aimsFromTheCameraInsteadOfTheWorldOrigin() {
        var target = new ScreenshotTarget(-9, 70, 5);
        var angles = target.from(-10, 69, 5, 0);
        assertEquals(-90, angles.yaw());
        assertEquals(-45, angles.pitch());

        var below = target.from(-9, 71, 5, 33);
        assertEquals(33, below.yaw());
        assertEquals(90, below.pitch());
        assertThrows(IllegalArgumentException.class, () -> target.from(-9, 70, 5, 0));
    }
}
