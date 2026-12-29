package com.neurobridge.script;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.neurobridge.api.ApiFailure;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Characterizes current GraalJS MCP expressions for inv/furnaceStatus and player/canInteract
 * against direct Java JsonObject serialization before any McpServer routing change.
 */
@Timeout(30)
class ManagedReadCharacterizationTest {
    private static final Gson MCP_GSON = new GsonBuilder().disableHtmlEscaping().create();

    private static final AtomicReference<JsonObject> FURNACE_FIXTURE = new AtomicReference<>();
    private static final AtomicReference<Object[]> FURNACE_ARGS = new AtomicReference<>();
    private static final AtomicReference<RuntimeException> FURNACE_ERROR = new AtomicReference<>();

    private static final AtomicReference<JsonObject> INTERACT_FIXTURE = new AtomicReference<>();
    private static final AtomicReference<Object[]> INTERACT_ARGS = new AtomicReference<>();
    private static final AtomicReference<RuntimeException> INTERACT_ERROR = new AtomicReference<>();

    private static final GraalBackend BACKEND = new GraalBackend(Map.of(
            "mc.inv.furnaceStatus", args -> {
                FURNACE_ARGS.set(args);
                RuntimeException err = FURNACE_ERROR.getAndSet(null);
                if (err != null) throw err;
                return FURNACE_FIXTURE.get();
            },
            "mc.player.canInteract", args -> {
                INTERACT_ARGS.set(args);
                RuntimeException err = INTERACT_ERROR.getAndSet(null);
                if (err != null) throw err;
                return INTERACT_FIXTURE.get();
            }
    ), 10_000);

    @BeforeAll static void init() { BACKEND.initialize(); }
    @AfterAll static void close() { BACKEND.close(); }

    private static String eval(String code) throws Throwable {
        try (var s = BACKEND.session(true, () -> {})) {
            return s.evaluate(code);
        }
    }

    private static JsonObject stack(int slot, String id, String name, int count, int maxStack,
                                    boolean blockItem, Integer damage, Integer maxDamage) {
        JsonObject o = new JsonObject();
        o.addProperty("slot", slot);
        o.addProperty("id", id);
        o.addProperty("name", name);
        o.addProperty("count", count);
        o.addProperty("maxStack", maxStack);
        if (blockItem) o.addProperty("blockItem", true);
        if (damage != null && maxDamage != null) {
            o.addProperty("damage", damage);
            o.addProperty("maxDamage", maxDamage);
            o.addProperty("durabilityLeft", maxDamage - damage);
        }
        return o;
    }

    private static JsonObject furnace(JsonObject input, JsonObject fuel, JsonObject output, int progress, boolean lit) {
        JsonObject o = new JsonObject();
        o.add("input", input);
        o.add("fuel", fuel);
        o.add("output", output);
        o.addProperty("cookProgress", progress);
        o.addProperty("cookProgressMax", 24);
        o.addProperty("lit", lit);
        return o;
    }

    private static JsonObject hand(boolean mainUnsafe, boolean offUnsafe) {
        JsonObject o = new JsonObject();
        o.addProperty("mainUnsafe", mainUnsafe);
        o.addProperty("offUnsafe", offUnsafe);
        return o;
    }

