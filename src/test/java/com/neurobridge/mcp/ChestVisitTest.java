package com.neurobridge.mcp;

import com.google.gson.JsonObject;
import com.neurobridge.api.ApiFailure;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ChestVisitTest {
    @Test void retainedEvidenceChecksMenuThenLiveProblemThenCursor() {
        ChestVisit.requireEvidence(true, () -> null, () -> true);
        assertEquals("screen_closed", assertThrows(ApiFailure.class, () ->
                ChestVisit.requireEvidence(false, () -> fail("point"), () -> fail("cursor"))).reason());
        for (String reason : List.of("world_changed", "manual_input", "timeout", "menu_changed")) {
            assertEquals("screen_closed", assertThrows(ApiFailure.class, () ->
                    ChestVisit.requireEvidence(true, () -> reason, () -> fail("cursor"))).reason());
        }
        assertEquals("screen_closed", assertThrows(ApiFailure.class, () ->
                ChestVisit.requireEvidence(true, () -> null, () -> false)).reason());
    }

    @Test void dispatchesOnceAndReturnsTheOriginalTransferResult() {
        var calls = new AtomicInteger();
        var result = new JsonObject();
        result.addProperty("moved", 2);
        assertSame(result, ChestVisit.transferIfMatching(true, () -> {
            calls.incrementAndGet();
            return result;
        }));
        assertEquals(1, calls.get());
    }
}
