package com.neurobridge.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.neurobridge.api.ApiFailure;
import com.neurobridge.api.BlockIds;
import com.neurobridge.api.GuiApi;
import com.neurobridge.api.InventoryApi;
import com.neurobridge.mcp.ChestRegistry.ChestEntry;
import com.neurobridge.mcp.TakeJournal.Counts;
import com.neurobridge.mcp.CollectCheckpoint.Point;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Selective client-side item collection constrained strictly to inspected chests from a scanId.
 */
final class ChestTake {
    private ChestTake() {}

    static JsonObject call(JsonObject args) throws Exception {
        StorageInput.TakeArgs parsed = StorageInput.parseTake(args);
        Map<String, Integer> requested = resolveRequestedItems(parsed.rawItems());
        UUID runId = parsed.runId() != null ? parsed.runId() : UUID.randomUUID();
        int timeout = parsed.timeout();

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
                throw new ApiFailure("screen_open", "Close open container before collecting from chests");
            }
            return ScriptEngine.get().action("storage.take",
                    () -> execute(session, order(session, parsed.scanId(), requested, runId, true), timeout, false), timeout + 5);
        } finally {
            SmeltProcedure.INPUT.unlock();
        }
    }

    static TakeJournal order(ChestOps.ClientSession session, String scanId, Map<String, Integer> items,
                             UUID id, boolean create) {
        var order = new TakeJournal.Order(id, scanId, session.worldKey(), session.dimension(), session.playerUuid(), items);
        return TakeJournal.open(Minecraft.getInstance().gameDirectory.toPath().resolve("config/neurobridge-takes"),
                order, create);
    }

    static JsonObject executeForFlow(ChestOps.ClientSession session, TakeJournal run, int timeout,
                                     boolean reconcile) throws Exception {
        if (ScriptEngine.submitToGameThread(GuiApi::isOpen)) {
            if (ScriptEngine.get().cleanupRequired() != null)
                throw new ApiFailure("cleanup_required", "Check cursor and menu before continuing");
            throw new ApiFailure("screen_open", "Close open container before collecting from chests");
        }
        if (ScriptEngine.get().isRunning()) throw new ApiFailure("engine_busy", "Script active");
        if (BaritoneBridge.isAnyAvailable() && !BaritoneBridge.idleForFlow())
            throw new ApiFailure("navigation_busy", "Existing navigation");
        return ScriptEngine.get().action("flow.take", () -> execute(session, run, timeout, reconcile), timeout + 5);
    }

    private static JsonObject execute(ChestOps.ClientSession session, TakeJournal run, int timeout,
                                      boolean reconcile) {
        long startMs = System.currentTimeMillis();
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout);
        // Replaying an intent is evidence-only, even when confirmation succeeds.
        if (run.pending() != null) {
            var intent = run.pending();
            ChestEntry source = run.sources().stream().filter(c -> c.pos().equals(intent.chest())).findFirst().orElseThrow();
            var approach = ChestOps.approachChest(source.pos(), source.partner(), session, deadlineNanos, false);
            if (approach.target() == null) return formatResponse(run, 0, "needs_check", false, 0);
            var opened = ChestOps.openAndSyncChest(approach.target(), session, deadlineNanos);
            if (opened.menu() == null) return formatResponse(run, 0, "needs_check", false, 0);
            try {
                var item = BuiltInRegistries.ITEM.get(ResourceLocation.tryParse(intent.item()));
                run.confirm(sample(session, opened.menu(), source, item, deadlineNanos));
            } finally {
                ChestOps.closeOwnedChest(opened.menu());
            }
            return formatResponse(run, 1, run.pending() == null ? null : "needs_check",
                    false, System.currentTimeMillis() - startMs);
        }
        if (reconcile || run.remaining().isEmpty())
            return formatResponse(run, 0, null, false, System.currentTimeMillis() - startMs);

        Set<Point> skipped = new HashSet<>();
        int visited = 0;
        String stopReason = null;
        boolean interrupted = false;

        try (var ignored = BaritoneBridge.protectStorageTravel()) {
            while (!run.remaining().isEmpty()) {
                String abort = ChestOps.checkInterrupted(session, deadlineNanos);
                if (abort != null) {
                    stopReason = abort;
                    interrupted = true;
                    break;
                }

                Map<String, Integer> need = run.remaining();
                ChestEntry nextChest = pickNextChest(run.sources(), need, skipped);
                if (nextChest == null) {
                    stopReason = "missing_in_scanned_chests";
                    break;
                }

                ChestOps.ApproachResult approach = ChestOps.approachChest(
                        nextChest.pos(), nextChest.partner(), session, deadlineNanos, true);
                if (approach.target() == null) {
                    if (isGlobalStop(approach.reason())) {
                        stopReason = approach.reason();
                        interrupted = true;
                        break;
                    }
                    skipped.add(nextChest.pos());
                    continue;
                }

                ChestOps.OpenResult opened = ChestOps.openAndSyncChest(approach.target(), session, deadlineNanos);
                if (opened.menu() == null) {
                    if (isGlobalStop(opened.reason())) {
                        stopReason = opened.reason();
                        interrupted = true;
                        break;
                    }
                    skipped.add(nextChest.pos());
                    continue;
                }

                visited++;
                skipped.add(nextChest.pos());
                ChestMenu menu = opened.menu();
                boolean abortAfterChest = false;
                try {
                    Map<String, Integer> liveContents = ChestOps.readOpenChestItems(menu, nextChest);
                    if (liveContents == null) {
                        stopReason = "screen_closed";
                        abortAfterChest = true;
                    } else {
                        String transferStop = collectFromOpenChest(menu, run, nextChest, liveContents, session, deadlineNanos);
                        if (transferStop != null) {
                            stopReason = transferStop;
                            abortAfterChest = true;
                        }
                    }
                } finally {
                    ChestOps.closeOwnedChest(menu);
                }
                if (abortAfterChest) break;
            }
        } catch (Exception e) {
            ApiFailure failure = ApiFailure.find(e);
            stopReason = failure != null ? failure.reason() : "execution_error";
        } finally {
            ScriptEngine.stopOwnedNavigation();
        }

        if (run.pending() != null) stopReason = "needs_check";
        if (run.remaining().isEmpty() && run.pending() == null) {
            stopReason = null;
        }
        return formatResponse(run, visited, stopReason, interrupted, System.currentTimeMillis() - startMs);
    }

    private static String collectFromOpenChest(ChestMenu menu, TakeJournal run, ChestEntry source,
                                               Map<String, Integer> liveContents, ChestOps.ClientSession session, long deadline) {
        boolean sawSpaceShortage = false;
        boolean tookAnythingOrAttempted = false;
        for (var entry : new ArrayList<>(run.remaining().entrySet())) {
            String itemId = entry.getKey();
            int needed = entry.getValue();
            if (needed <= 0) continue;
            int available = liveContents.getOrDefault(itemId, 0);
            if (available <= 0) continue;

            Item item = BuiltInRegistries.ITEM.get(ResourceLocation.tryParse(itemId));
            int room = ScriptEngine.submitToGameThread(() ->
                    ChestAccess.forScan(menu, source).room(() -> playerRoomForItem(menu, item)));
            if (room < 0) return "screen_closed";
            if (room == 0) {
                sawSpaceShortage = true;
                continue;
            }

            int want = Math.min(needed, Math.min(available, room));
            Counts before = sample(session, menu, source, item, deadline);
            if (before == null || !before.cursorEmpty() || before.chest() < want) return "screen_changed";
            run.begin(itemId, source.pos(), want, before);
            tookAnythingOrAttempted = true;
            JsonObject res = InventoryApi.transferChestItem(menu, itemId, want, false,
                    () -> ChestOps.transferProblem(session, deadline, menu, source.pos()));
            if (!run.confirm(sample(session, menu, source, item, deadline))) return "needs_check";
            if (!res.get("ok").getAsBoolean()) {
                if (res.has("reason") && isGlobalStop(res.get("reason").getAsString())) return res.get("reason").getAsString();
                String detail = res.has("detail") ? res.get("detail").getAsString() : "";
                if (detail.toLowerCase().contains("space")) {
                    sawSpaceShortage = true;
                } else {
                    return res.has("reason") ? res.get("reason").getAsString() : "blocked";
                }
            }
        }
        if (!run.remaining().isEmpty() && sawSpaceShortage && !tookAnythingOrAttempted) {
            return "inventory_full";
        }
        return null;
    }

    static ChestEntry pickNextChest(List<ChestEntry> sources, Map<String, Integer> need, Set<Point> skipped) {
        List<ChestEntry> candidates = new ArrayList<>();
        for (ChestEntry entry : sources) {
            if (!"inspected".equals(entry.status()) || skipped.contains(entry.pos())) continue;
            boolean useful = false;
            for (var e : need.entrySet()) {
                if (e.getValue() > 0 && entry.items().getOrDefault(e.getKey(), 0) > 0) {
                    useful = true;
                    break;
                }
            }
            if (useful) candidates.add(entry);
        }
        if (candidates.isEmpty()) return null;
        if (candidates.size() == 1 || Minecraft.getInstance().player == null) return candidates.get(0);

        return ScriptEngine.submitToGameThread(() -> {
            BlockPos playerPos = Minecraft.getInstance().player.blockPosition();
            ChestEntry best = candidates.get(0);
            double bestDist = Double.MAX_VALUE;
            for (ChestEntry c : candidates) {
                double d = playerPos.distSqr(new BlockPos(c.pos().x(), c.pos().y(), c.pos().z()));
                if (d < bestDist) {
                    bestDist = d;
                    best = c;
                }
            }
            return best;
        });
    }

    /** Both counters and the cursor must describe one live menu in one client-thread sample. */
    private static Counts sample(ChestOps.ClientSession session, ChestMenu menu, ChestEntry source,
                                 Item item, long deadline) {
        return ScriptEngine.submitToGameThread(() -> ChestAccess.forScan(menu, source).sample(
                ChestOps.checkInterrupted(session, deadline), () -> countItems(session, menu, item)));
    }

    private static Counts countItems(ChestOps.ClientSession session, ChestMenu menu, Item item) {
        int total = 0;
        for (Slot slot : menu.slots) {
            if (slot.container instanceof Inventory) continue;
            ItemStack stack = slot.getItem();
            if (stack.is(item)) total += stack.getCount();
        }
        return new Counts(session.player().getInventory().countItem(item), total, menu.getCarried().isEmpty());
    }

    private static int playerRoomForItem(ChestMenu menu, Item item) {
        ItemStack sample = new ItemStack(item);
        int maxStack = sample.getMaxStackSize();
        int room = 0;
        for (Slot slot : menu.slots) {
            if (!(slot.container instanceof Inventory) || slot.getSlotIndex() >= 36) continue;
            if (!slot.isActive() || !slot.mayPlace(sample)) continue;
            ItemStack existing = slot.getItem();
            if (existing.isEmpty()) room += Math.min(maxStack, slot.getMaxStackSize(sample));
            else if (ItemStack.isSameItemSameTags(existing, sample)) {
                room += Math.max(0, Math.min(maxStack, slot.getMaxStackSize(sample)) - existing.getCount());
            }
        }
        return room;
    }

    private static boolean isGlobalStop(String reason) {
        return reason != null && Set.of(
                "world_changed", "death", "manual_input", "damage", "low_air",
                "combat", "aborted", "timeout", "menu_busy", "menu_changed", "cursor_occupied",
                "menu_unconfirmed", "open_timeout", "cleanup_required", "screen_open", "navigation_busy", "unsafe_navigation_settings"
        ).contains(reason);
    }

    static Map<String, Integer> parseRequestedItems(JsonObject args) {
        return resolveRequestedItems(StorageInput.parseTakeRawItems(args));
    }

    private static Map<String, Integer> resolveRequestedItems(Map<String, Integer> raw) {
        Map<String, Integer> items = new LinkedHashMap<>();
        for (var entry : raw.entrySet()) {
            String normalized = BlockIds.normalize(entry.getKey());
            ResourceLocation id = ResourceLocation.tryParse(normalized);
            if (id == null || !BuiltInRegistries.ITEM.containsKey(id) || BuiltInRegistries.ITEM.get(id) == Items.AIR) {
                throw new ApiFailure("unknown_id", "Unknown item ID: " + entry.getKey());
            }
            items.merge(id.toString(), entry.getValue(), Integer::sum);
        }
        return items;
    }

    private static JsonObject formatResponse(TakeJournal run, int visited, String stopReason,
                                             boolean interrupted, long elapsedMs) {
        Map<String, Integer> missing = run.remaining();
        boolean ok = missing.isEmpty() && run.pending() == null && stopReason == null;
        JsonObject out = new JsonObject();
        out.addProperty("ok", ok);
        out.addProperty("scanId", run.order().scanId());
        out.addProperty("runId", run.order().runId().toString());
        if (!ok) out.addProperty("reason", stopReason != null ? stopReason : "incomplete");

        JsonObject takenJson = new JsonObject();
        run.taken().forEach(takenJson::addProperty);
        out.add("taken", takenJson);

        if (!missing.isEmpty()) {
            JsonObject missingJson = new JsonObject();
            missing.forEach(missingJson::addProperty);
            out.add("missing", missingJson);
        }
        out.addProperty("chestsVisited", visited);
        if (interrupted) out.addProperty("interrupted", true);
        if (run.pending() != null) {
            var intent = run.pending();
            JsonObject u = new JsonObject();
            u.addProperty("item", intent.item());
            JsonArray pos = new JsonArray();
            pos.add(intent.chest().x());
            pos.add(intent.chest().y());
            pos.add(intent.chest().z());
            u.add("chest", pos);
            u.addProperty("expected", intent.expected());
            Counts now = run.observed();
            u.addProperty("beforePlayer", intent.before().player());
            u.addProperty("beforeChest", intent.before().chest());
            u.addProperty("playerDelta", now == null ? -1 : now.player() - intent.before().player());
            u.addProperty("chestDelta", now == null ? -1 : intent.before().chest() - now.chest());
            if (now != null) u.addProperty("cursorEmpty", now.cursorEmpty());
            out.add("uncertain", u);
        }
        out.addProperty("elapsedMs", elapsedMs);
        JsonObject state = ChestOps.stateSummary();
        if (state != null) out.add("state", state);
        return out;
    }
}