    private static JsonObject status(boolean ok, String reason) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", ok);
        o.addProperty("reason", reason);
        return o;
    }

    private static void assertJsonSemanticallyEqual(JsonElement expected, JsonElement actual, String label) {
        if (expected.isJsonNull()) {
            assertTrue(actual.isJsonNull(), label + " expected null");
        } else if (expected.isJsonObject()) {
            assertTrue(actual.isJsonObject(), label + " expected object");
            JsonObject e = expected.getAsJsonObject();
            JsonObject a = actual.getAsJsonObject();
            assertEquals(new ArrayList<>(e.keySet()), new ArrayList<>(a.keySet()), label + " keys and order");
            for (String key : e.keySet()) {
                assertJsonSemanticallyEqual(e.get(key), a.get(key), label + "." + key);
            }
        } else if (expected.isJsonArray()) {
            assertTrue(actual.isJsonArray(), label + " expected array");
            var e = expected.getAsJsonArray();
            var a = actual.getAsJsonArray();
            assertEquals(e.size(), a.size(), label + " size");
            for (int i = 0; i < e.size(); i++) {
                assertJsonSemanticallyEqual(e.get(i), a.get(i), label + "[" + i + "]");
            }
        } else if (expected.getAsJsonPrimitive().isNumber()) {
            assertTrue(actual.isJsonPrimitive() && actual.getAsJsonPrimitive().isNumber(), label + " expected number");
            assertEquals(expected.getAsDouble(), actual.getAsDouble(), label + " numeric value");
        } else if (expected.getAsJsonPrimitive().isBoolean()) {
            assertTrue(actual.isJsonPrimitive() && actual.getAsJsonPrimitive().isBoolean(), label + " expected boolean");
            assertEquals(expected.getAsBoolean(), actual.getAsBoolean(), label + " boolean value");
        } else {
            assertEquals(expected.getAsString(), actual.getAsString(), label + " string value");
        }
    }

    @Test void publicJsBindingsAndSelectedTargetArePresent() {
        var actions = GraalActions.create();
        assertTrue(actions.containsKey("mc.inv.furnaceStatus"));
        assertTrue(actions.containsKey("mc.player.canInteract"));
        assertEquals(ScriptTarget.GRAAL, ScriptTarget.selected());
    }

    @Test void furnaceStatusPreservesExplicitNullsHtmlCharsProgressAndErrors() throws Throwable {
        List<JsonObject> fixtures = List.of(
                // All slots empty -> explicit nulls, NOT missing keys.
                furnace(null, null, null, 0, false),
                // Full furnace with blockItem, HTML-sensitive hover name, damageable fuel/input.
                furnace(
                        stack(0, "minecraft:raw_iron", "<Raw> & 'Iron' ёж", 12, 64, false, null, null),
                        stack(1, "minecraft:wooden_pickaxe", "Pickaxe", 1, 1, false, 59, 59),
                        stack(2, "minecraft:iron_block", "Iron Block", 3, 64, true, null, null),
                        17, true),
                // No world / wrong menu.
                status(false, "no_world"),
                status(false, "blocked")
        );
        fixtures.get(2).addProperty("detail", "No world loaded");
        fixtures.get(3).addProperty("detail", "Open a furnace first");

        for (JsonObject fx : fixtures) {
            FURNACE_FIXTURE.set(fx);
            String jsOut = eval("JSON.stringify(mc.inv.furnaceStatus())");
            assertEquals(0, FURNACE_ARGS.get().length);
            String directToString = fx.toString();
            String directMcpGson = MCP_GSON.toJson(fx);

            // Exact string match for all furnace fixtures (no double ".0" coordinates here).
            assertEquals(jsOut, directToString);

            if (fx.has("input")) {
                JsonObject parsed = JsonParser.parseString(directToString).getAsJsonObject();
                assertTrue(parsed.has("input"));
                if (fx.get("input").isJsonNull()) {
                    assertEquals(JsonNull.INSTANCE, parsed.get("input"));
                    assertEquals(JsonNull.INSTANCE, parsed.get("fuel"));
                    assertEquals(JsonNull.INSTANCE, parsed.get("output"));
                    assertFalse(directToString.contains("{}"));
                    assertTrue(directToString.contains("\"input\":null"));
                    // McpServer.GSON (without serializeNulls) drops explicit JsonNull keys!
                    JsonObject dropped = JsonParser.parseString(directMcpGson).getAsJsonObject();
                    assertFalse(dropped.has("input"));
                    assertFalse(dropped.has("fuel"));
                    assertFalse(dropped.has("output"));
                } else {
                    assertEquals(jsOut, directMcpGson);
                }
            } else {
                assertEquals(jsOut, directMcpGson);
            }
        }
    }

    @Test void canInteractPreservesNestedBlockedByHandSafetyNegativeAndExtremeCoords() throws Throwable {
        JsonObject okSafe = status(true, "");
        okSafe.add("hand", hand(false, false));

        JsonObject okUnsafe = status(true, "");
        okUnsafe.add("hand", hand(true, false));

        JsonObject outOfReach = status(false, "out_of_reach");
        outOfReach.add("hand", hand(false, true));

        JsonObject blocked = status(false, "blocked");
        JsonObject blockedBy = new JsonObject();
        blockedBy.addProperty("id", "minecraft:stone");
        JsonObject pos = new JsonObject();
        pos.addProperty("x", -71.0);
        pos.addProperty("y", 64.0);
        pos.addProperty("z", 12.0);
        blockedBy.add("pos", pos);
        blocked.add("blockedBy", blockedBy);
        blocked.add("hand", hand(false, false));

        JsonObject noWorld = status(false, "no_world");

        List<int[]> coords = List.of(
                new int[]{0, 0, 0},
                new int[]{-71, -64, -12},
                new int[]{Integer.MIN_VALUE, 0, Integer.MAX_VALUE}
        );

        for (JsonObject fx : List.of(okSafe, okUnsafe, outOfReach, blocked, noWorld)) {
            INTERACT_FIXTURE.set(fx);
            for (int[] xyz : coords) {
                String expr = "JSON.stringify(mc.player.canInteract(" + xyz[0] + ", " + xyz[1] + ", " + xyz[2] + "))";
                String jsOut = eval(expr);
                Object[] received = INTERACT_ARGS.get();
                assertEquals(3, received.length);
                assertEquals((double) xyz[0], ((Number) received[0]).doubleValue());
                assertEquals((double) xyz[1], ((Number) received[1]).doubleValue());
                assertEquals((double) xyz[2], ((Number) received[2]).doubleValue());

                String directToString = fx.toString();
                assertJsonSemanticallyEqual(
                        JsonParser.parseString(jsOut),
                        JsonParser.parseString(directToString),
                        "canInteract " + fx.get("reason"));

                // Document exact lexical difference: Java double -71.0 vs JS JSON.stringify -71.
                if (fx == blocked) {
                    assertTrue(jsOut.contains("\"x\":-71,\"y\":64,\"z\":12"));
                    assertTrue(directToString.contains("\"x\":-71.0,\"y\":64.0,\"z\":12.0"));
                } else {
                    assertEquals(jsOut, directToString);
                }
            }
        }
    }

    @Test void graalBackendConvertsApiFailureToJsonObjectWithoutThrowing() throws Throwable {
        FURNACE_ERROR.set(new ApiFailure("low_air", "Waiting for breathing to recover"));
        String jsOut = eval("JSON.stringify(mc.inv.furnaceStatus())");
        JsonObject parsed = JsonParser.parseString(jsOut).getAsJsonObject();
        assertFalse(parsed.get("ok").getAsBoolean());
        assertEquals("low_air", parsed.get("reason").getAsString());
        assertEquals("Waiting for breathing to recover", parsed.get("detail").getAsString());
    }

    @Test void canInteractCoordinateConversionPreservesLegacyGsonGetAsIntSemantics() {
        // Characterizes McpServer's existing args.has(...) + args.get(...).getAsInt() contract.
        JsonObject neg = JsonParser.parseString("{\"x\":-71,\"y\":-64,\"z\":-12}").getAsJsonObject();
        assertEquals(-71, neg.get("x").getAsInt());
        assertEquals(-64, neg.get("y").getAsInt());
        assertEquals(-12, neg.get("z").getAsInt());

        JsonObject frac = JsonParser.parseString("{\"x\":1.9,\"y\":-2.9,\"z\":\"5\"}").getAsJsonObject();
        assertEquals(1, frac.get("x").getAsInt());
        assertEquals(-2, frac.get("y").getAsInt());
        assertEquals(5, frac.get("z").getAsInt());

        JsonObject bad = JsonParser.parseString("{\"x\":\"abc\",\"y\":true,\"z\":null}").getAsJsonObject();
        assertThrows(NumberFormatException.class, () -> bad.get("x").getAsInt());
        assertThrows(NumberFormatException.class, () -> bad.get("y").getAsInt());
        assertThrows(UnsupportedOperationException.class, () -> bad.get("z").getAsInt());

        JsonObject overflow = JsonParser.parseString("{\"x\":2147483648}").getAsJsonObject();
        assertEquals(Integer.MIN_VALUE, overflow.get("x").getAsInt());
    }
}
