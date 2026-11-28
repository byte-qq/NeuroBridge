package com.neurobridge.api;

import com.neurobridge.config.NeuroConfig;
import com.neurobridge.control.PlayerController;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
import dev.latvian.mods.rhino.Context;
import dev.latvian.mods.rhino.Function;
import dev.latvian.mods.rhino.NativeArray;
import dev.latvian.mods.rhino.Scriptable;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.InBedChatScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.Arrays;
import java.util.List;

/**
 * Full player movement, rotation, interaction, chat, and status JS API ("mc.player").
 * All hotbar slot indices are cleanly 0-based (0..8).
 */
@SuppressWarnings("unused")
public final class PlayerApi {
    private static final Minecraft MC = Minecraft.getInstance();

    public static final List<String> FUNCTIONS = Arrays.asList(
            // Movement
            "forward", "back", "left", "right", "strafe", "stop",
            "jump", "jumpHold", "sneak", "sprint", "stopSprint",
            // Rotation
            "lookAt", "lookAtBlock", "setYaw", "setPitch", "getYaw", "getPitch",
            // Position & physics
            "getX", "getY", "getZ", "getPos", "getEyePos", "getVelocity",
            "distanceTo", "eyeDistanceTo",
            "isOnGround", "isInWater", "isSneaking", "isSprinting", "isSleeping",
            // Stats
            "getHealth", "getPlayerHealth", "getMaxHealth",
            "getHunger", "getPlayerHunger", "getSaturation",
            "getArmor", "getPlayerArmor", "getXpLevel", "getEffects",
            "getAttackCooldown", "getReachDistance",
            // Visibility & reach
            "canReach", "canSeeBlock",
            // Chat & commands
            "chat", "sendChat", "command",
            // Interactions & survival actions
            "attack", "attackEntity", "attackNearestHostile", "interactEntity", "interactBlock",
            "use", "useItem", "startUse", "stopUse", "eat", "eatSmart",
            "sleepAt", "sleepNearestBed", "skipNight", "wakeUp",
            "collectNearbyDrops",
            "breakBlock", "breakBlockAt",
            "placeBlock", "placeBlockAt", "jumpAndPlaceBelow",
            "swapHands", "drop", "dropAll", "pickBlock"
    );

    private PlayerApi() {}

    // ==================== Movement ====================

    public static void forward(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int ticks = args.length > 0 ? ((Number) args[0]).intValue() : 10;
        ScriptEngine.submitToGameThread(() -> PlayerController.get().setForward(true));
        ScriptEngine.waitTicks(ticks);
        ScriptEngine.submitToGameThread(() -> PlayerController.get().setForward(false));
    }

    public static void back(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int ticks = args.length > 0 ? ((Number) args[0]).intValue() : 10;
        ScriptEngine.submitToGameThread(() -> PlayerController.get().setBackward(true));
        ScriptEngine.waitTicks(ticks);
        ScriptEngine.submitToGameThread(() -> PlayerController.get().setBackward(false));
    }

    public static void left(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int ticks = args.length > 0 ? ((Number) args[0]).intValue() : 10;
        ScriptEngine.submitToGameThread(() -> PlayerController.get().setLeft(true));
        ScriptEngine.waitTicks(ticks);
        ScriptEngine.submitToGameThread(() -> PlayerController.get().setLeft(false));
    }

    public static void right(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int ticks = args.length > 0 ? ((Number) args[0]).intValue() : 10;
        ScriptEngine.submitToGameThread(() -> PlayerController.get().setRight(true));
        ScriptEngine.waitTicks(ticks);
        ScriptEngine.submitToGameThread(() -> PlayerController.get().setRight(false));
    }

    public static void strafe(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int ticks = args.length > 0 ? ((Number) args[0]).intValue() : 5;
        if (ticks >= 0) {
            right(cx, thisObj, new Object[]{ticks}, funObj);
        } else {
            left(cx, thisObj, new Object[]{-ticks}, funObj);
        }
    }

    public static void stop(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        ScriptEngine.runOnGameThread(() -> PlayerController.get().stopAll());
    }

    public static void jump(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        ScriptEngine.submitToGameThread(() -> PlayerController.get().setJumpOnce());
        ScriptEngine.waitTicks(2);
    }

    public static void jumpHold(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int ticks = args.length > 0 ? ((Number) args[0]).intValue() : 10;
        ScriptEngine.submitToGameThread(() -> PlayerController.get().setJumpHold(true));
        ScriptEngine.waitTicks(ticks);
        ScriptEngine.submitToGameThread(() -> PlayerController.get().setJumpHold(false));
    }

    public static void sneak(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        boolean on = args.length == 0 || cx.toBoolean(args[0]);
        ScriptEngine.submitToGameThread(() -> PlayerController.get().setSneak(on));
    }

    public static void sprint(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        boolean on = args.length == 0 || cx.toBoolean(args[0]);
        ScriptEngine.submitToGameThread(() -> PlayerController.get().setSprinting(on));
    }

    public static void stopSprint(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        ScriptEngine.submitToGameThread(() -> PlayerController.get().setSprinting(false));
    }

    // ==================== Rotation ====================

