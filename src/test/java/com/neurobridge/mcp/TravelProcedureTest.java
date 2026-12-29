package com.neurobridge.mcp;

import com.neurobridge.api.ApiFailure;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TravelProcedureTest {
    @Test
    void fallsBackToBaritoneForEveryTypedMapFailure() {
        for (String reason : List.of("xaero_unavailable", "cache_missing", "unsupported_format", "memory_io_error")) {
            String hint = TravelProcedure.hintFromMap(
                    () -> { throw new ApiFailure(reason, "unavailable"); },
                    () -> "baritone:water");
            assertEquals("baritone:water", hint, reason);
        }
    }

    @Test
    void fallsBackOnUnmappedOrCaveOnlyLayersAndUsesSurfaceBlockWhenPresent() {
        assertEquals("unknown", TravelProcedure.hintFromMap(
                () -> new XaeroMapTools.Column(0, 0, "minecraft:overworld", List.of()),
                () -> "unknown"));

        var caveOnly = new XaeroMapTools.Column(0, 0, "minecraft:overworld",
                List.of(new XaeroMapTools.Sample(60, 20, null, "minecraft:stone", "saved")));
        assertEquals("baritone:other", TravelProcedure.hintFromMap(() -> caveOnly, () -> "baritone:other"));

        var surface = new XaeroMapTools.Column(0, 0, "minecraft:overworld",
                List.of(new XaeroMapTools.Sample(null, 62, null, "minecraft:water", "live")));
        assertEquals("xaero:minecraft:water", TravelProcedure.hintFromMap(() -> surface, () -> "unknown"));
    }
}
