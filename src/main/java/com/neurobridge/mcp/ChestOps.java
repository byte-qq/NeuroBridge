package com.neurobridge.mcp;

import com.google.gson.JsonObject;
import com.neurobridge.api.ApiFailure;
import com.neurobridge.api.GuiApi;
import com.neurobridge.api.HandSafety;
import com.neurobridge.api.PlayerApi;
import com.neurobridge.combat.CombatGuard;
import com.neurobridge.control.AirRescue;
import com.neurobridge.mcp.CollectCheckpoint.Point;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Shared client-side helpers for approaching, opening, reading and safely closing chests/barrels.
 */
final class ChestOps {
    private ChestOps() {}

    record ClientSession(String worldKey, String dimension, UUID playerUuid,
                         ClientLevel level, LocalPlayer player,
                         long inputEpoch, long damageEpoch) {
        static ClientSession capture() {
            return ScriptEngine.submitToGameThread(() -> {
                Minecraft mc = Minecraft.getInstance();
                if (mc.level == null || mc.player == null) {
                    throw new ApiFailure("no_world", "No world or player loaded");
                }
                return new ClientSession(
                        ChestRegistry.currentWorldKey(mc),
                        mc.level.dimension().location().toString(),
                        mc.player.getUUID(),
                        mc.level,
                        mc.player,
                        FlowGuard.inputEpoch(),
                        FlowGuard.damageEpoch()
                );
            });
        }
    }

    static String checkInterrupted(ClientSession session, long deadlineNanos) {
        return ScriptEngine.submitToGameThread(() -> {
            String problem = FlowGuard.sessionProblem(session.level(), session.player(), session.inputEpoch());
            if (problem != null) return problem;
            if (FlowGuard.damageEpoch() != session.damageEpoch()) return "damage";
            if (AirRescue.active()) return "low_air";
            if (CombatGuard.get().blocksActions()) return "combat";
            if (ScriptEngine.get().isAborted() || Thread.currentThread().isInterrupted()) return "aborted";
            if (System.nanoTime() >= deadlineNanos) return "timeout";
            return null;
        });
    }

    record ApproachResult(Point target, String reason) {}

    static ApproachResult approachChest(Point canonical, Point partner, ClientSession session,
                                        long deadlineNanos, boolean allowWalk) {
        String interrupted = checkInterrupted(session, deadlineNanos);
        if (interrupted != null) return new ApproachResult(null, interrupted);

        Point immediate = reachablePoint(canonical, partner);
        if (immediate != null) return new ApproachResult(immediate, null);
        if (!allowWalk || !BaritoneBridge.isAnyAvailable()) {
            return new ApproachResult(null, "out_of_reach");
        }

        String preCheck = ScriptEngine.submitToGameThread(() -> {
            if (GuiApi.isOpen()) return "screen_open";
            if (!BaritoneBridge.idleForFlow()) return "navigation_busy";
            JsonObject settings = BaritoneBridge.settings(new Object[]{"allowBreak", "allowPlace", "allowBreakAnyway"});
            if (!RouteProcedure.protectedSettings(settings)) return "unsafe_navigation_settings";
            if (session.player().isShiftKeyDown()) return "unsafe_interaction";
            if (!HandSafety.prepareForContainer(session.player(), true)) return "unsafe_hand";
            return null;
        });
        if (preCheck != null) return new ApproachResult(null, preCheck);

        for (Point candidate : partner == null ? new Point[]{canonical} : new Point[]{canonical, partner}) {
            interrupted = checkInterrupted(session, deadlineNanos);
            if (interrupted != null) return new ApproachResult(null, interrupted);

            long remainingMs = Math.max(0L, (deadlineNanos - System.nanoTime()) / 1_000_000L);
            if (remainingMs < 1000L) return new ApproachResult(null, "timeout");
            int legSeconds = (int) Math.max(1L, Math.min(15L, remainingMs / 1000L));
            try {
                BaritoneBridge.approachBlock(new Object[]{candidate.x(), candidate.y(), candidate.z(), legSeconds});
            } finally {
                ScriptEngine.stopOwnedNavigation();
            }
            interrupted = checkInterrupted(session, deadlineNanos);
            if (interrupted != null) return new ApproachResult(null, interrupted);

            Point reached = reachablePoint(canonical, partner);
            if (reached != null) return new ApproachResult(reached, null);
        }
        return new ApproachResult(null, "unreachable");
    }

    private static Point reachablePoint(Point canonical, Point partner) {
        return ScriptEngine.submitToGameThread(() -> {
            if (canReachContainer(canonical)) return canonical;
            if (partner != null && canReachContainer(partner)) return partner;
            return null;
        });
    }

    private static boolean canReachContainer(Point p) {
        BlockPos pos = new BlockPos(p.x(), p.y(), p.z());
        return isContainerBlock(Minecraft.getInstance().level, pos) && PlayerApi.canReachBlock(pos);
    }

