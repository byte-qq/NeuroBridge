package com.neurobridge.mcp;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.neurobridge.api.ApiFailure;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure JVM boundary tests for McpManagedReads (inv/furnaceStatus and player/canInteract)
 * and McpTransport admission.
 *
 * Note: ScriptEngine.<clinit> initializes com.mojang.logging.LogUtils, which is not on the
 * plain JVM unit-test classpath, so live ScriptEngine.action() owner/busy/timeout/cancel
 * execution with the game thread is verified separately in Forge.
 */
@Timeout(15)
class McpManagedReadsTest {

    private static JsonObject json(String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }

    private static JsonObject furnaceWithNulls() {
        JsonObject o = new JsonObject();
        o.add("input", null);
        o.add("fuel", null);
        o.add("output", null);
        o.addProperty("cookProgress", 0);
        o.addProperty("cookProgressMax", 24);
        o.addProperty("lit", false);
        return o;
    }

    private static JsonObject interactBlocked() {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("reason", "blocked");
        JsonObject blockedBy = new JsonObject();
        blockedBy.addProperty("id", "minecraft:stone");
        JsonObject pos = new JsonObject();
        pos.addProperty("x", -71.0);
        pos.addProperty("y", 64.0);
        pos.addProperty("z", 12.0);
        blockedBy.add("pos", pos);
        o.add("blockedBy", blockedBy);
        JsonObject hand = new JsonObject();
        hand.addProperty("mainUnsafe", true);
        hand.addProperty("offUnsafe", false);
        o.add("hand", hand);
        return o;
    }

    @Test
    void validationChecksPresenceThenConvertsCoordsIncludingNegativeAndExtremeValues() {
        for (String missing : List.of("{}", "{\"x\":1,\"y\":2}", "{\"x\":1,\"z\":3}", "{\"y\":2,\"z\":3}")) {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> McpManagedReads.canInteractCoords(json(missing)), missing);
            assertEquals("player/canInteract requires x, y and z.", ex.getMessage());
        }

        Object[] neg = McpManagedReads.canInteractCoords(json("{\"x\":-71,\"y\":-64,\"z\":-12}"));
        assertArrayEquals(new Object[]{-71, -64, -12}, neg);

        Object[] extreme = McpManagedReads.canInteractCoords(
                json("{\"x\":-2147483648,\"y\":0,\"z\":2147483647}"));
        assertArrayEquals(new Object[]{Integer.MIN_VALUE, 0, Integer.MAX_VALUE}, extreme);

        Object[] truncatedAndString = McpManagedReads.canInteractCoords(
                json("{\"x\":1.9,\"y\":-2.9,\"z\":\"5\"}"));
        assertArrayEquals(new Object[]{1, -2, 5}, truncatedAndString);

