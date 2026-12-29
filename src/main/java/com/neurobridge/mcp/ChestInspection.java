package com.neurobridge.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.neurobridge.api.ApiFailure;
import com.neurobridge.api.GuiApi;
import com.neurobridge.mcp.ChestRegistry.ChestEntry;
import com.neurobridge.mcp.ChestRegistry.ScanRecord;
import com.neurobridge.mcp.CollectCheckpoint.Point;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.TrappedChestBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Client-side honest chest & barrel inspection procedure ("storage/inspect").
 * Walks to accessible containers without breaking or placing blocks, opens each once,
 * aggregates item counts and registers a world-bound scanId.
 */
final class ChestInspection {
    private static final int MAX_SUMMARY_FAILURES = 8;

    private ChestInspection() {}

    record Discovery(List<ChestEntry> candidates, int unloadedChunks, boolean truncated) {}

    static JsonObject call(JsonObject args) throws Exception {
        StorageInput.InspectArgs parsed = StorageInput.parseInspect(args);

        if (!SmeltProcedure.INPUT.tryLock()) {
            throw new ApiFailure("procedure_busy", "Another procedure owns player input");
        }
        try {
            if (ScriptEngine.get().isRunning()) {
                throw new ApiFailure("engine_busy", "Script active");
            }
            if (BaritoneBridge.isAnyAvailable() && !BaritoneBridge.idleForFlow()) {
                throw new ApiFailure("navigation_busy", "Existing navigation");
            }
            ChestOps.ClientSession session = ChestOps.ClientSession.capture();
            if (ScriptEngine.submitToGameThread(GuiApi::isOpen)) {
                if (ScriptEngine.get().cleanupRequired() != null)
                    throw new ApiFailure("cleanup_required", "Check cursor and menu before continuing");
                throw new ApiFailure("screen_open", "Close open container before inspecting chests");
            }

            return ScriptEngine.get().action(
                    "storage.inspect",
                    () -> run(session, parsed.x(), parsed.y(), parsed.z(),
                            parsed.radius(), parsed.limit(), parsed.timeout(), parsed.walk(), parsed.summary()),
                    parsed.timeout() + 5);
        } finally {
            SmeltProcedure.INPUT.unlock();
        }
    }

    private static JsonObject run(ChestOps.ClientSession session, Integer cx, Integer cy, Integer cz,
                                  int radius, int limit, int timeout, boolean walk, boolean summary) {
        long startMs = System.currentTimeMillis();
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout);