    static boolean isContainerBlock(ClientLevel level, BlockPos pos) {
        if (level == null || !level.hasChunkAt(pos)) return false;
        BlockState state = level.getBlockState(pos);
        return state.getBlock() instanceof ChestBlock || state.getBlock() instanceof BarrelBlock;
    }

    record OpenResult(ChestMenu menu, String reason) {}

    static OpenResult openAndSyncChest(Point target, ClientSession session, long deadlineNanos) {
        String preCheck = ScriptEngine.submitToGameThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            String interrupted = checkInterrupted(session, deadlineNanos);
            if (interrupted != null) return interrupted;
            if (GuiApi.isOpen() && ScriptEngine.get().cleanupRequired() != null) return "cleanup_required";
            if (GuiApi.isOpen()) return "screen_open";
            BlockPos pos = new BlockPos(target.x(), target.y(), target.z());
            if (!isContainerBlock(mc.level, pos)) return "station_changed";
            if (mc.player.isShiftKeyDown()) return "unsafe_interaction";
            if (HandSafety.isHazardBucket(mc.player.getMainHandItem())
                    && !HandSafety.prepareForContainer(mc.player, false)) {
                return "unsafe_hand";
            }
            return null;
        });
        if (preCheck != null) return new OpenResult(null, preCheck);

        JsonObject interact = PlayerApi.interactBlock(new Object[]{target.x(), target.y(), target.z()},
                session.level(), session.player(), session.inputEpoch(), false,
                () -> checkInterrupted(session, deadlineNanos));
        if (!interact.get("ok").getAsBoolean()) {
            String reason = interact.has("reason") ? interact.get("reason").getAsString() : "blocked";
            return new OpenResult(null, reason);
        }

        OpenResult result = ScriptEngine.submitToGameThread(() -> {
            String interrupted = checkInterrupted(session, deadlineNanos);
            if (interrupted != null) return new OpenResult(null, interrupted);
            AbstractContainerMenu active = session.player().containerMenu;
            if (!(active instanceof ChestMenu cm) || !ScriptEngine.ownsMenu(cm)
                    || !StorageObserver.matches(cm, target)) return new OpenResult(null, "menu_changed");
            if (!cm.getCarried().isEmpty()) return new OpenResult(null, "cursor_occupied");
            return new OpenResult(cm, null);
        });
        if (result.menu() == null) ScriptEngine.closeOwnedMenu(null);
        return result;
    }

    static String transferProblem(ClientSession session, long deadline, ChestMenu menu, Point source) {
        return ScriptEngine.submitToGameThread(() -> transferProblem(checkInterrupted(session, deadline),
                () -> StorageObserver.matches(menu, source)));
    }

    // Both owned and retained transfers use this callback. ScriptEngine checks the lease per click.
    static String transferProblem(String interruption, BooleanSupplier matchesPoint) {
        if (interruption != null) return interruption;
        return matchesPoint.getAsBoolean() ? null : "menu_changed";
    }

    static Map<String, Integer> readOpenChestItems(ChestMenu menu, ChestRegistry.ChestEntry source) {
        return ScriptEngine.submitToGameThread(() -> {
            if (!ChestAccess.forScan(menu, source).readable(() -> menu.getCarried().isEmpty())) return null;
            Map<String, Integer> counts = new LinkedHashMap<>();
            for (Slot slot : menu.slots) {
                if (slot.container instanceof Inventory) continue;
                ItemStack stack = slot.getItem();
                if (!stack.isEmpty()) {
                    counts.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), stack.getCount(), Integer::sum);
                }
            }
            return counts;
        });
    }

    static void closeOwnedChest(ChestMenu menu) {
        if (menu != null && ScriptEngine.closeOwnedMenu(menu)) ScriptEngine.waitTicks(1);
    }

    static boolean isChestPair(BlockState first, BlockState second) {
        return first.getBlock() == second.getBlock()
                && second.hasProperty(ChestBlock.TYPE)
                && second.getValue(ChestBlock.TYPE) != ChestType.SINGLE
                && first.getValue(ChestBlock.TYPE) != second.getValue(ChestBlock.TYPE)
                && first.getValue(ChestBlock.FACING) == second.getValue(ChestBlock.FACING);
    }

    static JsonObject stateSummary() {
        return WorldApiCompat.compactControlAndPos();
    }

    private static final class WorldApiCompat {
        static JsonObject compactControlAndPos() {
            try {
                return com.neurobridge.api.WorldApi.playerStateForMcp(
                        null, false, () -> CombatGuard.get().lineJson(), SmeltProcedure.INPUT.isLocked());
            } catch (RuntimeException ignored) {
                return null;
            }
        }
    }
}
