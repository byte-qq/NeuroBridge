package com.neurobridge.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class McpServerInputTest {
    private static JsonObject json(String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }

    @Test
    void gotoUsesServerDefaultsAndPreservesFractionalTimeouts() {
        var defaults = McpInput.parseGotoArgs(json("{\"x\":10,\"y\":64,\"z\":-20}"), 120);
        assertEquals(new McpInput.GotoArgs(10, 64, -20, 2, 60.0, 5.0, false), defaults);

        var custom = McpInput.parseGotoArgs(json(
                "{\"x\":1,\"y\":2,\"z\":3,\"radius\":0,\"timeoutSeconds\":12.5,\"stallSeconds\":0,\"keepRunning\":true}"), 120);
        assertEquals(new McpInput.GotoArgs(1, 2, 3, 0, 12.5, 0.0, true), custom);
    }

    @Test
    void gotoRejectsJunkOverflowNegativeRadiusAndBadTimeouts() {
        for (String payload : List.of(
                "{\"x\":1,\"y\":2}",
                "{\"x\":1.5,\"y\":2,\"z\":3}",
                "{\"x\":\"1\",\"y\":2,\"z\":3}",
                "{\"x\":2147483648,\"y\":2,\"z\":3}",
                "{\"x\":-2147483649,\"y\":2,\"z\":3}",
                "{\"x\":1,\"y\":2,\"z\":3,\"radius\":-1}",
                "{\"x\":1,\"y\":2,\"z\":3,\"radius\":1.5}",
                "{\"x\":1,\"y\":2,\"z\":3,\"radius\":2147483648}",
                "{\"x\":1,\"y\":2,\"z\":3,\"timeoutSeconds\":0.5}",
                "{\"x\":1,\"y\":2,\"z\":3,\"timeoutSeconds\":601}",
                "{\"x\":1,\"y\":2,\"z\":3,\"timeoutSeconds\":120}",
                "{\"x\":1,\"y\":2,\"z\":3,\"timeoutSeconds\":1e309}",
                "{\"x\":1,\"y\":2,\"z\":3,\"timeoutSeconds\":\"30\"}",
                "{\"x\":1,\"y\":2,\"z\":3,\"stallSeconds\":-0.5}",
                "{\"x\":1,\"y\":2,\"z\":3,\"stallSeconds\":1e309}",
                "{\"x\":1,\"y\":2,\"z\":3,\"keepRunning\":\"true\"}"
        )) {
            assertThrows(IllegalArgumentException.class,
                    () -> McpInput.parseGotoArgs(json(payload), 120), payload);
        }
    }

    @Test
    void scrollOmitsFallbackAndValidatesCoordinatePairAndFramebufferBounds() {
        var cursorScroll = McpInput.parseScrollArgs(json("{\"clicks\":-1.5}"), (x, y) -> false);
        assertEquals(new McpInput.ScrollArgs(-1.5, null, null), cursorScroll);

        var pixelScroll = McpInput.parseScrollArgs(json("{\"clicks\":1,\"x\":640,\"y\":360}"),
                (x, y) -> x >= 0 && y >= 0 && x < 1920 && y < 1080);
        assertEquals(new McpInput.ScrollArgs(1.0, 640, 360), pixelScroll);

        for (String payload : List.of(
                "{}",
                "{\"clicks\":1e309}",
                "{\"clicks\":\"1\"}",
                "{\"clicks\":1,\"x\":500}",
                "{\"clicks\":1,\"y\":500}",
                "{\"clicks\":1,\"x\":-1,\"y\":100}",
                "{\"clicks\":1,\"x\":1920,\"y\":100}",
                "{\"clicks\":1,\"x\":100,\"y\":1080}",
                "{\"clicks\":1,\"x\":10.5,\"y\":100}",
                "{\"clicks\":1,\"x\":2147483648,\"y\":100}"
        )) {
            assertThrows(IllegalArgumentException.class,
                    () -> McpInput.parseScrollArgs(json(payload),
                            (x, y) -> x >= 0 && y >= 0 && x < 1920 && y < 1080),
                    payload);
        }
    }

    @Test
    void refillSupportsLegacyExpectedEmptyCheckedExchangeAndRejectsMalformedGuards() {
        var legacy = McpInput.parseRefillArgs(json("{\"slot\":0}"));
        assertEquals(new McpInput.RefillArgs(0, null, null, false), legacy);
        assertEquals("mc.inv.refillSlot(0, null)", McpInput.refillCall(legacy));

        var legacyItem = McpInput.parseRefillArgs(json("{\"slot\":8,\"item\":\"stone\"}"));
        assertEquals("mc.inv.refillSlot(8, \"stone\")", McpInput.refillCall(legacyItem));

        var emptySlot = McpInput.parseRefillArgs(json("{\"slot\":2,\"item\":\"torch\",\"expectedId\":\"\"}"));
        assertEquals("mc.inv.refillSlot(2, \"torch\", \"\")", McpInput.refillCall(emptySlot));

        var checkedNoExchange = McpInput.parseRefillArgs(json("{\"slot\":3,\"item\":\"planks\",\"expectedId\":\"minecraft:dirt\",\"exchange\":false}"));
        assertEquals("mc.inv.refillSlot(3, \"planks\", \"minecraft:dirt\")", McpInput.refillCall(checkedNoExchange));

        var exchange = McpInput.parseRefillArgs(json("{\"slot\":1,\"item\":\"iron_axe\",\"expectedId\":\"minecraft:iron_pickaxe\",\"exchange\":true}"));
        assertEquals("mc.inv.refillSlot(1, \"iron_axe\", \"minecraft:iron_pickaxe\", true)", McpInput.refillCall(exchange));

        // Escaping test through real GraalJS parser/eval.
        var tricky = new McpInput.RefillArgs(4, "a\"b\\c\n\u2028", "x'y\u2029", true);
        String call = McpInput.refillCall(tricky);
        try (var ctx = org.graalvm.polyglot.Context.newBuilder("js").build()) {
            String echoed = ctx.eval("js",
                    "var mc={inv:{refillSlot:function(){return JSON.stringify(Array.prototype.slice.call(arguments));}}};" + call).asString();
            var arr = JsonParser.parseString(echoed).getAsJsonArray();
            assertEquals(4, arr.size());
            assertEquals(4, arr.get(0).getAsInt());
            assertEquals("a\"b\\c\n\u2028", arr.get(1).getAsString());
            assertEquals("x'y\u2029", arr.get(2).getAsString());
            assertTrue(arr.get(3).getAsBoolean());
        }

        for (String payload : List.of(
                "{}",
                "{\"slot\":-1}",
                "{\"slot\":9}",
                "{\"slot\":1.5}",
                "{\"slot\":\"0\"}",
                "{\"slot\":true}",
                "{\"slot\":null}",
                "{\"slot\":0,\"item\":\"\"}",
                "{\"slot\":0,\"item\":\"   \"}",
                "{\"slot\":0,\"item\":123}",
                "{\"slot\":0,\"item\":null}",
                "{\"slot\":0,\"expectedId\":null}",
                "{\"slot\":0,\"expectedId\":false}",
                "{\"slot\":0,\"expectedId\":42}",
                "{\"slot\":0,\"expectedId\":[]}",
                "{\"slot\":0,\"exchange\":\"true\"}",
                "{\"slot\":0,\"exchange\":1}",
                "{\"slot\":0,\"exchange\":null}",
                "{\"slot\":0,\"item\":\"stone\",\"exchange\":true}",
                "{\"slot\":0,\"expectedId\":\"dirt\",\"exchange\":true}",
                "{\"slot\":0,\"exchange\":true}"
        )) {
            assertThrows(IllegalArgumentException.class,
                    () -> McpInput.parseRefillArgs(json(payload)), payload);
        }
    }
}
