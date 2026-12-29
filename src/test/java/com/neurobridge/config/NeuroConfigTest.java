package com.neurobridge.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class NeuroConfigTest {
    @Test
    void acceptsValidPortRangesAndDocumentsCommandDifference() {
        assertTrue(NeuroConfig.isValidPort(1));
        assertTrue(NeuroConfig.isValidPort(80));
        assertTrue(NeuroConfig.isValidPort(25566));
        assertTrue(NeuroConfig.isValidPort(65535));
        assertFalse(NeuroConfig.isValidPort(0));
        assertFalse(NeuroConfig.isValidPort(-1));
        assertFalse(NeuroConfig.isValidPort(65536));

        assertFalse(NeuroConfig.isValidCommandPort(1023));
        assertTrue(NeuroConfig.isValidCommandPort(1024));
        assertTrue(NeuroConfig.isValidCommandPort(25571));
        assertTrue(NeuroConfig.isValidCommandPort(65535));
        assertFalse(NeuroConfig.isValidCommandPort(65536));

        NeuroConfig lowPort = NeuroConfig.parse("{\"mcpHost\":\"127.0.0.1\",\"mcpPort\":80}");
        assertEquals(80, lowPort.mcpPort);
        assertEquals("127.0.0.1", lowPort.mcpHost);

        assertThrows(IllegalArgumentException.class,
                () -> NeuroConfig.parse("{\"mcpHost\":\"127.0.0.1\",\"mcpPort\":0}"));
        assertThrows(IllegalArgumentException.class,
                () -> NeuroConfig.parse("{\"mcpHost\":\"127.0.0.1\",\"mcpPort\":65536}"));
        assertThrows(IllegalArgumentException.class,
                () -> NeuroConfig.parse("{\"mcpHost\":\"   \",\"mcpPort\":25566}"));
    }

    @Test
    void retiresQuietChatFromNewOutputWhileLoadingLegacyJson() {
        NeuroConfig loaded = NeuroConfig.parse("""
                {
                  "mcpEnabled": true,
                  "mcpHost": "127.0.0.1",
                  "mcpPort": 25571,
                  "allowBreak": false,
                  "allowPlace": true,
                  "quietChat": true,
                  "legacyExtraKey": "kept-compatible"
                }
                """);
        assertEquals(25571, loaded.mcpPort);
        assertFalse(loaded.allowBreak);
        assertTrue(loaded.allowPlace);

        String saved = NeuroConfig.serialize(loaded);
        assertFalse(saved.contains("quietChat"), "Retired inert quietChat should not appear in new output");
        assertTrue(saved.contains("\"mcpPort\": 25571"));
    }
}
