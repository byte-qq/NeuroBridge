package com.neurobridge.mcp;

import org.junit.jupiter.api.Test;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ToolNamesTest {
    @Test void suggestsKnownNamesForPrefixesAndTypos() {
        var names = List.of("status", "combat/status", "combat/on", "combat/off", "inv/refill",
                "simulate/click", "simulate/scroll");
        assertEquals(List.of("combat/status", "combat/on", "combat/off"), ToolNames.closest("combat", names));
        assertEquals("inv/refill", ToolNames.closest("inv/refil", names).get(0));
        assertEquals("simulate/click", ToolNames.closest("simulate/clickk", names).get(0));
    }
}
