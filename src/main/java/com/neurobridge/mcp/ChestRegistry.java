package com.neurobridge.mcp;

import com.neurobridge.api.ApiFailure;
import com.neurobridge.mcp.CollectCheckpoint.Point;
import net.minecraft.client.Minecraft;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Live scans authorize new orders. Existing orders recover from their own journal.
 */
final class ChestRegistry {
    private static final int MAX_SCANS = 32;
    private static final int MAX_RUNS_PER_SCAN = 256;

    record ChestEntry(Point pos, Point partner, String type, String status,
                      Map<String, Integer> items, String reason) {
        ChestEntry withStatus(String newStatus, Map<String, Integer> newItems, String newReason) {
            return new ChestEntry(pos, partner, type, newStatus,
                    newItems == null ? Map.of() : new LinkedHashMap<>(newItems), newReason);
        }
    }

    static final class ScanRecord {
        final String scanId;
        final String worldKey;
        final String dimension;
        final UUID player;
        final List<ChestEntry> chests;
        private final java.util.Set<UUID> orders = new java.util.HashSet<>();

        ScanRecord(String scanId, String worldKey, String dimension, UUID player, List<ChestEntry> chests) {
            this.scanId = scanId;
            this.worldKey = worldKey;
            this.dimension = dimension;
            this.player = player;
            this.chests = new ArrayList<>(chests);
        }
    }

    private static final Map<String, ScanRecord> SCANS = new LinkedHashMap<>();
    private static final Deque<String> SCAN_ORDER = new ArrayDeque<>();

    private ChestRegistry() {}

    static synchronized void clearForTests() {
        SCANS.clear();
        SCAN_ORDER.clear();
    }

    static String currentWorldKey(Minecraft mc) {
        if (mc.level == null || mc.player == null) {
            throw new ApiFailure("no_world", "No world or player loaded");
        }
        var local = mc.getSingleplayerServer();
        if (local != null) {
            return "sp:" + local.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
        }
        var connection = mc.getConnection();
        if (mc.isConnectedToRealms() || connection == null ||
                !(connection.getConnection().getRemoteAddress() instanceof InetSocketAddress socket)
                || !localAddress(socket.getAddress())) {
            throw new ApiFailure("local_network_only", "Storage requires single-player or a local network connection");
        }
        String endpoint = socket.getAddress().getHostAddress() + ":" + socket.getPort();
        return "lan:" + UUID.nameUUIDFromBytes(endpoint.getBytes(StandardCharsets.UTF_8));
    }

    static boolean localAddress(InetAddress address) {
        if (address == null) return false;
        byte[] raw = address.getAddress();
        return address.isLoopbackAddress() || address.isLinkLocalAddress()
                || (raw.length == 4 && address.isSiteLocalAddress())
                || (raw.length == 16 && (raw[0] & 0xfe) == 0xfc);
    }

    static synchronized ScanRecord registerScan(String worldKey, String dimension, UUID player, List<ChestEntry> chests) {
        String id = UUID.randomUUID().toString().replace("-", "");
        ScanRecord record = new ScanRecord(id, worldKey, dimension, player, chests);
        SCANS.put(id, record);
        SCAN_ORDER.addLast(id);
        while (SCAN_ORDER.size() > MAX_SCANS) {
            String evicted = SCAN_ORDER.removeFirst();
            SCANS.remove(evicted);
        }
        return record;
    }

    static synchronized ScanRecord requireScan(String scanId, String worldKey, String dimension, UUID player) {
        ScanRecord record = SCANS.get(scanId);
        if (record == null) {
            throw new ApiFailure("unknown_scan", "Unknown or expired scanId: " + scanId);
        }
        if (!record.player.equals(player) || !record.worldKey.equals(worldKey)) {
            throw new ApiFailure("stale_scan", "scanId belongs to another world or player");
        }
        if (!record.dimension.equals(dimension)) {
            throw new ApiFailure("wrong_dimension", "scanId belongs to dimension " + record.dimension);
        }
        return record;
    }

    static synchronized ScanRecord reserve(UUID id, String scanId, String world, String dimension, UUID player) {
        ScanRecord scan = requireScan(scanId, world, dimension, player);
        if (scan.orders.contains(id))
            throw TakeJournal.recovery("Previously reserved order has no journal");
        if (scan.orders.size() >= MAX_RUNS_PER_SCAN)
            throw new ApiFailure("scan_run_limit", "Inspect again before placing another order");
        scan.orders.add(id);
        return scan;
    }
}
