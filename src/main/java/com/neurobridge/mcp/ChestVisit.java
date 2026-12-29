package com.neurobridge.mcp;

import com.google.gson.JsonObject;
import com.neurobridge.api.ApiFailure;
import com.neurobridge.api.InventoryApi;
import com.neurobridge.mcp.CollectCheckpoint.Evidence;
import com.neurobridge.mcp.CollectCheckpoint.Point;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.ChestMenu;

import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Keep exactly the observed menu across intent, transfer and reconciliation. */
final class ChestVisit implements AutoCloseable {
    private final LocalWorldMemory world;
    private ChestOps.ClientSession session;
    private ChestMenu menu;
    private Runnable release;
    private Point source;
    private final long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(120);

    ChestVisit(LocalWorldMemory world) { this.world = world; }

    private void check(UUID owner, String dimension) {
        LocalWorldMemory live = LocalWorldMemory.current();
        if (session == null) session = ChestOps.ClientSession.capture();
        if (live.server() != world.server() || !dimension.equals(live.dimension().location().toString())
                || !owner.equals(session.playerUuid())) throw new ApiFailure("world_changed", "Check world and player");
        String reason = ChestOps.checkInterrupted(session, deadline);
        if (reason != null) throw new ApiFailure(reason, "Collection interrupted");
    }

    Evidence inspect(UUID owner, String dimension, Point point, String id) throws Exception {
        check(owner, dimension);
        if (!point.equals(source)) {
            close();
            source = point;
            ScriptEngine.get().action("collect.open", () -> {
                var opened = ChestOps.openAndSyncChest(source, session, deadline);
                menu = opened.menu();
                if (menu == null) {
                    String reason = opened.reason();
                    if (java.util.Set.of("out_of_reach", "blocked", "chest_blocked", "station_changed").contains(reason))
                        reason = "station_unavailable";
                    throw new ApiFailure(reason, "Cannot open collection source");
                }
                release = ScriptEngine.submitToGameThread(() -> ScriptEngine.retainMenu(menu));
                return new JsonObject();
            });
        }
        return ScriptEngine.submitToGameThread(() -> {
            requireEvidence(menu != null, () -> ChestOps.transferProblem(session, deadline, menu, source),
                    () -> menu.getCarried().isEmpty());
            var item = BuiltInRegistries.ITEM.get(new ResourceLocation(id));
            int count = 0;
            for (int i = 0; i < menu.getRowCount() * 9; i++) {
                var stack = menu.getSlot(i).getItem();
                if (stack.is(item)) count += stack.getCount();
            }
            StorageObserver.observe();
            return new Evidence(session.player().getInventory().countItem(item), count, 0);
        });
    }

    // Evidence is read between actions, after collect.open has handed off its lease.
    static void requireEvidence(boolean hasMenu, Supplier<String> problem, BooleanSupplier cursorEmpty) {
        if (!hasMenu || problem.get() != null || !cursorEmpty.getAsBoolean())
            throw new ApiFailure("screen_closed", "Check collection menu");
    }

    JsonObject transfer(UUID owner, String dimension, String id, int amount, boolean deposit) throws Exception {
        return ScriptEngine.get().action("collect.transfer", () -> {
            check(owner, dimension);
            return transferIfMatching(ScriptEngine.submitToGameThread(() -> StorageObserver.matches(menu, source)),
                    () -> InventoryApi.transferChestItem(menu, id, amount, deposit,
                            () -> ChestOps.transferProblem(session, deadline, menu, source)));
        });
    }

    static JsonObject transferIfMatching(boolean matches, Supplier<JsonObject> transfer) {
        if (!matches) throw new ApiFailure("screen_closed", "Collection source changed");
        return transfer.get();
    }

    public void close() {
        if (release != null) release.run();
        release = null;
        menu = null;
        source = null;
    }
}