    public static void lookAt(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        double tx = ((Number) args[0]).doubleValue();
        double ty = ((Number) args[1]).doubleValue();
        double tz = ((Number) args[2]).doubleValue();
        ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null) return;
            Vec3 eye = MC.player.getEyePosition();
            double dx = tx - eye.x;
            double dy = ty - eye.y;
            double dz = tz - eye.z;
            double horiz = Math.sqrt(dx * dx + dz * dz);
            float yaw = (float) (Math.toDegrees(Math.atan2(-dx, dz)));
            float pitch = (float) (-Math.toDegrees(Math.atan2(dy, horiz)));
            MC.player.setYRot(yaw);
            MC.player.yHeadRot = yaw;
            MC.player.setXRot(Math.max(-90.0F, Math.min(90.0F, pitch)));
            PlayerController.get().setLook(yaw, pitch);
        });
    }

    public static void lookAtBlock(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        double x = ((Number) args[0]).doubleValue();
        double y = ((Number) args[1]).doubleValue();
        double z = ((Number) args[2]).doubleValue();
        lookAt(cx, thisObj, new Object[]{x + 0.5, y + 0.5, z + 0.5}, funObj);
    }

    public static void setYaw(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        float yaw = ((Number) args[0]).floatValue();
        ScriptEngine.submitToGameThread(() -> {
            if (MC.player != null) {
                MC.player.setYRot(yaw);
                MC.player.yHeadRot = yaw;
            }
            PlayerController.get().setYaw(yaw);
        });
    }

    public static void setPitch(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        float pitch = Math.max(-90.0F, Math.min(90.0F, ((Number) args[0]).floatValue()));
        ScriptEngine.submitToGameThread(() -> {
            if (MC.player != null) MC.player.setXRot(pitch);
            PlayerController.get().setPitch(pitch);
        });
    }

    public static double getYaw(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.player != null ? (double) MC.player.getYRot() : 0.0);
    }

    public static double getPitch(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.player != null ? (double) MC.player.getXRot() : 0.0);
    }

    // ==================== Position & Stats ====================

    public static double getX(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.player != null ? MC.player.getX() : 0.0);
    }

    public static double getY(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.player != null ? MC.player.getY() : 0.0);
    }

    public static double getZ(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.player != null ? MC.player.getZ() : 0.0);
    }

    public static Scriptable getPos(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            Scriptable obj = cx.newObject(thisObj);
            if (MC.player != null) {
                obj.put(cx, "x", obj, MC.player.getX());
                obj.put(cx, "y", obj, MC.player.getY());
                obj.put(cx, "z", obj, MC.player.getZ());
            }
            return obj;
        });
    }

    public static Scriptable getEyePos(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            Scriptable obj = cx.newObject(thisObj);
            if (MC.player != null) {
                Vec3 e = MC.player.getEyePosition();
                obj.put(cx, "x", obj, e.x);
                obj.put(cx, "y", obj, e.y);
                obj.put(cx, "z", obj, e.z);
            }
            return obj;
        });
    }

    public static Scriptable getVelocity(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            Scriptable obj = cx.newObject(thisObj);
            if (MC.player != null) {
                Vec3 v = MC.player.getDeltaMovement();
                obj.put(cx, "x", obj, v.x);
                obj.put(cx, "y", obj, v.y);
                obj.put(cx, "z", obj, v.z);
            }
            return obj;
        });
    }

    public static boolean isOnGround(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.player != null && MC.player.onGround());
    }

    public static boolean isInWater(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.player != null && MC.player.isInWater());
    }

    public static boolean isSneaking(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.player != null && MC.player.isShiftKeyDown());
    }

    public static boolean isSprinting(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.player != null && MC.player.isSprinting());
    }

    public static boolean isSleeping(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.player != null && MC.player.isSleeping());
    }

    public static double distanceTo(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        double x = ((Number) args[0]).doubleValue();
        double y = ((Number) args[1]).doubleValue();
        double z = ((Number) args[2]).doubleValue();
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null) return Double.MAX_VALUE;
            return MC.player.position().distanceTo(new Vec3(x, y, z));
        });
    }

    public static double eyeDistanceTo(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        double x = ((Number) args[0]).doubleValue();
        double y = ((Number) args[1]).doubleValue();
        double z = ((Number) args[2]).doubleValue();
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null) return Double.MAX_VALUE;
            return MC.player.getEyePosition().distanceTo(new Vec3(x, y, z));
        });
    }

    public static double getHealth(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.player != null ? (double) MC.player.getHealth() : 0.0);
    }

    public static double getPlayerHealth(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return getHealth(cx, thisObj, args, funObj);
    }

    public static double getMaxHealth(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.player != null ? (double) MC.player.getMaxHealth() : 20.0);
    }

    public static double getHunger(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.player != null ? (double) MC.player.getFoodData().getFoodLevel() : 0.0);
    }

    public static double getPlayerHunger(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return getHunger(cx, thisObj, args, funObj);
    }

    public static double getSaturation(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.player != null ? (double) MC.player.getFoodData().getSaturationLevel() : 0.0);
    }

    public static double getArmor(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.player != null ? (double) MC.player.getArmorValue() : 0.0);
    }

    public static double getPlayerArmor(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return getArmor(cx, thisObj, args, funObj);
    }

    public static double getXpLevel(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.player != null ? (double) MC.player.experienceLevel : 0.0);
    }

    public static Scriptable getEffects(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            NativeArray arr = (NativeArray) cx.newArray(thisObj, 0);
            if (MC.player == null) return arr;
            int idx = 0;
            for (MobEffectInstance eff : MC.player.getActiveEffects()) {
                Scriptable o = cx.newObject(thisObj);
                var key = BuiltInRegistries.MOB_EFFECT.getKey(eff.getEffect());
                o.put(cx, "id", o, key != null ? key.toString() : "unknown");
                o.put(cx, "amplifier", o, eff.getAmplifier());
                o.put(cx, "duration", o, eff.getDuration());
                arr.put(cx, idx++, arr, o);
            }
            return arr;
        });
    }

    public static double getAttackCooldown(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.player != null ? (double) MC.player.getAttackStrengthScale(0.0F) : 1.0);
    }

    public static double getReachDistance(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.gameMode != null ? (double) MC.gameMode.getPickRange() : 4.5);
    }

    // ==================== Reach & Fixed Visibility ====================

    public static boolean canReach(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null || MC.gameMode == null) return false;
            double reach = MC.gameMode.getPickRange() + 0.5;
            return MC.player.getEyePosition().distanceTo(new Vec3(x + 0.5, y + 0.5, z + 0.5)) <= reach;
        });
    }

    /**
     * Fixed canSeeBlock: checks top face (0.96), center (0.5), and corners using OUTLINE clip
     * so flat/non-full blocks like dirt_path (height 0.9375) or slabs are accurately visible.
     */
    public static boolean canSeeBlock(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        final BlockPos pos = new BlockPos(x, y, z);
        return ScriptEngine.submitToGameThread(() -> isBlockVisibleFromEye(pos));
    }

    private static boolean isBlockVisibleFromEye(BlockPos pos) {
        if (MC.level == null || MC.player == null) return false;
        Vec3 eye = MC.player.getEyePosition();
        Vec3[] targets = new Vec3[] {
                new Vec3(pos.getX() + 0.5, pos.getY() + 0.96, pos.getZ() + 0.5),
                new Vec3(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5),
                new Vec3(pos.getX() + 0.5, pos.getY() + 0.08, pos.getZ() + 0.5),
                new Vec3(pos.getX() + 0.2, pos.getY() + 0.85, pos.getZ() + 0.2),
                new Vec3(pos.getX() + 0.8, pos.getY() + 0.85, pos.getZ() + 0.8)
        };
        for (Vec3 target : targets) {
            BlockHitResult bhr = MC.level.clip(new ClipContext(eye, target, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, MC.player));
            if (bhr.getType() == HitResult.Type.BLOCK && bhr.getBlockPos().equals(pos)) {
                return true;
            }
        }
        return false;
    }

    // ==================== Chat & Commands ====================

    public static boolean chat(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String msg = cx.toString(args[0]);
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null || MC.player.connection == null) return false;
            if (msg.startsWith("/")) {
                MC.player.connection.sendCommand(msg.substring(1));
            } else {
                MC.player.connection.sendChat(msg);
            }
            return true;
        });
    }

    public static boolean sendChat(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return chat(cx, thisObj, args, funObj);
    }

    public static boolean command(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String raw = cx.toString(args[0]);
        String cmd = raw.startsWith("/") ? raw.substring(1) : raw;
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null || MC.player.connection == null) return false;
            MC.player.connection.sendCommand(cmd);
            return true;
        });
    }

    // ==================== Interaction ====================

    public static boolean attack(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (args.length > 0 && args[0] instanceof Number num) {
            int entityId = num.intValue();
            return ScriptEngine.submitToGameThread(() -> {
                if (MC.player == null || MC.level == null || MC.gameMode == null) return false;
                Entity e = MC.level.getEntity(entityId);
                if (e == null) return false;
                MC.gameMode.attack(MC.player, e);
                MC.player.swing(InteractionHand.MAIN_HAND);
                return true;
            });
        }
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null || MC.gameMode == null) return false;
            if (MC.hitResult instanceof net.minecraft.world.phys.EntityHitResult ehr) {
                MC.gameMode.attack(MC.player, ehr.getEntity());
                MC.player.swing(InteractionHand.MAIN_HAND);
                return true;
            }
            MC.player.swing(InteractionHand.MAIN_HAND);
            return false;
        });
    }

    public static boolean attackEntity(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return attack(cx, thisObj, args, funObj);
    }

    public static boolean interactEntity(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int entityId = ((Number) args[0]).intValue();
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null || MC.level == null || MC.gameMode == null) return false;
            Entity e = MC.level.getEntity(entityId);
            if (e == null) return false;
            MC.gameMode.interact(MC.player, e, InteractionHand.MAIN_HAND);
            return true;
        });
    }

    /**
     * Right-clicks a block (chests, furnaces, crafting tables, doors, levers, etc.).
     */
    public static boolean interactBlock(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        final BlockPos pos = new BlockPos(x, y, z);
        lookAt(cx, thisObj, new Object[]{x + 0.5, y + 0.5, z + 0.5}, funObj);
        ScriptEngine.waitTicks(1);
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null || MC.level == null || MC.gameMode == null) return false;
            BlockHitResult bhr = new BlockHitResult(
                    new Vec3(x + 0.5, y + 0.5, z + 0.5),
                    Direction.UP,
                    pos,
                    false
            );
            MC.gameMode.useItemOn(MC.player, InteractionHand.MAIN_HAND, bhr);
            MC.player.swing(InteractionHand.MAIN_HAND);
            return true;
        });
    }

    public static boolean use(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return useItem(cx, thisObj, args, funObj);
    }

    /**
     * useItem(slot0to8?, sneak?) - switches to slot if given, optionally holds sneak, right-clicks item.
     */
    public static boolean useItem(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        Integer slot = (args.length > 0 && args[0] instanceof Number n) ? n.intValue() : null;
        boolean sneak = args.length > 1 && cx.toBoolean(args[1]);
        boolean ok = ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null || MC.gameMode == null) return false;
            if (slot != null && slot >= 0 && slot < 9) {
                MC.player.getInventory().selected = slot;
            }
            if (sneak) {
                PlayerController.get().setSneak(true);
                MC.player.setShiftKeyDown(true);
            }
            MC.gameMode.useItem(MC.player, InteractionHand.MAIN_HAND);
            return true;
        });
        ScriptEngine.waitTicks(2);
        if (sneak) {
            ScriptEngine.submitToGameThread(() -> {
                PlayerController.get().setSneak(false);
                if (MC.player != null) MC.player.setShiftKeyDown(false);
            });
        }
        return ok;
    }

    public static void startUse(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        ScriptEngine.submitToGameThread(() -> PlayerController.get().startUseItem());
    }

    public static void stopUse(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        ScriptEngine.submitToGameThread(() -> PlayerController.get().stopUseItem());
    }

    private record EatOutcome(boolean success, String reason, String itemId, int slot,
                              int hungerBefore, int hungerAfter, float hpBefore, float hpAfter) {}

    private static EatOutcome performEatInternal(Integer explicitSlot, String itemQuery, boolean allowPullFromInv, boolean restorePrevSlot) {
        if (MC.player == null || MC.gameMode == null) {
            return new EatOutcome(false, "Player not ready", "", -1, 0, 0, 0, 0);
        }
        final int hungerBefore = ScriptEngine.submitToGameThread(() -> MC.player.getFoodData().getFoodLevel());
        final float hpBefore = ScriptEngine.submitToGameThread(() -> MC.player.getHealth());
        final int prevSelected = ScriptEngine.submitToGameThread(() -> MC.player.getInventory().selected);

        int[] resolved = ScriptEngine.submitToGameThread(() -> {
            Inventory inv = MC.player.getInventory();
            int slot = -1;
            if (explicitSlot != null && explicitSlot >= 0 && explicitSlot < 36) {
                ItemStack st = inv.getItem(explicitSlot);
                if (!st.isEmpty() && st.isEdible()) slot = explicitSlot;
            } else if (itemQuery != null && !itemQuery.isEmpty()) {
                for (int i = 0; i < (allowPullFromInv ? 36 : 9); i++) {
                    ItemStack st = inv.getItem(i);
                    if (!st.isEmpty() && st.isEdible() && InventoryApi.matchesItem(st, itemQuery)) {
                        slot = i;
                        break;
                    }
                }
            } else {
                slot = InventoryApi.findBestFoodSlot(allowPullFromInv);
            }
            if (slot < 0) return new int[]{-1, 0};
            if (slot >= 9) {
                int targetHotbar = 8;
                ResourceLocation key = BuiltInRegistries.ITEM.getKey(inv.getItem(slot).getItem());
                if (key == null || !InventoryApi.refillHotbarFromMain(targetHotbar, key.toString())) {
                    return new int[]{-2, 0};
                }
                slot = targetHotbar;
            }
            ItemStack food = inv.getItem(slot);
            boolean canEat = MC.player.canEat(false);
            if (!canEat) return new int[]{slot, 1};
            inv.selected = slot;
            return new int[]{slot, 2};
        });

        int useSlot = resolved[0];
        int state = resolved[1];
        if (useSlot == -1) return new EatOutcome(false, "No edible food found", "", -1, hungerBefore, hungerBefore, hpBefore, hpBefore);
        if (useSlot == -2) return new EatOutcome(false, "Failed to pull food from main inventory (close open GUI)", "", -1, hungerBefore, hungerBefore, hpBefore, hpBefore);
        if (state == 1) return new EatOutcome(false, "Hunger already full", "", useSlot, hungerBefore, hungerBefore, hpBefore, hpBefore);

        String itemId = ScriptEngine.submitToGameThread(() -> {
            ItemStack st = MC.player.getInventory().getItem(useSlot);
            ResourceLocation k = BuiltInRegistries.ITEM.getKey(st.getItem());
            return k != null ? k.toString() : "unknown";
        });

        ScriptEngine.submitToGameThread(() -> PlayerController.get().startUseItem());
        boolean sawUsing = false;
        for (int i = 0; i < 60 && !ScriptEngine.get().isAborted(); i++) {
            ScriptEngine.waitTicks(1);
            boolean using = ScriptEngine.submitToGameThread(() -> MC.player != null && MC.player.isUsingItem());
            if (using) sawUsing = true;
            if (sawUsing && !using) break;
            int curHunger = ScriptEngine.submitToGameThread(() -> MC.player != null ? MC.player.getFoodData().getFoodLevel() : hungerBefore);
            if (curHunger > hungerBefore && !using) break;
        }
        ScriptEngine.submitToGameThread(() -> PlayerController.get().stopUseItem());
        ScriptEngine.waitTicks(1);

        if (restorePrevSlot && prevSelected >= 0 && prevSelected < 9) {
            ScriptEngine.submitToGameThread(() -> {
                if (MC.player != null) MC.player.getInventory().selected = prevSelected;
            });
        }

        int hungerAfter = ScriptEngine.submitToGameThread(() -> MC.player != null ? MC.player.getFoodData().getFoodLevel() : hungerBefore);
        float hpAfter = ScriptEngine.submitToGameThread(() -> MC.player != null ? MC.player.getHealth() : hpBefore);
        boolean ok = hungerAfter > hungerBefore || sawUsing;
        return new EatOutcome(ok, ok ? "ok" : "Did not finish eating", itemId, useSlot, hungerBefore, hungerAfter, hpBefore, hpAfter);
    }

    /**
     * eat(slotOrQuery?, allowPullFromInv?) - eats food reliably using held right-click ticks and restores previous slot.
     */
    public static boolean eat(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        Integer slot = (args.length > 0 && args[0] instanceof Number n) ? n.intValue() : null;
        String query = (slot == null && args.length > 0 && args[0] != null && args[0] != dev.latvian.mods.rhino.Undefined.instance)
                ? cx.toString(args[0]) : null;
        boolean pull = args.length == 0 || (args.length > 1 ? cx.toBoolean(args[1]) : true);
        return performEatInternal(slot, query, pull, true).success();
    }

    public static Scriptable eatSmart(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        Integer slot = (args.length > 0 && args[0] instanceof Number n) ? n.intValue() : null;
        String query = (slot == null && args.length > 0 && args[0] != null && args[0] != dev.latvian.mods.rhino.Undefined.instance)
                ? cx.toString(args[0]) : null;
        boolean pull = args.length <= 1 || cx.toBoolean(args[1]);
        EatOutcome out = performEatInternal(slot, query, pull, true);
        Scriptable res = cx.newObject(thisObj);
        res.put(cx, "success", res, out.success());
        res.put(cx, "reason", res, out.reason());
        res.put(cx, "item", res, out.itemId());
        res.put(cx, "slot", res, out.slot());
        res.put(cx, "hungerBefore", res, out.hungerBefore());
        res.put(cx, "hungerAfter", res, out.hungerAfter());
        res.put(cx, "hpBefore", res, out.hpBefore());
        res.put(cx, "hpAfter", res, out.hpAfter());
        return res;
    }

    // ==================== Sleeping & Night Skip ====================

    public static boolean wakeUp(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null) return false;
            if (MC.screen instanceof InBedChatScreen) {
                MC.player.stopSleeping();
                MC.setScreen(null);
                return true;
            }
            if (MC.player.isSleeping()) {
                MC.player.stopSleeping();
                return true;
            }
            return false;
        });
    }

    private record SleepOutcome(boolean success, String reason, BlockPos bedPos, boolean slept, boolean isDayAfter) {}

    private static SleepOutcome sleepAtInternal(BlockPos bedPos) {
        if (MC.player == null || MC.level == null || MC.gameMode == null) {
            return new SleepOutcome(false, "Player/world not ready", bedPos, false, false);
        }
        boolean isBed = ScriptEngine.submitToGameThread(() -> MC.level.getBlockState(bedPos).getBlock() instanceof BedBlock);
        if (!isBed) {
            return new SleepOutcome(false, "Target is not a bed", bedPos, false, ScriptEngine.submitToGameThread(() -> MC.level.isDay()));
        }
        double dist = ScriptEngine.submitToGameThread(() ->
                MC.player.getEyePosition().distanceTo(new Vec3(bedPos.getX() + 0.5, bedPos.getY() + 0.5, bedPos.getZ() + 0.5)));
        double reach = ScriptEngine.submitToGameThread(() -> (double) MC.gameMode.getPickRange() + 1.0);
        if (dist > reach) {
            return new SleepOutcome(false, "Bed out of reach (" + String.format("%.1f", dist) + "m)", bedPos, false, false);
        }

        ScriptEngine.submitToGameThread(() -> {
            Vec3 eye = MC.player.getEyePosition();
            double dx = (bedPos.getX() + 0.5) - eye.x;
            double dy = (bedPos.getY() + 0.5) - eye.y;
            double dz = (bedPos.getZ() + 0.5) - eye.z;
            double horiz = Math.sqrt(dx * dx + dz * dz);
            float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
            float pitch = (float) -Math.toDegrees(Math.atan2(dy, horiz));
            MC.player.setYRot(yaw);
            MC.player.yHeadRot = yaw;
            MC.player.setXRot(Math.max(-90.0F, Math.min(90.0F, pitch)));
            BlockHitResult bhr = new BlockHitResult(
                    new Vec3(bedPos.getX() + 0.5, bedPos.getY() + 0.56, bedPos.getZ() + 0.5),
                    Direction.UP, bedPos, false);
            MC.gameMode.useItemOn(MC.player, InteractionHand.MAIN_HAND, bhr);
            MC.player.swing(InteractionHand.MAIN_HAND);
        });

        boolean enteredBed = false;
        for (int i = 0; i < 30 && !ScriptEngine.get().isAborted(); i++) {
            ScriptEngine.waitTicks(1);
            boolean sleeping = ScriptEngine.submitToGameThread(() -> MC.player != null && MC.player.isSleeping());
            if (sleeping) {
                enteredBed = true;
                break;
            }
        }
        if (!enteredBed) {
            boolean dayNow = ScriptEngine.submitToGameThread(() -> MC.level != null && MC.level.isDay());
            return new SleepOutcome(false, "Could not sleep (daytime, obstructed, or monsters nearby)", bedPos, false, dayNow);
        }

        // Wait until night finishes (vanilla sleep takes ~100 ticks / 5s)
        for (int i = 0; i < 160 && !ScriptEngine.get().isAborted(); i++) {
            ScriptEngine.waitTicks(2);
            boolean stillSleeping = ScriptEngine.submitToGameThread(() -> MC.player != null && MC.player.isSleeping());
            boolean dayNow = ScriptEngine.submitToGameThread(() -> MC.level != null && MC.level.isDay() && !MC.level.isThundering());
            if (!stillSleeping || dayNow) break;
        }
        ScriptEngine.waitTicks(2);
        boolean dayAfter = ScriptEngine.submitToGameThread(() -> MC.level != null && MC.level.isDay());
        return new SleepOutcome(dayAfter, dayAfter ? "Slept until morning" : "Woke up before day", bedPos, true, dayAfter);
    }

    private static Scriptable serializeSleepOutcome(Context cx, Scriptable scope, SleepOutcome o) {
        Scriptable res = cx.newObject(scope);
        res.put(cx, "success", res, o.success());
        res.put(cx, "reason", res, o.reason());
        res.put(cx, "slept", res, o.slept());
        res.put(cx, "isDayAfter", res, o.isDayAfter());
        if (o.bedPos() != null) {
            Scriptable bp = cx.newObject(scope);
            bp.put(cx, "x", bp, o.bedPos().getX());
            bp.put(cx, "y", bp, o.bedPos().getY());
            bp.put(cx, "z", bp, o.bedPos().getZ());
            res.put(cx, "bedPos", res, bp);
        }
        return res;
    }

    public static Scriptable sleepAt(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        BlockPos pos = new BlockPos(((Number) args[0]).intValue(), ((Number) args[1]).intValue(), ((Number) args[2]).intValue());
        return serializeSleepOutcome(cx, thisObj, sleepAtInternal(pos));
    }

    public static Scriptable sleepNearestBed(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int radius = args.length > 0 ? ((Number) args[0]).intValue() : 32;
        boolean walk = args.length <= 1 || cx.toBoolean(args[1]);
        List<BlockPos> beds = ScriptEngine.submitToGameThread(() ->
                WorldApi.findMatchingBlocksList(st -> st.getBlock() instanceof BedBlock, radius, 5));
        if (beds.isEmpty()) {
            boolean dayNow = ScriptEngine.submitToGameThread(() -> MC.level != null && MC.level.isDay());
            return serializeSleepOutcome(cx, thisObj, new SleepOutcome(false, "No bed found within " + radius + " blocks", null, false, dayNow));
        }

        BlockPos bed = beds.get(0);
        double dist = ScriptEngine.submitToGameThread(() ->
                MC.player != null ? MC.player.getEyePosition().distanceTo(new Vec3(bed.getX() + 0.5, bed.getY() + 0.5, bed.getZ() + 0.5)) : 999.0);

        if (walk && dist > 3.8 && BaritoneBridge.isAnyAvailable()) {
            BaritoneBridge.gotoNearInternal(bed.getX(), bed.getY(), bed.getZ(), 2);
            long deadline = System.currentTimeMillis() + 18000L;
            ScriptEngine.waitTicks(5);
            while (System.currentTimeMillis() < deadline && !ScriptEngine.get().isAborted()) {
                double d = ScriptEngine.submitToGameThread(() ->
                        MC.player != null ? MC.player.getEyePosition().distanceTo(new Vec3(bed.getX() + 0.5, bed.getY() + 0.5, bed.getZ() + 0.5)) : 999.0);
                if (d <= 3.5) {
                    BaritoneBridge.cancelInternal();
                    break;
                }
                if (!BaritoneBridge.isActiveInternal()) break;
                ScriptEngine.waitTicks(3);
            }
            if (BaritoneBridge.isActiveInternal()) BaritoneBridge.cancelInternal();
            ScriptEngine.waitTicks(2);
        }

        return serializeSleepOutcome(cx, thisObj, sleepAtInternal(bed));
    }

    public static Scriptable skipNight(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int radius = args.length > 0 ? ((Number) args[0]).intValue() : 32;
        boolean needsSleep = ScriptEngine.submitToGameThread(() ->
                MC.level != null && (MC.level.isNight() || MC.level.isThundering()));
        if (!needsSleep) {
            return serializeSleepOutcome(cx, thisObj, new SleepOutcome(true, "Already day", null, false, true));
        }
        return sleepNearestBed(cx, thisObj, new Object[]{radius, true}, funObj);
    }

    // ==================== Combat & Loot Pickup ====================

    public static Scriptable attackNearestHostile(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        double maxRange = args.length > 0 ? ((Number) args[0]).doubleValue() : 4.2;
        Scriptable res = cx.newObject(thisObj);
        Entity target = ScriptEngine.submitToGameThread(() -> {
            if (MC.level == null || MC.player == null) return null;
            AABB box = MC.player.getBoundingBox().inflate(maxRange);
            Entity best = null;
            double bestDist = Double.MAX_VALUE;
            for (Entity e : MC.level.getEntities(MC.player, box)) {
                if (e instanceof Enemy && e.isAlive()) {
                    double d = MC.player.distanceTo(e);
                    if (d <= maxRange && d < bestDist) {
                        bestDist = d;
                        best = e;
                    }
                }
            }
            return best;
        });
        if (target == null) {
            res.put(cx, "hit", res, false);
            res.put(cx, "reason", res, "No hostile mob in range");
            return res;
        }

        for (int i = 0; i < 15 && !ScriptEngine.get().isAborted(); i++) {
            float cd = ScriptEngine.submitToGameThread(() -> MC.player != null ? MC.player.getAttackStrengthScale(0.0F) : 1.0F);
            if (cd >= 0.9F) break;
            ScriptEngine.waitTicks(1);
        }

        boolean hit = ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null || MC.gameMode == null || !target.isAlive()) return false;
            Vec3 eye = MC.player.getEyePosition();
            Vec3 aim = target.position().add(0, target.getBbHeight() * 0.5, 0);
            double dx = aim.x - eye.x, dy = aim.y - eye.y, dz = aim.z - eye.z;
            double horiz = Math.sqrt(dx * dx + dz * dz);
            float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
            float pitch = (float) -Math.toDegrees(Math.atan2(dy, horiz));
            MC.player.setYRot(yaw);
            MC.player.yHeadRot = yaw;
            MC.player.setXRot(Math.max(-90.0F, Math.min(90.0F, pitch)));
            com.neurobridge.script.TelemetryTracker.get().markCombatAttack();
            MC.gameMode.attack(MC.player, target);
            MC.player.swing(InteractionHand.MAIN_HAND);
            return true;
        });

        res.put(cx, "hit", res, hit);
        res.put(cx, "target", res, target.getName().getString());
        res.put(cx, "entityId", res, target.getId());
        return res;
    }

    public static int collectNearbyDrops(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        double radius = args.length > 0 ? ((Number) args[0]).doubleValue() : 10.0;
        int maxItems = args.length > 1 ? ((Number) args[1]).intValue() : 10;
        int visited = 0;
        for (int i = 0; i < maxItems && !ScriptEngine.get().isAborted(); i++) {
            Vec3 dropPos = ScriptEngine.submitToGameThread(() -> {
                if (MC.level == null || MC.player == null) return null;
                AABB box = MC.player.getBoundingBox().inflate(radius);
                net.minecraft.world.entity.item.ItemEntity best = null;
                double bestD = Double.MAX_VALUE;
                for (Entity e : MC.level.getEntities(MC.player, box)) {
                    if (e instanceof net.minecraft.world.entity.item.ItemEntity ie && ie.isAlive()) {
                        double d = MC.player.distanceToSqr(ie);
                        if (d < bestD) {
                            bestD = d;
                            best = ie;
                        }
                    }
                }
                return best != null ? best.position() : null;
            });
            if (dropPos == null || !BaritoneBridge.isAnyAvailable()) break;
            BlockPos bp = BlockPos.containing(dropPos);
            BaritoneBridge.gotoNearInternal(bp.getX(), bp.getY(), bp.getZ(), 0);
            long deadline = System.currentTimeMillis() + 6000L;
            ScriptEngine.waitTicks(4);
            while (System.currentTimeMillis() < deadline && BaritoneBridge.isActiveInternal() && !ScriptEngine.get().isAborted()) {
                double d = ScriptEngine.submitToGameThread(() -> MC.player != null ? MC.player.position().distanceTo(dropPos) : 99.0);
                if (d <= 1.2) {
                    BaritoneBridge.cancelInternal();
                    break;
                }
                ScriptEngine.waitTicks(2);
            }
            if (BaritoneBridge.isActiveInternal()) BaritoneBridge.cancelInternal();
            visited++;
        }
        return visited;
    }

    public static boolean breakBlock(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        BlockPos pos = ScriptEngine.submitToGameThread(() -> {
            if (MC.hitResult instanceof BlockHitResult bhr) return bhr.getBlockPos();
            return null;
        });
        if (pos == null) return false;
        return breakBlockAt(cx, thisObj, new Object[]{pos.getX(), pos.getY(), pos.getZ()}, funObj);
    }

    public static boolean breakBlockAt(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (!NeuroConfig.get().allowBreak) return false;
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        final boolean autoTool = args.length > 3 && (args[3] instanceof Number || cx.toBoolean(args[3]));
        final int minDur = (args.length > 3 && args[3] instanceof Number n) ? n.intValue() : 5;
        final BlockPos pos = new BlockPos(x, y, z);

        Direction dir = ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null || MC.level == null || MC.gameMode == null) return null;
            if (MC.level.getBlockState(pos).isAir()) return null;
            double reach = MC.gameMode.getPickRange() + 1.0;
            if (MC.player.getEyePosition().distanceTo(new Vec3(x + 0.5, y + 0.5, z + 0.5)) > reach) return null;
            if (!isBlockVisibleFromEye(pos)) return null;

            if (autoTool) {
                InventoryApi.selectBestToolInternal(pos, minDur);
            }

            Vec3 eye = MC.player.getEyePosition();
            Direction best = Direction.UP;
            double bestDist = Double.MAX_VALUE;
            for (Direction d : Direction.values()) {
                double fx = x + 0.5 + d.getStepX() * 0.5;
                double fy = y + 0.5 + d.getStepY() * 0.5;
                double fz = z + 0.5 + d.getStepZ() * 0.5;
                double dist = eye.distanceToSqr(fx, fy, fz);
                if (dist < bestDist) {
                    bestDist = dist;
                    best = d;
                }
            }
            PlayerController.get().startBreaking(pos, best);
            MC.gameMode.startDestroyBlock(pos, best);
            return best;
        });
        if (dir == null) return false;
        return ScriptEngine.waitForBreak(pos);
    }

    public static boolean placeBlock(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (!NeuroConfig.get().allowPlace) return false;
        final int slot = args.length > 0 ? ((Number) args[0]).intValue() : -1;
        boolean ok = ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null || MC.gameMode == null) return false;
            if (slot >= 0 && slot < 9) MC.player.getInventory().selected = slot;
            if (MC.hitResult instanceof BlockHitResult bhr) {
                MC.gameMode.useItemOn(MC.player, InteractionHand.MAIN_HAND, bhr);
                MC.player.swing(InteractionHand.MAIN_HAND);
                return true;
            }
            return false;
        });
        if (ok) ScriptEngine.waitTicks(2);
        return ok;
    }

    /**
     * placeBlockAt(x, y, z, slot0to8?) - exact block placement with adjacent face lookup.
     * Returns {success: boolean, reason?: string}.
     */
    public static Scriptable placeBlockAt(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        Scriptable res = cx.newObject(thisObj);
        if (!NeuroConfig.get().allowPlace) {
            res.put(cx, "success", res, false);
            res.put(cx, "reason", res, "Place disabled in config");
            return res;
        }
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        int slot = args.length > 3 ? ((Number) args[3]).intValue() : -1;
        final BlockPos targetPos = new BlockPos(x, y, z);

        PlacementAttempt attempt = ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null || MC.level == null || MC.gameMode == null) {
                return PlacementAttempt.rejected("Player/world not ready");
            }
            BlockState existing = MC.level.getBlockState(targetPos);
            if (!existing.isAir() && !existing.canBeReplaced()) return PlacementAttempt.rejected("Target block is occupied");
            if (new AABB(targetPos).intersects(MC.player.getBoundingBox())) {
                return PlacementAttempt.rejected("Player hitbox blocks placement");
            }
            double reach = MC.gameMode.getPickRange() + 1.0;
            if (MC.player.getEyePosition().distanceTo(new Vec3(x + 0.5, y + 0.5, z + 0.5)) > reach) {
                return PlacementAttempt.rejected("Out of reach");
            }
            ItemStack selected = slot >= 0 && slot < 9
                    ? MC.player.getInventory().getItem(slot) : MC.player.getMainHandItem();
            if (selected.isEmpty()) return PlacementAttempt.rejected("Selected slot is empty");
            if (!(selected.getItem() instanceof BlockItem item)) {
                return PlacementAttempt.rejected("Selected item is not a block item");
            }

            Vec3 eye = MC.player.getEyePosition();
            Direction bestFace = null;
            BlockPos bestNeighbor = null;
            double bestDist = Double.MAX_VALUE;
            for (Direction d : Direction.values()) {
                BlockPos neighbor = targetPos.relative(d.getOpposite());
                BlockState ns = MC.level.getBlockState(neighbor);
                if (ns.isAir() || ns.liquid() || ns.canBeReplaced()) continue;
                double fx = neighbor.getX() + 0.5 + d.getStepX() * 0.5;
                double fy = neighbor.getY() + 0.5 + d.getStepY() * 0.5;
                double fz = neighbor.getZ() + 0.5 + d.getStepZ() * 0.5;
                double dist = eye.distanceToSqr(fx, fy, fz);
                if (dist < bestDist) {
                    bestDist = dist;
                    bestFace = d;
                    bestNeighbor = neighbor;
                }
            }
            if (bestFace == null) return PlacementAttempt.rejected("No solid neighbor face");
            Vec3 hitVec = new Vec3(
                    bestNeighbor.getX() + 0.5 + bestFace.getStepX() * 0.5,
                    bestNeighbor.getY() + 0.5 + bestFace.getStepY() * 0.5,
                    bestNeighbor.getZ() + 0.5 + bestFace.getStepZ() * 0.5
            );
            BlockHitResult bhr = new BlockHitResult(hitVec, bestFace, bestNeighbor, false);
            if (slot >= 0 && slot < 9) MC.player.getInventory().selected = slot;
            var interaction = MC.gameMode.useItemOn(MC.player, InteractionHand.MAIN_HAND, bhr);
            if (!interaction.consumesAction()) return PlacementAttempt.rejected("Block interaction did not place an item");
            MC.player.swing(InteractionHand.MAIN_HAND);
            return new PlacementAttempt(MC.level, MC.player, existing, item.getBlock(), null);
        });

        if (attempt.error() != null) {
            res.put(cx, "success", res, false);
            res.put(cx, "reason", res, attempt.error());
            return res;
        }
        ScriptEngine.waitTicks(2);
        boolean placed = ScriptEngine.submitToGameThread(() -> {
            if (MC.level != attempt.level() || MC.player != attempt.player()) return false;
            BlockState actual = MC.level.getBlockState(targetPos);
            return actual.is(attempt.expected()) && !actual.equals(attempt.previous());
        });
        res.put(cx, "success", res, placed);
        if (!placed) res.put(cx, "reason", res, "Expected block was not observed at the target");
        return res;
    }

    private record PlacementAttempt(ClientLevel level, LocalPlayer player, BlockState previous,
                                    Block expected, String error) {
        static PlacementAttempt rejected(String reason) {
            return new PlacementAttempt(null, null, null, null, reason);
        }
    }

    public static boolean jumpAndPlaceBelow(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (!NeuroConfig.get().allowPlace) return false;
        int slot = args.length > 0 ? ((Number) args[0]).intValue() : -1;
        BlockPos placePos = ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null) return null;
            if (slot >= 0 && slot < 9) MC.player.getInventory().selected = slot;
            return MC.player.blockPosition();
        });
        if (placePos == null) return false;
        setPitch(cx, thisObj, new Object[]{90}, funObj);
        ScriptEngine.submitToGameThread(() -> PlayerController.get().setJumpOnce());
        for (int t = 0; t < 7; t++) {
            ScriptEngine.waitTicks(1);
            boolean cleared = ScriptEngine.submitToGameThread(() ->
                    MC.player != null && MC.player.getY() >= placePos.getY() + 1.02);
            if (cleared) break;
        }
        Scriptable r = placeBlockAt(cx, thisObj, new Object[]{placePos.getX(), placePos.getY(), placePos.getZ(), slot}, funObj);
        return Boolean.TRUE.equals(r.get(cx, "success", r));
    }

    public static void swapHands(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null || MC.getConnection() == null) return;
            MC.getConnection().send(new net.minecraft.network.protocol.game.ServerboundPlayerActionPacket(
                    net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND,
                    BlockPos.ZERO, Direction.DOWN
            ));
        });
    }

    public static void drop(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        boolean all = args.length > 0 && cx.toBoolean(args[0]);
        ScriptEngine.submitToGameThread(() -> {
            if (MC.player != null) MC.player.drop(all);
        });
    }

    public static void dropAll(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        ScriptEngine.submitToGameThread(() -> {
            if (MC.player != null) MC.player.drop(true);
        });
    }

    public static void pickBlock(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        ScriptEngine.submitToGameThread(() -> {
            if (MC.gameMode != null && MC.player != null) {
                MC.gameMode.handlePickItem(MC.player.getInventory().selected);
            }
        });
    }
}
