package com.neurobridge.mcp;

import com.google.gson.JsonParser;
import com.neurobridge.api.ApiFailure;
import com.neurobridge.mcp.ChestRegistry.ChestEntry;
import com.neurobridge.mcp.CollectCheckpoint.Point;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ChestRegistryTest {
    private static final UUID PLAYER_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID PLAYER_B = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @BeforeEach
    void reset() {
        ChestRegistry.clearForTests();
    }

    @Test
    void enforcesWorldDimensionAndPlayerScopeForScanId() {
        var chest = new ChestEntry(new Point(10, 64, 10), null, "chest", "inspected",
                Map.of("minecraft:bread", 6), null);
        var scan = ChestRegistry.registerScan("sp:world1", "minecraft:overworld", PLAYER_A, List.of(chest));

        assertSame(scan, ChestRegistry.requireScan(scan.scanId, "sp:world1", "minecraft:overworld", PLAYER_A));
        assertEquals("unknown_scan", assertThrows(ApiFailure.class,
                () -> ChestRegistry.requireScan("v999", "sp:world1", "minecraft:overworld", PLAYER_A)).reason());
        assertEquals("stale_scan", assertThrows(ApiFailure.class,
                () -> ChestRegistry.requireScan(scan.scanId, "sp:world2", "minecraft:overworld", PLAYER_A)).reason());
        assertEquals("stale_scan", assertThrows(ApiFailure.class,
                () -> ChestRegistry.requireScan(scan.scanId, "sp:world1", "minecraft:overworld", PLAYER_B)).reason());
        assertEquals("wrong_dimension", assertThrows(ApiFailure.class,
                () -> ChestRegistry.requireScan(scan.scanId, "sp:world1", "minecraft:the_nether", PLAYER_A)).reason());
    }

    @Test
    void retainedScanNeverForgetsAnOrderAndEvictedScansCannotAuthorizeNewOrders() {
        var scan = ChestRegistry.registerScan("w", "d", PLAYER_A, List.of());
        var first = UUID.randomUUID();
        ChestRegistry.reserve(first, scan.scanId, "w", "d", PLAYER_A);
        for (int i = 1; i < 256; i++)
            ChestRegistry.reserve(UUID.randomUUID(), scan.scanId, "w", "d", PLAYER_A);
        assertEquals("scan_run_limit", assertThrows(ApiFailure.class, () ->
                ChestRegistry.reserve(UUID.randomUUID(), scan.scanId, "w", "d", PLAYER_A)).reason());
        assertEquals("take_recovery_required", assertThrows(ApiFailure.class, () ->
                ChestRegistry.reserve(first, scan.scanId, "w", "d", PLAYER_A)).reason());
        for (int i = 0; i < 32; i++) ChestRegistry.registerScan("w", "d", PLAYER_A, List.of());
        assertEquals("unknown_scan", assertThrows(ApiFailure.class, () ->
                ChestRegistry.reserve(first, scan.scanId, "w", "d", PLAYER_A)).reason());
        ChestRegistry.clearForTests();
        var next = ChestRegistry.registerScan("w", "d", PLAYER_A, List.of());
        assertNotEquals(scan.scanId, next.scanId);
        assertTrue(next.scanId.length() <= 32);
    }

    @Test
    void allowsLocalConnectionsOnly() throws Exception {
        for (String ip : List.of("127.0.0.1", "192.168.1.1", "10.0.0.1", "172.16.0.1", "::1", "fd01::1"))
            assertTrue(ChestRegistry.localAddress(java.net.InetAddress.getByName(ip)), ip);
        for (String ip : List.of("203.0.113.1", "172.32.0.1", "2001:db8::1", "0.0.0.0"))
            assertFalse(ChestRegistry.localAddress(java.net.InetAddress.getByName(ip)), ip);
        assertFalse(ChestRegistry.localAddress(null));
    }

    @Test
    void flowPlanValidatesTakeStepAndRejectsMissingFields() {
        var valid = FlowPlan.parse(JsonParser.parseString(
                "[{\"op\":\"take\",\"scanId\":\"v1\",\"items\":{\"bread\":6,\"iron_ingot\":3},\"timeout\":60}]"),
                id -> id.contains(":") ? id : "minecraft:" + id);
        assertEquals(1, valid.size());
        assertEquals("take", valid.get(0).op());

        assertThrows(IllegalArgumentException.class, () -> FlowPlan.parse(
                JsonParser.parseString("[{\"op\":\"take\",\"items\":{\"bread\":6}}]"), id -> id));
        assertThrows(IllegalArgumentException.class, () -> FlowPlan.parse(
                JsonParser.parseString("[{\"op\":\"take\",\"scanId\":\"v1\",\"items\":{}}]"), id -> id));
    }
}