        Discovery discovery = ScriptEngine.submitToGameThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.level != session.level() || mc.player != session.player()) {
                throw new ApiFailure("world_changed", "World or player changed");
            }
            BlockPos center = cx != null ? new BlockPos(cx, cy, cz) : mc.player.blockPosition();
            return discoverLoadedChests(mc.level, center, mc.player.blockPosition(), radius, limit);
        });

        List<ChestEntry> remaining = new ArrayList<>(discovery.candidates());
        List<ChestEntry> results = new ArrayList<>(remaining.size());
        String stopReason = null;

        try (var ignored = BaritoneBridge.protectStorageTravel()) {
            while (!remaining.isEmpty()) {
                String interrupted = ChestOps.checkInterrupted(session, deadlineNanos);
                if (interrupted != null) {
                    stopReason = interrupted;
                    break;
                }
                int nextIdx = nearestIndex(remaining);
                ChestEntry target = remaining.remove(nextIdx);

                ChestOps.ApproachResult approach = ChestOps.approachChest(
                        target.pos(), target.partner(), session, deadlineNanos, walk);
                if (approach.target() == null) {
                    if (isGlobalStopReason(approach.reason())) {
                        results.add(target.withStatus("uninspected", Map.of(), approach.reason()));
                        stopReason = approach.reason();
                        break;
                    }
                    results.add(target.withStatus("unreachable", Map.of(), approach.reason()));
                    continue;
                }

                ChestOps.OpenResult opened = ChestOps.openAndSyncChest(approach.target(), session, deadlineNanos);
                if (opened.menu() == null) {
                    if (isGlobalStopReason(opened.reason())) {
                        results.add(target.withStatus("uninspected", Map.of(), opened.reason()));
                        stopReason = opened.reason();
                        break;
                    }
                    results.add(target.withStatus("unreachable", Map.of(), opened.reason()));
                    continue;
                }

                ChestMenu menu = opened.menu();
                Map<String, Integer> items;
                try {
                    items = ChestOps.readOpenChestItems(menu, target);
                } finally {
                    ChestOps.closeOwnedChest(menu);
                }
                if (items == null) {
                    results.add(target.withStatus("unreachable", Map.of(), "screen_closed"));
                    continue;
                }
                results.add(target.withStatus(items.isEmpty() ? "empty" : "inspected", items, null));
            }
        } catch (Exception e) {
            ApiFailure failure = ApiFailure.find(e);
            stopReason = failure != null ? failure.reason() : "execution_error";
        } finally {
            ScriptEngine.stopOwnedNavigation();
        }

        for (ChestEntry pending : remaining) {
            results.add(pending.withStatus("uninspected", Map.of(), stopReason));
        }

        ScanRecord record = ChestRegistry.registerScan(
                session.worldKey(), session.dimension(), session.playerUuid(), results);
        return formatResponse(record, discovery, stopReason, System.currentTimeMillis() - startMs, summary);
    }

    private static int nearestIndex(List<ChestEntry> entries) {
        return ScriptEngine.submitToGameThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player == null || entries.size() <= 1) return 0;
            BlockPos playerPos = mc.player.blockPosition();
            int bestIdx = 0;
            double bestDist = Double.MAX_VALUE;
            for (int i = 0; i < entries.size(); i++) {
                Point p = entries.get(i).pos();
                double d = playerPos.distSqr(new BlockPos(p.x(), p.y(), p.z()));
                if (d < bestDist) {
                    bestDist = d;
                    bestIdx = i;
                }
            }
            return bestIdx;
        });
    }

    static Discovery discoverLoadedChests(ClientLevel level, BlockPos center, BlockPos playerPos, int radius, int limit) {
        int minChunkX = SectionPos.blockToSectionCoord(center.getX() - radius);
        int maxChunkX = SectionPos.blockToSectionCoord(center.getX() + radius);
        int minChunkZ = SectionPos.blockToSectionCoord(center.getZ() - radius);
        int maxChunkZ = SectionPos.blockToSectionCoord(center.getZ() + radius);

        int unloaded = 0;
        Map<Point, ChestEntry> unique = new LinkedHashMap<>();
        var chunkSource = level.getChunkSource();
        for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
            for (int cx = minChunkX; cx <= maxChunkX; cx++) {
                LevelChunk chunk = chunkSource.getChunk(cx, cz, ChunkStatus.FULL, false);
                if (chunk == null) {
                    unloaded++;
                    continue;
                }
                for (var entry : chunk.getBlockEntities().entrySet()) {
                    BlockPos pos = entry.getKey();
                    var be = entry.getValue();
                    if (!(be instanceof ChestBlockEntity) && !(be instanceof BarrelBlockEntity)) continue;
                    if (Math.abs(pos.getX() - center.getX()) > radius
                            || Math.abs(pos.getY() - center.getY()) > radius
                            || Math.abs(pos.getZ() - center.getZ()) > radius) {
                        continue;
                    }
                    ChestEntry canonical = canonicalizeChest(level, pos);
                    if (canonical != null) {
                        unique.putIfAbsent(canonical.pos(), canonical);
                    }
                }
            }
        }

        List<ChestEntry> sorted = new ArrayList<>(unique.values());
        sorted.sort(Comparator
                .comparingDouble((ChestEntry e) -> playerPos.distSqr(new BlockPos(e.pos().x(), e.pos().y(), e.pos().z())))
                .thenComparingInt(e -> e.pos().x())
                .thenComparingInt(e -> e.pos().y())
                .thenComparingInt(e -> e.pos().z()));

        boolean truncated = sorted.size() > limit;
        if (truncated) sorted = new ArrayList<>(sorted.subList(0, limit));
        return new Discovery(sorted, unloaded, truncated);
    }

    static ChestEntry canonicalizeChest(ClientLevel level, BlockPos pos) {
        if (!level.hasChunkAt(pos)) return null;
        BlockState state = level.getBlockState(pos);
        if (state.getBlock() instanceof BarrelBlock) {
            return new ChestEntry(point(pos), null, "barrel", "uninspected", Map.of(), null);
        }
        if (!(state.getBlock() instanceof ChestBlock)) return null;
        String type = state.getBlock() instanceof TrappedChestBlock ? "trapped_chest" : "chest";
        BlockPos canonical = pos;
        BlockPos partner = null;
        if (state.hasProperty(ChestBlock.TYPE) && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
            BlockPos other = pos.relative(ChestBlock.getConnectedDirection(state));
            if (!level.hasChunkAt(other) || !ChestOps.isChestPair(state, level.getBlockState(other))) return null;
            type = "double_chest";
            if (pos.compareTo(other) > 0) {
                canonical = other;
                partner = pos;
            } else {
                partner = other;
            }
        }
        return new ChestEntry(point(canonical), partner == null ? null : point(partner),
                type, "uninspected", Map.of(), null);
    }

    private static Point point(BlockPos pos) {
        return new Point(pos.getX(), pos.getY(), pos.getZ());
    }

    private static boolean isGlobalStopReason(String reason) {
        return reason != null && java.util.Set.of(
                "world_changed", "death", "manual_input", "damage", "low_air",
                "combat", "aborted", "timeout", "menu_busy", "menu_changed", "cursor_occupied",
                "menu_unconfirmed", "open_timeout", "cleanup_required", "screen_open", "navigation_busy", "unsafe_navigation_settings"
        ).contains(reason);
    }

    static JsonObject formatResponse(ScanRecord record, Discovery discovery, String stopReason,
                                     long elapsedMs, boolean summary) {
        return formatResponse(record, discovery, stopReason, elapsedMs, summary, ChestOps.stateSummary());
    }

    static JsonObject formatResponse(ScanRecord record, Discovery discovery, String stopReason,
                                     long elapsedMs, boolean summary, JsonObject state) {
        if (summary) {
            return formatSummaryResponse(record, discovery, stopReason, elapsedMs, state);
        }
        int inspected = 0, empty = 0, unreachable = 0, uninspected = 0;
        JsonArray chestsJson = new JsonArray();
        for (ChestEntry entry : record.chests) {
            switch (entry.status()) {
                case "inspected" -> inspected++;
                case "empty" -> empty++;
                case "unreachable" -> unreachable++;
                default -> uninspected++;
            }
            JsonObject c = new JsonObject();
            c.add("pos", pointArray(entry.pos()));
            if (entry.partner() != null) c.add("partner", pointArray(entry.partner()));
            c.addProperty("type", entry.type());
            c.addProperty("status", entry.status());
            if ("inspected".equals(entry.status())) {
                JsonObject items = new JsonObject();
                entry.items().forEach(items::addProperty);
                c.add("items", items);
            }
            if (entry.reason() != null && !entry.reason().isEmpty()) {
                c.addProperty("reason", entry.reason());
            }
            chestsJson.add(c);
        }

        JsonObject out = new JsonObject();
        out.addProperty("ok", stopReason == null);
        out.addProperty("scanId", record.scanId);
        if (stopReason != null) out.addProperty("reason", stopReason);
        out.addProperty("inspected", inspected);
        out.addProperty("empty", empty);
        out.addProperty("unreachable", unreachable);
        out.addProperty("uninspected", uninspected);
        if (discovery.truncated()) out.addProperty("truncated", true);
        if (discovery.unloadedChunks() > 0) out.addProperty("unloadedChunks", discovery.unloadedChunks());
        out.add("chests", chestsJson);
        out.addProperty("elapsedMs", elapsedMs);
        if (state != null) out.add("state", state);
        return out;
    }

    private static JsonObject formatSummaryResponse(ScanRecord record, Discovery discovery,
                                                    String stopReason, long elapsedMs, JsonObject state) {
        int inspected = 0, empty = 0, unreachable = 0, uninspected = 0;
        int totalItems = 0;
        java.util.Set<String> uniqueItems = new java.util.HashSet<>();
        Map<String, Integer> failureReasons = new LinkedHashMap<>();
        List<ChestEntry> unreachableEntries = new ArrayList<>();
        List<ChestEntry> uninspectedEntries = new ArrayList<>();

        for (ChestEntry entry : record.chests) {
            switch (entry.status()) {
                case "inspected" -> {
                    inspected++;
                    for (var item : entry.items().entrySet()) {
                        if (item.getValue() > 0) {
                            uniqueItems.add(item.getKey());
                            totalItems += item.getValue();
                        }
                    }
                }
                case "empty" -> empty++;
                case "unreachable" -> {
                    unreachable++;
                    unreachableEntries.add(entry);
                    if (entry.reason() != null && !entry.reason().isEmpty()) {
                        failureReasons.merge(entry.reason(), 1, Integer::sum);
                    }
                }
                default -> {
                    uninspected++;
                    uninspectedEntries.add(entry);
                    if (entry.reason() != null && !entry.reason().isEmpty()) {
                        failureReasons.merge(entry.reason(), 1, Integer::sum);
                    }
                }
            }
        }

        boolean complete = stopReason == null && uninspected == 0 && unreachable == 0
                && !discovery.truncated() && discovery.unloadedChunks() == 0;

        JsonObject out = new JsonObject();
        out.addProperty("ok", stopReason == null);
        out.addProperty("scanId", record.scanId);
        out.addProperty("summary", true);
        if (stopReason != null) out.addProperty("reason", stopReason);
        out.addProperty("complete", complete);
        out.addProperty("inspected", inspected);
        out.addProperty("empty", empty);
        out.addProperty("unreachable", unreachable);
        out.addProperty("uninspected", uninspected);
        out.addProperty("distinctItems", uniqueItems.size());
        out.addProperty("totalItems", totalItems);
        if (discovery.truncated()) out.addProperty("truncated", true);
        if (discovery.unloadedChunks() > 0) out.addProperty("unloadedChunks", discovery.unloadedChunks());

        if (!failureReasons.isEmpty()) {
            JsonObject reasonsJson = new JsonObject();
            failureReasons.forEach(reasonsJson::addProperty);
            out.add("failureReasons", reasonsJson);
        }

        List<ChestEntry> allFailures = new ArrayList<>(unreachableEntries.size() + uninspectedEntries.size());
        allFailures.addAll(unreachableEntries);
        allFailures.addAll(uninspectedEntries);
        if (!allFailures.isEmpty()) {
            JsonArray failuresJson = new JsonArray();
            int shown = Math.min(allFailures.size(), MAX_SUMMARY_FAILURES);
            for (int i = 0; i < shown; i++) {
                ChestEntry entry = allFailures.get(i);
                JsonObject c = new JsonObject();
                c.add("pos", pointArray(entry.pos()));
                if (entry.partner() != null) c.add("partner", pointArray(entry.partner()));
                c.addProperty("type", entry.type());
                c.addProperty("status", entry.status());
                if (entry.reason() != null && !entry.reason().isEmpty()) {
                    c.addProperty("reason", entry.reason());
                }
                failuresJson.add(c);
            }
            out.add("failures", failuresJson);
            if (allFailures.size() > shown) {
                out.addProperty("failuresOmitted", allFailures.size() - shown);
            }
        }

        out.addProperty("elapsedMs", elapsedMs);
        if (state != null) out.add("state", state);
        return out;
    }

    private static JsonArray pointArray(Point p) {
        JsonArray arr = new JsonArray();
        arr.add(p.x());
        arr.add(p.y());
        arr.add(p.z());
        return arr;
    }
}