        assertThrows(NumberFormatException.class,
                () -> McpManagedReads.canInteractCoords(json("{\"x\":\"abc\",\"y\":0,\"z\":0}")));
        assertThrows(NumberFormatException.class,
                () -> McpManagedReads.canInteractCoords(json("{\"x\":true,\"y\":0,\"z\":0}")));
        assertThrows(UnsupportedOperationException.class,
                () -> McpManagedReads.canInteractCoords(json("{\"x\":null,\"y\":0,\"z\":0}")));
    }

    @Test
    void fixtureRunnerDispatchesOnceAndPreservesExplicitNullsNestedJsonAndHtmlChars() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        AtomicReference<String> seenName = new AtomicReference<>();

        String furnaceOut = McpManagedReads.furnaceStatus((name, work) -> {
            runs.incrementAndGet();
            seenName.set(name);
            return work.get();
        }, McpManagedReadsTest::furnaceWithNulls);
        assertEquals(1, runs.get());
        assertEquals("inv.furnaceStatus", seenName.get());
        assertTrue(furnaceOut.contains("\"input\":null"));
        assertTrue(furnaceOut.contains("\"fuel\":null"));
        assertTrue(furnaceOut.contains("\"output\":null"));
        JsonObject parsedFurnace = json(furnaceOut);
        assertTrue(parsedFurnace.has("input") && parsedFurnace.get("input") == JsonNull.INSTANCE);
        assertEquals(0, parsedFurnace.get("cookProgress").getAsInt());
        assertEquals(24, parsedFurnace.get("cookProgressMax").getAsInt());
        assertFalse(parsedFurnace.get("lit").getAsBoolean());

        String htmlFurnace = McpManagedReads.furnaceStatus((name, work) -> work.get(), () -> {
            JsonObject o = furnaceWithNulls();
            JsonObject input = new JsonObject();
            input.addProperty("name", "<Raw> & 'Iron' ёж");
            o.add("input", input);
            return o;
        });
        assertTrue(htmlFurnace.contains("<Raw> & 'Iron' ёж"));
        assertFalse(htmlFurnace.contains("\\u003c"));

        runs.set(0);
        String interactOut = McpManagedReads.canInteract((name, work) -> {
            runs.incrementAndGet();
            seenName.set(name);
            return work.get();
        }, McpManagedReadsTest::interactBlocked);
        assertEquals(1, runs.get());
        assertEquals("player.canInteract", seenName.get());
        JsonObject parsedInteract = json(interactOut);
        assertEquals("minecraft:stone", parsedInteract.getAsJsonObject("blockedBy").get("id").getAsString());
        assertEquals(-71.0, parsedInteract.getAsJsonObject("blockedBy").getAsJsonObject("pos").get("x").getAsDouble());
        assertTrue(parsedInteract.getAsJsonObject("hand").get("mainUnsafe").getAsBoolean());
        assertFalse(parsedInteract.getAsJsonObject("hand").get("offUnsafe").getAsBoolean());

        // No world and wrong menu payloads pass through unchanged.
        String noWorld = McpManagedReads.furnaceStatus((name, work) -> work.get(),
                () -> json("{\"ok\":false,\"reason\":\"no_world\",\"detail\":\"No world loaded\"}"));
        assertEquals("no_world", json(noWorld).get("reason").getAsString());
        String wrongMenu = McpManagedReads.furnaceStatus((name, work) -> work.get(),
                () -> json("{\"ok\":false,\"reason\":\"blocked\",\"detail\":\"Open a furnace first\"}"));
        assertEquals("blocked", json(wrongMenu).get("reason").getAsString());
        assertEquals("Open a furnace first", json(wrongMenu).get("detail").getAsString());
    }

    @Test
    void failuresBusyTimeoutAndCancellationPropagateWithoutRetryOrFallback() {
        AtomicInteger calls = new AtomicInteger();

        // Low-air / ApiFailure before work runs.
        assertThrows(ApiFailure.class, () -> McpManagedReads.furnaceStatus((name, work) -> {
            calls.incrementAndGet();
            throw new ApiFailure("low_air", "Waiting for breathing to recover");
        }, () -> {
            throw new AssertionError("work must not run when schedule rejects");
        }));
        assertEquals(1, calls.get());

        // Busy rejection (IllegalStateException superclass of ScriptEngine.BusyException).
        calls.set(0);
        assertThrows(IllegalStateException.class, () -> McpManagedReads.canInteract((name, work) -> {
            calls.incrementAndGet();
            throw new IllegalStateException("Another script is already running");
        }, () -> {
            throw new AssertionError("work must not run when busy");
        }));
        assertEquals(1, calls.get());

        // Timeout at action deadline.
        calls.set(0);
        assertThrows(TimeoutException.class, () -> McpManagedReads.furnaceStatus((name, work) -> {
            calls.incrementAndGet();
            throw new TimeoutException("Script timed out after 10 seconds and was aborted.");
        }, () -> {
            throw new AssertionError("no retry after timeout");
        }));
        assertEquals(1, calls.get());

        // Cancellation / interrupt.
        calls.set(0);
        assertThrows(InterruptedException.class, () -> McpManagedReads.canInteract((name, work) -> {
            calls.incrementAndGet();
            throw new InterruptedException("cancelled");
        }, () -> {
            throw new AssertionError("no retry after cancel");
        }));
        assertEquals(1, calls.get());

        // Error thrown by underlying work itself.
        calls.set(0);
        assertThrows(RuntimeException.class, () -> McpManagedReads.canInteract((name, work) -> {
            calls.incrementAndGet();
            return work.get();
        }, () -> {
            throw new IllegalStateException("boom");
        }));
        assertEquals(1, calls.get());
    }

    @Test
    void transportAdmissionStillRejectsWhenOperationsPermitExhausted() throws Exception {
        var limits = new McpTransport.Limits(4, 2, 1, 5_000, 1_000, 5_000, 1_000);
        try (var transport = new McpTransport(limits, raw -> raw)) {
            McpTransport.Permit held = transport.admit("player/canInteract");
            assertNotNull(held);
            try {
                assertNull(transport.admit("inv/furnaceStatus"));
                assertNull(transport.admit("player/canInteract"));
            } finally {
                held.close();
            }
            McpTransport.Permit next = transport.admit("inv/furnaceStatus");
            assertNotNull(next);
            next.close();
        }
    }
}
