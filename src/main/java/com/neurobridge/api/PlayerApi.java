package com.neurobridge.api;

import com.neurobridge.combat.CombatGuard;

import com.neurobridge.config.NeuroConfig;
import com.neurobridge.control.MiningConfirmation;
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
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.util.Mth;
import dev.latvian.mods.rhino.Undefined;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static com.neurobridge.api.ActionResult.*;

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
            "lookAt", "lookAtBlock", "lookForward", "setYaw", "setPitch", "getYaw", "getPitch",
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
            "canReach", "canSeeBlock", "canInteract",
            // Chat & commands
            "chat", "sendChat", "command",
            // Interactions & survival actions
            "attack", "attackEntity", "attackNearestHostile", "interactEntity", "interactBlock",
            "use", "useItem", "startUse", "stopUse", "eat", "eatSmart",
            "sleepAt", "sleepNearestBed", "skipNight", "wakeUp",
            "collectNearbyDrops",
            "breakBlock", "breakBlockAt",
            "placeBlock", "placeBlockAt", "placeNear", "jumpAndPlaceBelow",
            "swapHands", "drop", "dropSelectedStack", "pickBlock"
    );

    private PlayerApi() {}

    private static boolean inWorld() {
        return MC.player != null && MC.level != null && MC.gameMode != null;
    }

    private static LocalPlayer requirePlayer() {
        if (MC.player == null || MC.level == null) throw new ApiFailure("no_world", "No world loaded");
        return MC.player;
    }

    private static boolean chunkLoaded(BlockPos pos) {
        // ClientLevel.hasChunk always returns true, even for the empty fallback chunk.
        return MC.level.getChunkSource().getChunk(SectionPos.blockToSectionCoord(pos.getX()),
                SectionPos.blockToSectionCoord(pos.getZ()), ChunkStatus.FULL, false) != null;
    }

    private static String blockStatus(BlockPos pos) {
        if (!inWorld()) return NO_WORLD;
        return chunkLoaded(pos) ? OK : CHUNK_NOT_LOADED;
    }

    private static BlockPos position(Object[] args) {
        if (args.length < 3 || !integer(args[0]) || !integer(args[1]) || !integer(args[2])) return null;
        return new BlockPos(((Number) args[0]).intValue(), ((Number) args[1]).intValue(), ((Number) args[2]).intValue());
    }

    private static Scriptable vector(Context cx, Scriptable scope, Vec3 point) {
        Scriptable value = cx.newObject(scope);
        value.put(cx, "x", value, point.x);
        value.put(cx, "y", value, point.y);
        value.put(cx, "z", value, point.z);
        return value;
    }

    private record PlayerSession(ClientLevel level, LocalPlayer player) {
        static PlayerSession capture() {
            return inWorld() ? new PlayerSession(MC.level, MC.player) : null;
        }

        boolean current() {
            return inWorld() && MC.level == level && MC.player == player;
        }
    }

    private static String performPlayerChange(Consumer<LocalPlayer> change, Predicate<LocalPlayer> observed) {
        return ScriptEngine.submitToGameThread(() -> {
            if (!inWorld()) return NO_WORLD;
            change.accept(MC.player);
            return verified(observed.test(MC.player));
        });
    }

    // ==================== Movement ====================

    public static Scriptable forward(Context cx, Scriptable self, Object[] args, Function fn) {
        return move(cx, self, args, 10, PlayerController.get()::setForward, 0);
    }

    public static Scriptable back(Context cx, Scriptable self, Object[] args, Function fn) {
        return move(cx, self, args, 10, PlayerController.get()::setBackward, 180);
    }

    public static Scriptable left(Context cx, Scriptable self, Object[] args, Function fn) {
        return move(cx, self, args, 10, PlayerController.get()::setLeft, -90);
    }

    public static Scriptable right(Context cx, Scriptable self, Object[] args, Function fn) {
        return move(cx, self, args, 10, PlayerController.get()::setRight, 90);
    }

    public static Scriptable strafe(Context cx, Scriptable self, Object[] args, Function fn) {
        if (args.length > 0 && !integer(args[0])) return result(cx, self, INVALID_ARGUMENT);
        int ticks = args.length == 0 ? 5 : ((Number) args[0]).intValue();
        if (ticks == Integer.MIN_VALUE) return result(cx, self, INVALID_ARGUMENT);
        return ticks < 0 ? left(cx, self, new Object[]{-ticks}, fn) : right(cx, self, new Object[]{ticks}, fn);
    }

    private record Movement(PlayerSession session, Vec3 start, Vec3 direction) {}

    private static Scriptable move(Context cx, Scriptable scope, Object[] args, int defaultTicks,
                                   Consumer<Boolean> setMovement, float yawOffset) {
        if (args.length > 0 && !integer(args[0])) return result(cx, scope, INVALID_ARGUMENT);
        int ticks = args.length == 0 ? defaultTicks : ((Number) args[0]).intValue();
        if (ticks <= 0) return result(cx, scope, INVALID_ARGUMENT);
        Movement movement = ScriptEngine.submitToGameThread(() -> {
            PlayerSession session = PlayerSession.capture();
            if (session == null) return null;
            setMovement.accept(true);
            return new Movement(session, session.player.position(),
                    Vec3.directionFromRotation(0, session.player.getYRot() + yawOffset));
        });
        if (movement == null) return result(cx, scope, NO_WORLD);
        try {
            ScriptEngine.waitTicks(ticks);
            return result(cx, scope, ScriptEngine.submitToGameThread(() -> {
                if (!movement.session.current()) return NO_WORLD;
                return verified(MC.player.position().subtract(movement.start).dot(movement.direction) > 0.001);
            }));
        } finally {
            ScriptEngine.runOnGameThread(() -> setMovement.accept(false));
        }
    }

    public static Scriptable stop(Context cx, Scriptable self, Object[] args, Function fn) {
        PlayerController controller = PlayerController.get();
        return result(cx, self, performPlayerChange(player -> controller.stopAll(),
                player -> !controller.hasActiveMovement() && !player.isSprinting() && !player.isShiftKeyDown()));
    }

    public static Scriptable jump(Context cx, Scriptable self, Object[] args, Function fn) {
        return jumpFor(cx, self, 2, false);
    }

    public static Scriptable jumpHold(Context cx, Scriptable self, Object[] args, Function fn) {
        if (args.length > 0 && !integer(args[0])) return result(cx, self, INVALID_ARGUMENT);
        int ticks = args.length == 0 ? 10 : ((Number) args[0]).intValue();
        return ticks <= 0 ? result(cx, self, INVALID_ARGUMENT) : jumpFor(cx, self, ticks, true);
    }

    private static Scriptable jumpFor(Context cx, Scriptable scope, int ticks, boolean hold) {
        PlayerController controller = PlayerController.get();
        Movement movement = ScriptEngine.submitToGameThread(() -> {
            PlayerSession session = PlayerSession.capture();
            if (session == null) return null;
            if (hold) controller.setJumpHold(true);
            else controller.setJumpOnce();
            return new Movement(session, MC.player.position(), new Vec3(0, 1, 0));
        });
        if (movement == null) return result(cx, scope, NO_WORLD);
        boolean rose = false;
        try {
            for (int i = 0; i < ticks; i++) {
                ScriptEngine.waitTicks(1);
                String observed = ScriptEngine.submitToGameThread(() -> !movement.session.current() ? NO_WORLD
                        : verified(MC.player.getY() > movement.start.y + 0.01));
                if (NO_WORLD.equals(observed)) return result(cx, scope, NO_WORLD);
                rose |= observed.isEmpty();
                if (rose && i + 1 < ticks) {
                    ScriptEngine.waitTicks(ticks - i - 1);
                    break;
                }
            }
        } finally {
            if (hold) ScriptEngine.runOnGameThread(() -> controller.setJumpHold(false));
        }
        boolean sameWorld = ScriptEngine.submitToGameThread(movement.session::current);
        return result(cx, scope, sameWorld ? verified(rose) : NO_WORLD);
    }

    public static Scriptable sneak(Context cx, Scriptable self, Object[] args, Function fn) {
        boolean on = args.length == 0 || cx.toBoolean(args[0]);
        return result(cx, self, performPlayerChange(player -> {
            PlayerController.get().setSneak(on);
            player.setShiftKeyDown(on);
        }, player -> player.isShiftKeyDown() == on));
    }

    public static Scriptable sprint(Context cx, Scriptable self, Object[] args, Function fn) {
        boolean on = args.length == 0 || cx.toBoolean(args[0]);
        String status = performPlayerChange(player -> {
            PlayerController.get().setSprinting(on);
            if (!on) player.setSprinting(false);
        }, player -> player.isSprinting() == on);
        return result(cx, self, status, "armed", on && !NO_WORLD.equals(status));
    }

    public static Scriptable stopSprint(Context cx, Scriptable self, Object[] args, Function fn) {
        return sprint(cx, self, new Object[]{false}, fn);
    }

    // ==================== Rotation ====================

    public static Scriptable lookAt(Context cx, Scriptable self, Object[] args, Function fn) {
        if (args.length < 3 || !finiteNumber(args[0]) || !finiteNumber(args[1]) || !finiteNumber(args[2])) {
            return result(cx, self, INVALID_ARGUMENT);
        }
        Vec3 target = new Vec3(((Number) args[0]).doubleValue(), ((Number) args[1]).doubleValue(), ((Number) args[2]).doubleValue());
        return result(cx, self, ScriptEngine.submitToGameThread(() -> {
            if (!inWorld()) return NO_WORLD;
            return verified(aimAt(MC.player, target));
        }));
    }

    private static boolean aimAt(LocalPlayer player, Vec3 target) {
        Vec3 delta = target.subtract(player.getEyePosition());
        float yaw = (float) (Math.toDegrees(Math.atan2(delta.z, delta.x)) - 90);
        float pitch = (float) -Math.toDegrees(Math.atan2(delta.y, delta.horizontalDistance()));
        player.setYRot(yaw);
        player.yHeadRot = yaw;
        player.setXRot(pitch);
        PlayerController.get().setLook(yaw, pitch);
        return player.getYRot() == yaw && player.getXRot() == pitch;
    }

    public static Scriptable lookAtBlock(Context cx, Scriptable self, Object[] args, Function fn) {
        BlockPos pos = position(args);
        if (pos == null) return result(cx, self, INVALID_ARGUMENT);
        return result(cx, self, ScriptEngine.submitToGameThread(() -> {
            String ready = blockStatus(pos);
            return ready.isEmpty() ? verified(aimAt(MC.player, Vec3.atCenterOf(pos))) : ready;
        }));
    }

    public static Scriptable setYaw(Context cx, Scriptable self, Object[] args, Function fn) {
        if (args.length == 0 || !finiteNumber(args[0])) return result(cx, self, INVALID_ARGUMENT);
        float yaw = (float) (((Number) args[0]).doubleValue() % 360.0);
        return result(cx, self, performPlayerChange(player -> {
            player.setYRot(yaw);
            player.yHeadRot = yaw;
            PlayerController.get().setYaw(yaw);
        }, player -> player.getYRot() == yaw));
    }

    public static Scriptable setPitch(Context cx, Scriptable self, Object[] args, Function fn) {
        if (args.length == 0 || !finiteNumber(args[0])) return result(cx, self, INVALID_ARGUMENT);
        float pitch = Math.max(-90, Math.min(90, ((Number) args[0]).floatValue()));
        return result(cx, self, changePitch(pitch));
    }

    public static Scriptable lookForward(Context cx, Scriptable self, Object[] args, Function fn) {
        return result(cx, self, changePitch(0));
    }

    private static String changePitch(float pitch) {
        return performPlayerChange(player -> {
            player.setXRot(pitch);
            PlayerController.get().setPitch(pitch);
        }, player -> player.getXRot() == pitch);
    }


    public static double getYaw(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> (double) requirePlayer().getYRot());
    }

    public static double getPitch(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> (double) requirePlayer().getXRot());
    }

    // ==================== Position & Stats ====================

    public static double getX(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> requirePlayer().getX());
    }

    public static double getY(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> requirePlayer().getY());
    }

    public static double getZ(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> requirePlayer().getZ());
    }

    public static Scriptable getPos(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        Vec3 value = ApiRead.read(cx, () -> requirePlayer().position());
        return vector(cx, thisObj, value);
    }

    public static Scriptable getEyePos(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        Vec3 value = ApiRead.read(cx, () -> requirePlayer().getEyePosition());
        return vector(cx, thisObj, value);
    }

    public static Scriptable getVelocity(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        Vec3 value = ApiRead.read(cx, () -> requirePlayer().getDeltaMovement());
        return vector(cx, thisObj, value);
    }

    public static boolean isOnGround(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> requirePlayer().onGround());
    }

    public static boolean isInWater(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> requirePlayer().isInWater());
    }

    public static boolean isSneaking(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> requirePlayer().isShiftKeyDown());
    }

    public static boolean isSprinting(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> requirePlayer().isSprinting());
    }

    public static boolean isSleeping(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> requirePlayer().isSleeping());
    }

    public static double distanceTo(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        double x = ((Number) args[0]).doubleValue();
        double y = ((Number) args[1]).doubleValue();
        double z = ((Number) args[2]).doubleValue();
        return ApiRead.read(cx, () -> {
            return requirePlayer().position().distanceTo(new Vec3(x, y, z));
        });
    }

    public static double eyeDistanceTo(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        double x = ((Number) args[0]).doubleValue();
        double y = ((Number) args[1]).doubleValue();
        double z = ((Number) args[2]).doubleValue();
        return ApiRead.read(cx, () -> {
            return requirePlayer().getEyePosition().distanceTo(new Vec3(x, y, z));
        });
    }

    public static double getHealth(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> (double) requirePlayer().getHealth());
    }

    public static double getPlayerHealth(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return getHealth(cx, thisObj, args, funObj);
    }

    public static double getMaxHealth(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> (double) requirePlayer().getMaxHealth());
    }

    public static double getHunger(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> (double) requirePlayer().getFoodData().getFoodLevel());
    }

    public static double getPlayerHunger(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return getHunger(cx, thisObj, args, funObj);
    }

    public static double getSaturation(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> (double) requirePlayer().getFoodData().getSaturationLevel());
    }

    public static double getArmor(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> (double) requirePlayer().getArmorValue());
    }

    public static double getPlayerArmor(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return getArmor(cx, thisObj, args, funObj);
    }

    public static double getXpLevel(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> (double) requirePlayer().experienceLevel);
    }

    public static Scriptable getEffects(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> {
            NativeArray arr = (NativeArray) cx.newArray(thisObj, 0);
            int idx = 0;
            for (MobEffectInstance eff : requirePlayer().getActiveEffects()) {
                Scriptable o = cx.newObject(thisObj);
                var key = BuiltInRegistries.MOB_EFFECT.getKey(eff.getEffect());
                o.put(cx, "id", o, java.util.Objects.requireNonNull(key, "Unregistered mob effect").toString());
                o.put(cx, "amplifier", o, eff.getAmplifier());
                o.put(cx, "duration", o, eff.getDuration());
                arr.put(cx, idx++, arr, o);
            }
            return arr;
        });
    }

    public static double getAttackCooldown(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> (double) requirePlayer().getAttackStrengthScale(0.0F));
    }

    public static double getReachDistance(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> (double) requirePlayer().getBlockReach());
    }

    // ==================== Reach & Fixed Visibility ====================

    public static boolean canReach(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        return ApiRead.read(cx, () -> {
            requireChunk(new BlockPos(x, y, z));
            double reach = requirePlayer().getBlockReach() + 0.5;
            return requirePlayer().getEyePosition().distanceTo(new Vec3(x + 0.5, y + 0.5, z + 0.5)) <= reach;
        });
    }

    /** Samples the block outline so partial blocks such as slabs can be seen. */
    public static boolean canSeeBlock(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        final BlockPos pos = new BlockPos(x, y, z);
        return ApiRead.read(cx, () -> {
            requireChunk(pos);
            return hitOnBlock(pos) != null;
        });
    }

    private static void requireChunk(BlockPos pos) {
        requirePlayer();
        if (!chunkLoaded(pos)) throw new ApiFailure("chunk_not_loaded", "Chunk not loaded at " + pos.toShortString());
    }

    private static BlockHitResult trace(Vec3 eye, Vec3 target) {
        return MC.level.clip(new ClipContext(eye, target, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, MC.player));
    }

    private static BlockHitResult hitOnBlock(BlockPos pos) {
        return traceBlock(pos).hit();
    }

    private record Obstruction(String id, BlockPos pos) {}

    private record BlockTrace(BlockHitResult hit, Obstruction obstruction) {}

    private record BlockAccess(String reason, BlockHitResult hit, Obstruction obstruction) {}

    private static BlockAccess blockAccess(BlockPos pos) {
        String ready = blockStatus(pos);
        if (!ready.isEmpty()) return new BlockAccess(ready, null, null);
        BlockTrace traced = traceBlock(pos);
        if (traced.hit() != null) {
            return new BlockAccess(withinReach(traced.hit().getLocation()) ? OK : OUT_OF_REACH, traced.hit(), null);
        }
        if (!withinReach(Vec3.atCenterOf(pos))) return new BlockAccess(OUT_OF_REACH, null, null);
        return new BlockAccess(BLOCKED, null, traced.obstruction());
    }

    public static Scriptable canInteract(Context cx, Scriptable self, Object[] args, Function fn) {
        BlockPos pos = position(args);
        if (pos == null) return result(cx, self, INVALID_ARGUMENT);
        BlockAccess access = ScriptEngine.submitToGameThread(() -> blockAccess(pos));
        if (access.obstruction() == null) return result(cx, self, access.reason());
        return result(cx, self, access.reason(), "blockedBy", serializeObstruction(cx, self, access.obstruction()));
    }

    private static BlockTrace traceBlock(BlockPos pos) {
        Vec3 eye = MC.player.getEyePosition();
        BlockHitResult distant = null;
        BlockHitResult obstruction = null;
        for (AABB box : MC.level.getBlockState(pos).getShape(MC.level, pos).toAabbs()) {
            for (BlockFaceSamples.Point point : BlockFaceSamples.POINTS) {
                Vec3 sample = new Vec3(pos.getX() + box.minX + box.getXsize() * point.x(),
                        pos.getY() + box.minY + box.getYsize() * point.y(),
                        pos.getZ() + box.minZ + box.getZsize() * point.z());
                BlockHitResult hit = trace(eye, sample);
                if (hit.getType() != HitResult.Type.BLOCK) continue;
                if (hit.getBlockPos().equals(pos)) {
                    if (withinReach(hit.getLocation())) return new BlockTrace(hit, null);
                    distant = hit;
                } else if (obstruction == null) {
                    obstruction = hit;
                }
            }
        }
        if (distant != null || obstruction == null) return new BlockTrace(distant, null);
        BlockPos blocker = obstruction.getBlockPos();
        String id = BuiltInRegistries.BLOCK.getKey(MC.level.getBlockState(blocker).getBlock()).toString();
        return new BlockTrace(null, new Obstruction(id, blocker));
    }

    private static Scriptable serializeObstruction(Context cx, Scriptable scope, Obstruction obstruction) {
        Scriptable block = cx.newObject(scope);
        block.put(cx, "id", block, obstruction.id());
        block.put(cx, "pos", block, vector(cx, scope, Vec3.atLowerCornerOf(obstruction.pos())));
        return block;
    }


    public static Scriptable chat(Context cx, Scriptable self, Object[] args, Function fn) {
        return sendMessage(cx, self, args, false);
    }

    public static Scriptable sendChat(Context cx, Scriptable self, Object[] args, Function fn) {
        return chat(cx, self, args, fn);
    }

    public static Scriptable command(Context cx, Scriptable self, Object[] args, Function fn) {
        return sendMessage(cx, self, args, true);
    }

    private static Scriptable sendMessage(Context cx, Scriptable scope, Object[] args, boolean command) {
        if (args.length == 0 || !(args[0] instanceof CharSequence)) return result(cx, scope, INVALID_ARGUMENT);
        String text = cx.toString(args[0]);
        boolean sendCommand = command || text.startsWith("/");
        String message = text.startsWith("/") ? text.substring(1) : text;
        if (message.isBlank() || message.length() > 256 || message.indexOf('\n') >= 0 || message.indexOf('\r') >= 0) {
            return result(cx, scope, INVALID_ARGUMENT);
        }
        String status = ScriptEngine.submitToGameThread(() -> {
            if (!inWorld() || MC.getConnection() == null) return NO_WORLD;
            if (sendCommand) MC.getConnection().sendCommand(message);
            else MC.getConnection().sendChat(message);
            return NOT_VERIFIED;
        });
        return result(cx, scope, status, "sent", NOT_VERIFIED.equals(status));
    }

    // ==================== Interaction ====================

    private static boolean withinReach(Vec3 point) {
        return MC.player.getEyePosition().distanceToSqr(point) <= Mth.square(MC.gameMode.getPickRange());
    }

    private static boolean withinReach(Entity entity) {
        return MC.player.canReach(entity, 0);
    }

    public static Scriptable attack(Context cx, Scriptable self, Object[] args, Function fn) {
        // Tell the combat guard the agent is fighting, so it does not swing at the same mob.
        CombatGuard.get().noteManualCombat();
        if (args.length > 0 && !integer(args[0])) return result(cx, self, INVALID_ARGUMENT);
        return attackTarget(cx, self, () -> {
            if (args.length > 0) return MC.level.getEntity(((Number) args[0]).intValue());
            return MC.hitResult instanceof EntityHitResult hit ? hit.getEntity() : null;
        }, args.length > 0 ? UNKNOWN_ID : BLOCKED, false);
    }

    public static Scriptable attackEntity(Context cx, Scriptable self, Object[] args, Function fn) {
        if (args.length == 0) return result(cx, self, INVALID_ARGUMENT);
        return attack(cx, self, args, fn);
    }

    private record AttackAttempt(PlayerSession session, Entity target, float health, int hurtTime, String reason) {
        static AttackAttempt rejected(String reason) {
            return new AttackAttempt(null, null, 0, 0, reason);
        }
    }

    private static Scriptable attackTarget(Context cx, Scriptable scope, Supplier<Entity> select, String missing, boolean aim) {
        AttackAttempt attempt = ScriptEngine.submitToGameThread(() -> {
            PlayerSession session = PlayerSession.capture();
            if (session == null) return AttackAttempt.rejected(NO_WORLD);
            Entity target = select.get();
            if (target == null) return AttackAttempt.rejected(missing);
            if (!target.isAlive() || !target.isAttackable()) return AttackAttempt.rejected(BLOCKED);
            if (!withinReach(target)) return AttackAttempt.rejected(OUT_OF_REACH);
            float health = target instanceof LivingEntity living ? living.getHealth() : 0;
            int hurtTime = target instanceof LivingEntity living ? living.hurtTime : 0;
            if (aim) aimAt(MC.player, target.position().add(0, target.getBbHeight() * 0.5, 0));
            com.neurobridge.script.TelemetryTracker.get().markCombatAttack();
            MC.gameMode.attack(MC.player, target);
            MC.player.swing(InteractionHand.MAIN_HAND);
            return new AttackAttempt(session, target, health, hurtTime, OK);
        });
        if (!attempt.reason.isEmpty()) return result(cx, scope, attempt.reason);
        ScriptEngine.waitTicks(2);
        String observed = ScriptEngine.submitToGameThread(() -> {
            if (!attempt.session.current()) return NO_WORLD;
            Entity entity = attempt.target;
            return verified(entity.getRemovalReason() == Entity.RemovalReason.KILLED || entity instanceof LivingEntity living
                    && (living.getHealth() < attempt.health || living.hurtTime > attempt.hurtTime));
        });
        return result(cx, scope, observed, "target", attempt.target.getName().getString(), "entityId", attempt.target.getId());
    }

    private record InteractionState(PlayerSession session, Object screen, Object menu, ItemStack hand,
                                    boolean using, Entity vehicle, BlockState clicked, BlockState adjacent) {
        static InteractionState capture(BlockPos pos, BlockPos next) {
            return new InteractionState(PlayerSession.capture(), MC.screen, MC.player.containerMenu,
                    MC.player.getMainHandItem().copy(), MC.player.isUsingItem(), MC.player.getVehicle(),
                    pos == null ? null : MC.level.getBlockState(pos),
                    next == null ? null : MC.level.getBlockState(next));
        }

        boolean changed(BlockPos pos, BlockPos next) {
            return screen != MC.screen || menu != MC.player.containerMenu || !ItemStack.matches(hand, MC.player.getMainHandItem())
                    || using != MC.player.isUsingItem() || vehicle != MC.player.getVehicle()
                    || pos != null && !clicked.equals(MC.level.getBlockState(pos))
                    || next != null && !adjacent.equals(MC.level.getBlockState(next));
        }
    }

    private record InteractionAttempt(InteractionState before, BlockHitResult hit, BlockPos next, String reason,
                                      Obstruction obstruction) {
        InteractionAttempt(InteractionState before, BlockHitResult hit, BlockPos next, String reason) {
            this(before, hit, next, reason, null);
        }

        static InteractionAttempt rejected(String reason) {
            return new InteractionAttempt(null, null, null, reason);
        }
    }

    public static Scriptable interactEntity(Context cx, Scriptable self, Object[] args, Function fn) {
        if (args.length == 0 || !integer(args[0])) return result(cx, self, INVALID_ARGUMENT);
        int entityId = ((Number) args[0]).intValue();
        return finishInteraction(cx, self, ScriptEngine.submitToGameThread(() -> {
            if (!inWorld()) return InteractionAttempt.rejected(NO_WORLD);
            Entity target = MC.level.getEntity(entityId);
            if (target == null) return InteractionAttempt.rejected(UNKNOWN_ID);
            if (!withinReach(target)) return InteractionAttempt.rejected(OUT_OF_REACH);
            InteractionState before = InteractionState.capture(null, null);
            var interaction = MC.gameMode.interact(MC.player, target, InteractionHand.MAIN_HAND);
            if (interaction == InteractionResult.FAIL) return InteractionAttempt.rejected(BLOCKED);
            return new InteractionAttempt(before, null, null, OK);
        }));
    }

    public static Scriptable interactBlock(Context cx, Scriptable self, Object[] args, Function fn) {
        BlockPos pos = position(args);
        if (pos == null) return result(cx, self, INVALID_ARGUMENT);
        return finishInteraction(cx, self, ScriptEngine.submitToGameThread(() -> {
            if (inWorld() && MC.player.getMainHandItem().getItem() instanceof BucketItem) return useBucketAt(pos);
            BlockAccess access = blockAccess(pos);
            if (!access.reason().isEmpty()) {
                return new InteractionAttempt(null, null, null, access.reason(), access.obstruction());
            }
            BlockHitResult hit = access.hit();
            BlockPos next = pos.relative(hit.getDirection());
            if (!chunkLoaded(next)) return InteractionAttempt.rejected(CHUNK_NOT_LOADED);
            InteractionState before = InteractionState.capture(pos, next);
            var interaction = MC.gameMode.useItemOn(MC.player, InteractionHand.MAIN_HAND, hit);
            if (interaction == InteractionResult.FAIL) return InteractionAttempt.rejected(BLOCKED);
            if (interaction.shouldSwing()) MC.player.swing(InteractionHand.MAIN_HAND);
            return new InteractionAttempt(before, hit, next, OK);
        }));
    }

    private static InteractionAttempt useBucketAt(BlockPos target) {
        if (!chunkLoaded(target)) return InteractionAttempt.rejected(CHUNK_NOT_LOADED);
        Vec3 eye = MC.player.getEyePosition();
        Vec3 center = Vec3.atCenterOf(target);
        if (!withinReach(center)) return InteractionAttempt.rejected(OUT_OF_REACH);
        boolean empty = MC.player.getMainHandItem().is(Items.BUCKET);
        BlockHitResult hit = MC.level.clip(new ClipContext(eye, center, ClipContext.Block.OUTLINE,
                empty ? ClipContext.Fluid.SOURCE_ONLY : ClipContext.Fluid.NONE, MC.player));
        if (hit.getType() != HitResult.Type.BLOCK || !hit.getBlockPos().equals(target)) return InteractionAttempt.rejected(BLOCKED);
        aimAt(MC.player, center);
        return useBucketHit(hit);
    }

    private static InteractionAttempt useBucketHit(BlockHitResult hit) {
        BlockPos pos = hit.getBlockPos();
        BlockPos next = pos.relative(hit.getDirection());
        if (!chunkLoaded(pos) || !chunkLoaded(next)) return InteractionAttempt.rejected(CHUNK_NOT_LOADED);
        InteractionState before = InteractionState.capture(pos, next);
        InteractionResult interaction = MC.gameMode.useItem(MC.player, InteractionHand.MAIN_HAND);
        if (interaction == InteractionResult.FAIL || interaction == InteractionResult.PASS) return InteractionAttempt.rejected(BLOCKED);
        return new InteractionAttempt(before, hit, next, OK);
    }
    private static Scriptable finishInteraction(Context cx, Scriptable scope, InteractionAttempt attempt) {
        if ("bucket_aim".equals(attempt.reason)) return result(cx, scope, BLOCKED, "detail", "Aim at a fluid source or a block");
        if (attempt.obstruction() != null) {
            Scriptable detail = cx.newObject(scope);
            detail.put(cx, "obstructedBy", detail, serializeObstruction(cx, scope, attempt.obstruction()));
            return result(cx, scope, attempt.reason(), "detail", detail);
        }
        if (!attempt.reason.isEmpty()) return result(cx, scope, attempt.reason);
        ScriptEngine.waitTicks(2);
        BlockPos pos = attempt.hit == null ? null : attempt.hit.getBlockPos();
        String observed = NOT_VERIFIED;
        for (int check = 0; check <= 10; check++) {
            String status = ScriptEngine.submitToGameThread(() -> {
                if (!attempt.before.session.current()) return NO_WORLD;
                if (pos != null) {
                    if (!chunkLoaded(pos) || !chunkLoaded(attempt.next)) return CHUNK_NOT_LOADED;
                    if (pendingBlockUpdate(pos) || pendingBlockUpdate(attempt.next)) return null;
                }
                return verified(attempt.before.changed(pos, attempt.next));
            });
            if (status != null) {
                observed = status;
                break;
            }
            if (check < 10) ScriptEngine.waitTicks(1);
        }
        if (attempt.hit == null) return result(cx, scope, observed);
        return result(cx, scope, observed, "face", attempt.hit.getDirection().getName(),
                "hit", vector(cx, scope, attempt.hit.getLocation()));
    }

    public static Scriptable use(Context cx, Scriptable self, Object[] args, Function fn) {
        return useItem(cx, self, args, fn);
    }

    private static int optionalHotbarSlot(Object[] args, int index) {
        if (args.length <= index) return -1;
        if (!integer(args[index])) return -2;
        int slot = ((Number) args[index]).intValue();
        return slot >= -1 && slot <= 8 ? slot : -2;
    }

    public static Scriptable useItem(Context cx, Scriptable self, Object[] args, Function fn) {
        int slot = optionalHotbarSlot(args, 0);
        if (slot == -2) return result(cx, self, INVALID_ARGUMENT);
        boolean sneak = args.length > 1 && cx.toBoolean(args[1]);
        try {
            return finishInteraction(cx, self, ScriptEngine.submitToGameThread(() -> {
                if (!inWorld()) return InteractionAttempt.rejected(NO_WORLD);
                if (slot >= 0) MC.player.getInventory().selected = slot;
                if (sneak) {
                    PlayerController.get().setSneak(true);
                    MC.player.setShiftKeyDown(true);
                }
                if (MC.player.getMainHandItem().getItem() instanceof BucketItem) {
                    Vec3 eye = MC.player.getEyePosition();
                    Vec3 end = eye.add(MC.player.getViewVector(1.0f).scale(MC.gameMode.getPickRange()));
                    boolean empty = MC.player.getMainHandItem().is(Items.BUCKET);
                    BlockHitResult hit = MC.level.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE,
                            empty ? ClipContext.Fluid.SOURCE_ONLY : ClipContext.Fluid.NONE, MC.player));
                    if (hit.getType() != HitResult.Type.BLOCK) return InteractionAttempt.rejected("bucket_aim");
                    return useBucketHit(hit);
                }
                InteractionState before = InteractionState.capture(null, null);
                var interaction = MC.gameMode.useItem(MC.player, InteractionHand.MAIN_HAND);
                if (interaction == InteractionResult.FAIL) return InteractionAttempt.rejected(BLOCKED);
                return new InteractionAttempt(before, null, null, OK);
            }));
        } finally {
            if (sneak) ScriptEngine.runOnGameThread(() -> {
                PlayerController.get().setSneak(false);
                if (MC.player != null) MC.player.setShiftKeyDown(false);
            });
        }
    }

    public static Scriptable startUse(Context cx, Scriptable self, Object[] args, Function fn) {
        return holdUse(cx, self, true);
    }

    public static Scriptable stopUse(Context cx, Scriptable self, Object[] args, Function fn) {
        return holdUse(cx, self, false);
    }

    private static Scriptable holdUse(Context cx, Scriptable scope, boolean start) {
        PlayerSession session = ScriptEngine.submitToGameThread(() -> {
            PlayerSession current = PlayerSession.capture();
            if (current == null) return null;
            if (start) PlayerController.get().startUseItem();
            else PlayerController.get().stopUseItem();
            return current;
        });
        if (session == null) return result(cx, scope, NO_WORLD);
        ScriptEngine.waitTicks(2);
        return result(cx, scope, ScriptEngine.submitToGameThread(() -> !session.current() ? NO_WORLD
                : verified(MC.player.isUsingItem() == start)));
    }


    private record Meal(PlayerSession session, String reason, int slot, int previousSlot, ItemStack food,
                        int hunger, float hp) {
        static Meal rejected(String reason) {
            return new Meal(null, reason, -1, -1, ItemStack.EMPTY, 0, 0);
        }
    }

    public static Scriptable eat(Context cx, Scriptable self, Object[] args, Function fn) {
        return eatSmart(cx, self, args, fn);
    }

    public static Scriptable eatSmart(Context cx, Scriptable self, Object[] args, Function fn) {
        Integer slot = null;
        String query = null;
        if (args.length > 0 && args[0] != null && args[0] != Undefined.instance) {
            if (args[0] instanceof Number && integer(args[0])) {
                slot = ((Number) args[0]).intValue();
                if (slot < 0 || slot > 35) return result(cx, self, INVALID_ARGUMENT);
            } else if (args[0] instanceof CharSequence) {
                query = cx.toString(args[0]).trim().toLowerCase(Locale.ROOT);
                if (query.isEmpty()) return result(cx, self, INVALID_ARGUMENT);
            } else return result(cx, self, INVALID_ARGUMENT);
        }
        boolean pull = args.length <= 1 || cx.toBoolean(args[1]);
        Integer requestedSlot = slot;
        String itemQuery = query;
        Meal meal = ScriptEngine.submitToGameThread(() -> prepareMeal(requestedSlot, itemQuery, pull));
        if (!meal.reason.isEmpty()) return result(cx, self, meal.reason);
        try {
            for (int i = 0; i < 60; i++) {
                ScriptEngine.waitTicks(1);
                Scriptable observed = ScriptEngine.submitToGameThread(() -> {
                    if (!meal.session.current()) return result(cx, self, NO_WORLD);
                    int hunger = MC.player.getFoodData().getFoodLevel();
                    ItemStack remaining = MC.player.getInventory().getItem(meal.slot);
                    if (hunger <= meal.hunger && (ItemStack.matches(meal.food, remaining) || MC.player.isUsingItem())) return null;
                    return result(cx, self, OK, "item", BuiltInRegistries.ITEM.getKey(meal.food.getItem()).toString(),
                            "slot", meal.slot, "hungerBefore", meal.hunger, "hungerAfter", hunger,
                            "hpBefore", meal.hp, "hpAfter", MC.player.getHealth());
                });
                if (observed != null) return observed;
            }
            return result(cx, self, TIMEOUT);
        } finally {
            ScriptEngine.runOnGameThread(() -> {
                if (!meal.session.current()) return;
                PlayerController.get().stopUseItem();
                MC.player.getInventory().selected = meal.previousSlot;
            });
        }
    }

    private static Meal prepareMeal(Integer slot, String query, boolean pull) {
        PlayerSession session = PlayerSession.capture();
        if (session == null) return Meal.rejected(NO_WORLD);
        Inventory inv = MC.player.getInventory();
        int previousSlot = inv.selected;
        int selected = slot == null ? -1 : slot;
        if (slot == null && query == null) selected = InventoryApi.findBestFoodSlot(pull);
        if (query != null) {
            for (int i = 0; i < (pull ? 36 : 9); i++) {
                ItemStack stack = inv.getItem(i);
                if (stack.isEdible() && InventoryApi.matchesItem(stack, query)) {
                    selected = i;
                    break;
                }
            }
            if (selected < 0 && !query.contains("*")) {
                ResourceLocation key = ResourceLocation.tryParse(query);
                if (key == null) return Meal.rejected(INVALID_ARGUMENT);
                boolean known = query.contains(":") ? BuiltInRegistries.ITEM.containsKey(key)
                        : BuiltInRegistries.ITEM.keySet().stream().anyMatch(id -> id.getPath().equals(query));
                if (!known) return Meal.rejected(UNKNOWN_ID);
            }
        }
        if (selected < 0 || selected >= 9 && !pull) return Meal.rejected(BLOCKED);
        ItemStack food = inv.getItem(selected).copy();
        if (!food.isEdible() || !MC.player.canEat(false)) return Meal.rejected(BLOCKED);
        if (selected >= 9) {
            if (MC.player.containerMenu != MC.player.inventoryMenu) return Meal.rejected(BLOCKED);
            MC.gameMode.handleInventoryMouseClick(MC.player.inventoryMenu.containerId, selected, 8, ClickType.SWAP, MC.player);
            selected = 8;
            if (!ItemStack.matches(food, inv.getItem(selected))) return Meal.rejected(NOT_VERIFIED);
        }
        inv.selected = selected;
        PlayerController.get().startUseItem();
        return new Meal(session, OK, selected, previousSlot, food, MC.player.getFoodData().getFoodLevel(), MC.player.getHealth());
    }


    private record SleepOutcome(String reason, BlockPos bedPos, boolean slept, boolean day) {}
    private record SleepStart(String reason, long dayTime) {
        static SleepStart rejected(String reason) {
            return new SleepStart(reason, 0);
        }
    }

    private record SleepObservation(String reason, boolean sleeping, long dayTime) {}

    private static SleepOutcome sleepAtInternal(PlayerSession session, BlockPos bed) {
        SleepStart started = ScriptEngine.submitToGameThread(() -> {
            if (!session.current()) return SleepStart.rejected(NO_WORLD);
            if (!chunkLoaded(bed)) return SleepStart.rejected(CHUNK_NOT_LOADED);
            if (!(MC.level.getBlockState(bed).getBlock() instanceof BedBlock)) return SleepStart.rejected(BLOCKED);
            BlockHitResult hit = hitOnBlock(bed);
            if (hit == null) return SleepStart.rejected(MC.player.canReach(bed, 0) ? BLOCKED : OUT_OF_REACH);
            if (!withinReach(hit.getLocation())) return SleepStart.rejected(OUT_OF_REACH);
            long before = MC.level.getDayTime();
            if (MC.gameMode.useItemOn(MC.player, InteractionHand.MAIN_HAND, hit) == InteractionResult.FAIL) {
                return SleepStart.rejected(BLOCKED);
            }
            return new SleepStart(OK, before);
        });
        if (!started.reason().isEmpty()) return new SleepOutcome(started.reason(), bed, false, false);

        boolean slept = false;
        for (int tick = 0; tick < 320; tick++) {
            ScriptEngine.waitTicks(1);
            SleepObservation observed = ScriptEngine.submitToGameThread(() -> {
                if (!session.current()) return new SleepObservation(NO_WORLD, false, 0);
                if (!chunkLoaded(bed)) return new SleepObservation(CHUNK_NOT_LOADED, false, 0);
                return new SleepObservation(OK, MC.player.isSleeping(), MC.level.getDayTime());
            });
            if (!observed.reason.isEmpty()) return new SleepOutcome(observed.reason, bed, slept, false);
            if (slept && !observed.sleeping() && DayCycle.reachedMorning(started.dayTime(), observed.dayTime())) {
                return new SleepOutcome(OK, bed, true, true);
            }
            slept |= observed.sleeping();
            if (!slept && tick >= 29) return new SleepOutcome(NOT_VERIFIED, bed, false, false);
        }
        return new SleepOutcome(TIMEOUT, bed, slept, false);
    }

    private static Scriptable serializeSleep(Context cx, Scriptable scope, SleepOutcome outcome) {
        Scriptable res = result(cx, scope, outcome.reason, "slept", outcome.slept, "isDayAfter", outcome.day);
        if (outcome.bedPos != null) {
            BlockPos bed = outcome.bedPos;
            res.put(cx, "bedPos", res, vector(cx, scope, new Vec3(bed.getX(), bed.getY(), bed.getZ())));
        }
        return res;
    }

    public static Scriptable wakeUp(Context cx, Scriptable self, Object[] args, Function fn) {
        PlayerSession session = ScriptEngine.submitToGameThread(() -> {
            PlayerSession current = PlayerSession.capture();
            if (current == null) return null;
            if (MC.player.isSleeping()) MC.player.stopSleeping();
            if (MC.screen instanceof InBedChatScreen) MC.setScreen(null);
            return current;
        });
        if (session == null) return result(cx, self, NO_WORLD);
        ScriptEngine.waitTicks(2);
        return result(cx, self, ScriptEngine.submitToGameThread(() ->
                !session.current() ? NO_WORLD : verified(!MC.player.isSleeping() && !(MC.screen instanceof InBedChatScreen))));
    }

    public static Scriptable sleepAt(Context cx, Scriptable self, Object[] args, Function fn) {
        BlockPos pos = position(args);
        if (pos == null) return result(cx, self, INVALID_ARGUMENT);
        PlayerSession session = ScriptEngine.submitToGameThread(PlayerSession::capture);
        return session == null ? result(cx, self, NO_WORLD) : serializeSleep(cx, self, sleepAtInternal(session, pos));
    }

    public static Scriptable sleepNearestBed(Context cx, Scriptable self, Object[] args, Function fn) {
        if (args.length > 0 && (!integer(args[0]) || ((Number) args[0]).intValue() < 1)) {
            return result(cx, self, INVALID_ARGUMENT);
        }
        int radius = args.length > 0 ? ((Number) args[0]).intValue() : 32;
        boolean walk = args.length <= 1 || cx.toBoolean(args[1]);
        PlayerSession session = ScriptEngine.submitToGameThread(PlayerSession::capture);
        if (session == null) return result(cx, self, NO_WORLD);
        var beds = ScriptEngine.submitToGameThread(() -> session.current()
                ? WorldApi.findMatchingBlocks(st -> st.getBlock() instanceof BedBlock, radius, 1) : null);
        if (beds == null) return result(cx, self, NO_WORLD);
        if (beds.blocks().isEmpty()) {
            return result(cx, self, beds.unloadedChunks() > 0 ? CHUNK_NOT_LOADED : BLOCKED);
        }

        BlockPos bed = beds.blocks().get(0);
        if (walk && BaritoneBridge.isAnyAvailable()) {
            String status = ScriptEngine.submitToGameThread(() -> !session.current() ? NO_WORLD
                    : withinReach(Vec3.atCenterOf(bed)) ? OK : OUT_OF_REACH);
            if (NO_WORLD.equals(status)) return result(cx, self, NO_WORLD);
            if (OUT_OF_REACH.equals(status)) {
                String walkResult = walkNear(session, bed, 2, 18, () -> withinReach(Vec3.atCenterOf(bed)));
                if (!walkResult.isEmpty()) return result(cx, self, walkResult);
            }
        }
        return serializeSleep(cx, self, sleepAtInternal(session, bed));
    }

    public static Scriptable skipNight(Context cx, Scriptable self, Object[] args, Function fn) {
        Boolean day = ScriptEngine.submitToGameThread(() -> inWorld() ? MC.level.isDay() && !MC.level.isThundering() : null);
        if (day == null) return result(cx, self, NO_WORLD);
        if (day) return serializeSleep(cx, self, new SleepOutcome(OK, null, false, true));
        return sleepNearestBed(cx, self, new Object[]{args.length == 0 ? 32 : args[0], true}, fn);
    }

    private static String walkNear(PlayerSession session, BlockPos pos, int range, int seconds, Supplier<Boolean> reached) {
        if (!BaritoneBridge.gotoNearInternal(pos.getX(), pos.getY(), pos.getZ(), range)) return BLOCKED;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        try {
            ScriptEngine.waitTicks(4);
            while (System.nanoTime() < deadline) {
                String status = ScriptEngine.submitToGameThread(() -> !session.current() ? NO_WORLD : verified(reached.get()));
                if (!NOT_VERIFIED.equals(status)) return status;
                if (!BaritoneBridge.isActiveInternal()) return NOT_VERIFIED;
                ScriptEngine.waitTicks(2);
            }
            return TIMEOUT;
        } finally {
            if (!ScriptEngine.get().isAborted()) BaritoneBridge.cancelInternal();
        }
    }

    public static Scriptable attackNearestHostile(Context cx, Scriptable self, Object[] args, Function fn) {
        CombatGuard.get().noteManualCombat();
        if (args.length > 0 && (!finiteNumber(args[0]) || ((Number) args[0]).doubleValue() <= 0)) {
            return result(cx, self, INVALID_ARGUMENT);
        }
        double maxRange = args.length > 0 ? ((Number) args[0]).doubleValue() : 4.2;
        for (int tick = 0; tick < 15; tick++) {
            Boolean ready = ScriptEngine.submitToGameThread(() -> inWorld() ? MC.player.getAttackStrengthScale(0) >= 0.9F : null);
            if (ready == null) return result(cx, self, NO_WORLD);
            if (ready) break;
            ScriptEngine.waitTicks(1);
        }
        return attackTarget(cx, self, () -> {
            double range = Math.min(maxRange, MC.player.getEntityReach() + 1);
            AABB box = MC.player.getBoundingBox().inflate(range);
            return MC.level.getEntities(MC.player, box, e -> e instanceof Enemy && e.isAlive()
                            && withinReach(e) && MC.player.distanceToSqr(e) <= range * range)
                    .stream().min(java.util.Comparator.comparingDouble(MC.player::distanceToSqr)).orElse(null);
        }, BLOCKED, true);
    }

    private record Loot(ItemEntity entity, ItemStack stack, Vec3 position, int previousCount) {}

    public static Scriptable collectNearbyDrops(Context cx, Scriptable self, Object[] args, Function fn) {
        if (args.length > 0 && !finiteNumber(args[0]) || args.length > 1 && !integer(args[1])) {
            return result(cx, self, INVALID_ARGUMENT);
        }
        double radius = args.length > 0 ? ((Number) args[0]).doubleValue() : 10;
        int maxItems = args.length > 1 ? ((Number) args[1]).intValue() : 10;
        if (radius <= 0 || radius > 64 || maxItems <= 0) return result(cx, self, INVALID_ARGUMENT);
        PlayerSession session = ScriptEngine.submitToGameThread(PlayerSession::capture);
        if (session == null) return result(cx, self, NO_WORLD);
        int collected = 0;
        for (int i = 0; i < maxItems; i++) {
            Loot loot = ScriptEngine.submitToGameThread(() -> {
                if (!session.current()) return null;
                return MC.level.getEntitiesOfClass(ItemEntity.class, MC.player.getBoundingBox().inflate(radius),
                                e -> e.isAlive() && !e.hasPickUpDelay() && MC.player.distanceToSqr(e) <= radius * radius)
                        .stream().min(java.util.Comparator.comparingDouble(MC.player::distanceToSqr))
                        .map(e -> new Loot(e, e.getItem().copy(), e.position(), countInventory(e.getItem()))).orElse(null);
            });
            if (loot == null) {
                boolean sameWorld = ScriptEngine.submitToGameThread(session::current);
                return result(cx, self, sameWorld ? OK : NO_WORLD, "collected", collected);
            }
            if (!BaritoneBridge.isAnyAvailable()) {
                return result(cx, self, BLOCKED, "collected", collected, "detail", "Baritone is unavailable");
            }
            String approach = walkNear(session, BlockPos.containing(loot.position), 0, 6,
                    () -> !loot.entity.isAlive() || MC.player.position().distanceTo(loot.position) <= 1.2);
            if (!approach.isEmpty()) return result(cx, self, approach, "collected", collected);
            ScriptEngine.waitTicks(4);
            String pickedUp = ScriptEngine.submitToGameThread(() -> !session.current() ? NO_WORLD
                    : verified(countInventory(loot.stack) > loot.previousCount
                        && (!loot.entity.isAlive() || loot.entity.getItem().getCount() < loot.stack.getCount())));
            if (!pickedUp.isEmpty()) return result(cx, self, pickedUp, "collected", collected);
            collected++;
        }
        return result(cx, self, OK, "collected", collected);
    }

    private static int countInventory(ItemStack item) {
        return MC.player.getInventory().items.stream().filter(s -> ItemStack.isSameItemSameTags(s, item))
                .mapToInt(ItemStack::getCount).sum();
    }


    public static Scriptable breakBlock(Context cx, Scriptable self, Object[] args, Function fn) {
        if (args.length > 0) return result(cx, self, INVALID_ARGUMENT, "detail", "Use breakBlockAt(x, y, z) for coordinates");
        return breakTarget(cx, self, () -> MC.hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK
                ? hit.getBlockPos() : null, -1);
    }

    public static Scriptable breakBlockAt(Context cx, Scriptable self, Object[] args, Function fn) {
        if (!NeuroConfig.get().allowBreak) return result(cx, self, CONFIG_DISABLED);
        BlockPos target = position(args);
        if (target == null) return result(cx, self, INVALID_ARGUMENT);
        int minDur = -1;
        if (args.length > 3) {
            if (args[3] instanceof Number) {
                if (!integer(args[3]) || ((Number) args[3]).intValue() < 0) return result(cx, self, INVALID_ARGUMENT);
                minDur = ((Number) args[3]).intValue();
            } else if (cx.toBoolean(args[3])) minDur = 5;
        }
        return breakTarget(cx, self, () -> target, minDur);
    }

    private record BreakAttempt(PlayerSession session, BlockPos pos, MiningConfirmation confirmation, String reason) {
        static BreakAttempt rejected(String reason) {
            return new BreakAttempt(null, null, null, reason);
        }
    }

    static Scriptable breakScaffold(Context cx, Scriptable scope, BlockPos pos, Predicate<BlockPos> eligible) {
        return breakTarget(cx, scope, () -> eligible.test(pos) ? pos : null, 5);
    }

    private static Scriptable breakTarget(Context cx, Scriptable scope, Supplier<BlockPos> select, int minDur) {
        if (!NeuroConfig.get().allowBreak) return result(cx, scope, CONFIG_DISABLED);
        BreakAttempt attempt = ScriptEngine.submitToGameThread(() -> {
            if (!inWorld()) return BreakAttempt.rejected(NO_WORLD);
            BlockPos pos = select.get();
            if (pos == null) return BreakAttempt.rejected(OUT_OF_REACH);
            String ready = blockStatus(pos);
            if (!ready.isEmpty()) return BreakAttempt.rejected(ready);
            BlockState state = MC.level.getBlockState(pos);
            if (state.isAir() || state.getDestroySpeed(MC.level, pos) < 0 || MC.player.isSpectator()) {
                return BreakAttempt.rejected(BLOCKED);
            }
            BlockHitResult hit = hitOnBlock(pos);
            if (hit == null && state.getCollisionShape(MC.level, pos).isEmpty()) {
                Vec3 center = Vec3.atCenterOf(pos);
                BlockHitResult sight = trace(MC.player.getEyePosition(), center);
                if (sight.getType() == HitResult.Type.MISS && withinReach(center)) {
                    aimAt(MC.player, center);
                    hit = new BlockHitResult(center, sight.getDirection(), pos, false);
                }
            }
            if (hit == null) return BreakAttempt.rejected(withinReach(Vec3.atCenterOf(pos)) ? BLOCKED : OUT_OF_REACH);
            if (!withinReach(hit.getLocation())) return BreakAttempt.rejected(OUT_OF_REACH);
            if (minDur >= 0) InventoryApi.selectBestToolInternal(pos, minDur);
            aimAt(MC.player, hit.getLocation());
            MiningConfirmation confirmation = PlayerController.get().startBreaking(pos, hit.getDirection(), state);
            if (confirmation == null) return BreakAttempt.rejected(BLOCKED);
            return new BreakAttempt(PlayerSession.capture(), pos, confirmation, OK);
        });
        if (!attempt.reason.isEmpty()) return result(cx, scope, attempt.reason);
        try {
            for (int tick = 0; tick < 200; tick++) {
                ScriptEngine.waitTicks(1);
                String observed = ScriptEngine.submitToGameThread(() -> {
                    if (!attempt.session.current()) return NO_WORLD;
                    if (!chunkLoaded(attempt.pos)) return CHUNK_NOT_LOADED;
                    if (!NeuroConfig.get().allowBreak) return CONFIG_DISABLED;
                    MiningConfirmation.Status status = attempt.confirmation.status();
                    if (status != MiningConfirmation.Status.CONFIRMED && !MC.player.canReach(attempt.pos, 0)) return OUT_OF_REACH;
                    return switch (status) {
                        case CONFIRMED -> OK;
                        case REJECTED, INTERRUPTED -> BLOCKED;
                        case PENDING -> NOT_VERIFIED;
                    };
                });
                if (!NOT_VERIFIED.equals(observed)) return result(cx, scope, observed);
            }
            return result(cx, scope, TIMEOUT);
        } finally {
            ScriptEngine.runOnGameThread(() -> PlayerController.get().stopBreaking(attempt.confirmation));
        }
    }

    private static boolean pendingBlockUpdate(BlockPos pos) {
        return MC.level.getBlockStatePredictionHandler().serverVerifiedStates.containsKey(pos.asLong());
    }

    public static Scriptable placeBlock(Context cx, Scriptable self, Object[] args, Function fn) {
        return place(cx, self, null, optionalHotbarSlot(args, 0));
    }

    public static Scriptable placeBlockAt(Context cx, Scriptable self, Object[] args, Function fn) {
        if (!NeuroConfig.get().allowPlace) return result(cx, self, CONFIG_DISABLED);
        BlockPos target = position(args);
        if (target == null) return result(cx, self, INVALID_ARGUMENT);
        if (args.length <= 3 || args[3] == null || Undefined.isUndefined(args[3])) return place(cx, self, target, -1);
        if (args[3] instanceof CharSequence itemId) {
            Item item = registeredItem(itemId);
            if (item == null) return result(cx, self, UNKNOWN_ID, "detail", "Unknown item id: " + itemId);
            return finishPlacement(cx, self, ScriptEngine.submitToGameThread(() -> startPlacement(target, -1, item)));
        }
        int slot = optionalHotbarSlot(args, 3);
        if (slot == -2) return result(cx, self, INVALID_ARGUMENT, "detail", "Expected an item id or hotbar slot 0..8");
        return place(cx, self, target, slot);
    }

    private static Item registeredItem(CharSequence itemId) {
        ResourceLocation id = ResourceLocation.tryParse(BlockIds.normalize(itemId.toString()));
        return id == null ? null : BuiltInRegistries.ITEM.getOptional(id).orElse(null);
    }

    private record PlacementAttempt(PlayerSession session, BlockPos target, BlockState before, Block expected,
                                    BlockPos bedHead, String reason, String detail) {
        static PlacementAttempt rejected(String reason) {
            return rejected(reason, null);
        }

        static PlacementAttempt rejected(String reason, String detail) {
            return new PlacementAttempt(null, null, null, null, null, reason, detail);
        }
    }

    private static Scriptable place(Context cx, Scriptable scope, BlockPos target, int slot) {
        if (!NeuroConfig.get().allowPlace) return result(cx, scope, CONFIG_DISABLED);
        if (slot == -2) return result(cx, scope, INVALID_ARGUMENT);
        return finishPlacement(cx, scope, ScriptEngine.submitToGameThread(() -> startPlacement(target, slot, null)));
    }

    private static Scriptable finishPlacement(Context cx, Scriptable scope, PlacementAttempt attempt) {
        if (attempt.detail() != null) return result(cx, scope, attempt.reason(), "detail", attempt.detail());
        if (!attempt.reason.isEmpty()) return result(cx, scope, attempt.reason);

        ScriptEngine.waitTicks(2);
        // Read the confirmed server state. The local BlockItem prediction can be rolled back.
        for (int check = 0; check <= 10; check++) {
            String observed = ScriptEngine.submitToGameThread(() -> {
                if (!attempt.session.current()) return NO_WORLD;
                if (!chunkLoaded(attempt.target)) return CHUNK_NOT_LOADED;
                if (pendingBlockUpdate(attempt.target)) return null;
                if (attempt.bedHead() != null) {
                    if (!chunkLoaded(attempt.bedHead())) return CHUNK_NOT_LOADED;
                    if (pendingBlockUpdate(attempt.bedHead())) return null;
                    if (!MC.level.getBlockState(attempt.bedHead()).is(attempt.expected())) return NOT_VERIFIED;
                }
                BlockState actual = MC.level.getBlockState(attempt.target);
                boolean expectedBlock = actual.is(attempt.expected())
                        || (attempt.expected() == Blocks.TORCH && actual.is(Blocks.WALL_TORCH));
                return verified(expectedBlock && !actual.equals(attempt.before()));
            });
            if (observed != null) return result(cx, scope, observed);
            if (check < 10) ScriptEngine.waitTicks(1);
        }
        return result(cx, scope, NOT_VERIFIED);
    }

    private static int placementItemSlot(Inventory inventory, Item item) {
        if (inventory.getSelected().is(item)) return inventory.selected;
        for (int slot = 0; slot < 36; slot++) {
            if (inventory.getItem(slot).is(item)) return slot;
        }
        return -1;
    }

    private static PlacementAttempt startPlacement(BlockPos target, int slot, Item requested) {
        return startPlacement(target, slot, requested, null);
    }

    private static PlacementAttempt startPlacement(BlockPos target, int slot, Item requested, BlockHitResult support) {
        if (!inWorld()) return PlacementAttempt.rejected(NO_WORLD);
        if (target != null && !chunkLoaded(target)) return PlacementAttempt.rejected(CHUNK_NOT_LOADED);
        if (MC.player.isSpectator()) return PlacementAttempt.rejected(BLOCKED);
        Inventory inventory = MC.player.getInventory();
        if (requested != null) {
            if (!(requested instanceof BlockItem)) return PlacementAttempt.rejected(BLOCKED, "Item is not a placeable block");
            slot = placementItemSlot(inventory, requested);
            if (slot < 0) return PlacementAttempt.rejected(BLOCKED, "Item is absent from the inventory");
        }
        ItemStack selected = slot >= 0 ? inventory.getItem(slot) : MC.player.getMainHandItem();
        if (!(selected.getItem() instanceof BlockItem item)) return PlacementAttempt.rejected(BLOCKED);

        BlockHitResult hit;
        if (target == null) {
            if (!(MC.hitResult instanceof BlockHitResult aimed) || aimed.getType() != HitResult.Type.BLOCK) {
                return PlacementAttempt.rejected(OUT_OF_REACH);
            }
            hit = aimed;
        } else {
            if (!MC.level.getBlockState(target).canBeReplaced()) return PlacementAttempt.rejected(BLOCKED);
            if (!MC.player.canReach(target, 0)) return PlacementAttempt.rejected(OUT_OF_REACH);
            hit = support == null ? supportFace(target) : support;
            if (hit == null) return PlacementAttempt.rejected(BLOCKED);
        }
        if (!chunkLoaded(hit.getBlockPos())) return PlacementAttempt.rejected(CHUNK_NOT_LOADED);
        if (!withinReach(hit.getLocation())) return PlacementAttempt.rejected(OUT_OF_REACH);
        BlockPos adjacent = hit.getBlockPos().relative(hit.getDirection());
        BlockPlaceContext context = new BlockPlaceContext(MC.player, InteractionHand.MAIN_HAND, selected, hit);
        BlockPos actualTarget = context.getClickedPos();
        if (actualTarget.equals(adjacent) && !chunkLoaded(adjacent)) return PlacementAttempt.rejected(CHUNK_NOT_LOADED);
        if (target != null && !target.equals(actualTarget)) return PlacementAttempt.rejected(BLOCKED);
        if (!context.canPlace() || MC.level.isOutsideBuildHeight(actualTarget)
                || !MC.level.getWorldBorder().isWithinBounds(actualTarget)) {
            return PlacementAttempt.rejected(BLOCKED);
        }
        BlockPos bedHead = item.getBlock() instanceof BedBlock ? actualTarget.relative(context.getHorizontalDirection()) : null;
        if (bedHead != null && !chunkLoaded(bedHead)) return PlacementAttempt.rejected(CHUNK_NOT_LOADED);
        BlockState before = MC.level.getBlockState(actualTarget);
        if (slot >= 9) {
            var menu = MC.player.inventoryMenu;
            if (MC.player.containerMenu != menu || MC.screen != null || !menu.getCarried().isEmpty()) {
                return PlacementAttempt.rejected(BLOCKED, "Close the open screen and clear the cursor before moving the item");
            }
            ItemStack expected = selected.copy();
            int hotbar = inventory.getSuitableHotbarSlot();
            MC.gameMode.handleInventoryMouseClick(menu.containerId, slot, hotbar, ClickType.SWAP, MC.player);
            if (!ItemStack.matches(expected, inventory.getItem(hotbar))) return PlacementAttempt.rejected(NOT_VERIFIED);
            slot = hotbar;
        }
        if (slot >= 0) inventory.selected = slot;
        var use = MC.gameMode.useItemOn(MC.player, InteractionHand.MAIN_HAND, hit);
        if (use == InteractionResult.FAIL) return PlacementAttempt.rejected(BLOCKED);
        if (use.shouldSwing()) MC.player.swing(InteractionHand.MAIN_HAND);
        return new PlacementAttempt(PlayerSession.capture(), actualTarget, before, item.getBlock(), bedHead, OK, null);
    }

    public static Scriptable placeNear(Context cx, Scriptable self, Object[] args, Function fn) {
        if (!NeuroConfig.get().allowPlace) return result(cx, self, CONFIG_DISABLED);
        Item item = null;
        if (args.length > 0 && args[0] != null && !Undefined.isUndefined(args[0])) {
            if (!(args[0] instanceof CharSequence id) || id.toString().isBlank()) {
                return result(cx, self, INVALID_ARGUMENT, "detail", "Expected an item id");
            }
            item = registeredItem(id);
            if (item == null) return result(cx, self, UNKNOWN_ID, "detail", "Unknown item id: " + id);
        }
        int radius = 3;
        if (args.length > 1 && args[1] != null && !Undefined.isUndefined(args[1])) {
            if (!(args[1] instanceof Scriptable options)) return result(cx, self, INVALID_ARGUMENT, "detail", "Expected an options object");
            Object value = options.get(cx, "radius", options);
            if (value != Scriptable.NOT_FOUND && !Undefined.isUndefined(value)) {
                if (!integer(value) || ((Number) value).intValue() < 1 || ((Number) value).intValue() > 5) {
                    return result(cx, self, INVALID_ARGUMENT, "detail", "radius must be an integer from 1 to 5");
                }
                radius = ((Number) value).intValue();
            }
        }
        Item requested = item;
        int range = radius;
        PlacementAttempt attempt = ScriptEngine.submitToGameThread(() -> startNearPlacement(requested, range));
        Scriptable placed = finishPlacement(cx, self, attempt);
        if (attempt.target() != null) placed.put(cx, "pos", placed, vector(cx, self, Vec3.atLowerCornerOf(attempt.target())));
        return placed;
    }

    private static PlacementAttempt startNearPlacement(Item requested, int range) {
        if (!inWorld()) return PlacementAttempt.rejected(NO_WORLD);
        if (MC.screen != null || MC.player.isSpectator()) return PlacementAttempt.rejected(BLOCKED, "Close the screen before placing");
        Inventory inventory = MC.player.getInventory();
        int slot = requested == null ? inventory.selected : placementItemSlot(inventory, requested);
        if (slot < 0) return PlacementAttempt.rejected(BLOCKED, "Item is absent from the inventory");
        ItemStack selected = inventory.getItem(slot);
        if (!(selected.getItem() instanceof BlockItem block)) return PlacementAttempt.rejected(BLOCKED, "Item is not a placeable block");

        BlockPos center = MC.player.blockPosition();
        Direction facing = MC.player.getDirection();
        var candidates = BlockPos.betweenClosedStream(center.offset(-range, -1, -range), center.offset(range, 1, range))
                .filter(pos -> pos.distSqr(center) <= range * range)
                .map(BlockPos::immutable)
                .sorted(Comparator.comparingDouble(pos -> MC.player.distanceToSqr(Vec3.atBottomCenterOf(pos))))
                .toList();
        Vec3 eye = MC.player.getEyePosition();
        for (BlockPos candidate : candidates) {
            if (!MC.player.canReach(candidate, 0) || !placementCellFree(candidate)) continue;
            if (block.getBlock() instanceof BedBlock && !placementCellFree(candidate.relative(facing))) continue;
            BlockPos below = candidate.below();
            BlockHitResult hit = trace(eye, Vec3.atCenterOf(below).add(0, 0.49, 0));
            if (hit.getType() != HitResult.Type.BLOCK || !hit.getBlockPos().equals(below) || hit.getDirection() != Direction.UP
                    || !withinReach(hit.getLocation())) continue;
            return startPlacement(candidate, slot, requested, hit);
        }
        return PlacementAttempt.rejected(BLOCKED, "No reachable, supported placement position nearby");
    }

    private static boolean placementCellFree(BlockPos pos) {
        if (!chunkLoaded(pos) || MC.level.isOutsideBuildHeight(pos) || !MC.level.getWorldBorder().isWithinBounds(pos)) return false;
        AABB cell = new AABB(pos);
        if (MC.player.getBoundingBox().intersects(cell) || !MC.level.getBlockState(pos).canBeReplaced()
                || !MC.level.getEntities(MC.player, cell, entity -> entity.blocksBuilding).isEmpty()) return false;
        BlockPos below = pos.below();
        return MC.level.getBlockState(below).isFaceSturdy(MC.level, below, Direction.UP);
    }

    private static BlockHitResult supportFace(BlockPos target) {
        Vec3 eye = MC.player.getEyePosition();
        BlockHitResult best = null;
        double distance = Double.POSITIVE_INFINITY;
        for (Direction direction : Direction.values()) {
            BlockPos neighbor = target.relative(direction);
            if (!chunkLoaded(neighbor)) continue;
            BlockState state = MC.level.getBlockState(neighbor);
            if (state.isAir() || state.liquid() || state.canBeReplaced()) continue;
            Vec3 sample = Vec3.atCenterOf(neighbor).subtract(Vec3.atLowerCornerOf(direction.getNormal()).scale(0.48));
            BlockHitResult hit = trace(eye, sample);
            if (hit.getType() != HitResult.Type.BLOCK || !hit.getBlockPos().equals(neighbor)
                    || hit.getDirection() != direction.getOpposite()) continue;
            double d = eye.distanceToSqr(hit.getLocation());
            if (d < distance) {
                best = hit;
                distance = d;
            }
        }
        return best;
    }

    public static Scriptable jumpAndPlaceBelow(Context cx, Scriptable self, Object[] args, Function fn) {
        if (!NeuroConfig.get().allowPlace) return result(cx, self, CONFIG_DISABLED);
        int slot = optionalHotbarSlot(args, 0);
        if (slot == -2) return result(cx, self, INVALID_ARGUMENT);
        Movement start = ScriptEngine.submitToGameThread(() -> inWorld()
                ? new Movement(PlayerSession.capture(), MC.player.position(), new Vec3(0, 1, 0)) : null);
        if (start == null) return result(cx, self, NO_WORLD);
        Scriptable jump = jumpFor(cx, self, 2, false);
        if (!Boolean.TRUE.equals(jump.get(cx, "ok", jump))) return jump;
        for (int tick = 0; tick < 7; tick++) {
            String status = ScriptEngine.submitToGameThread(() -> !start.session.current() ? NO_WORLD
                    : verified(MC.player.getY() >= start.start.y + 1.02));
            if (NO_WORLD.equals(status)) return result(cx, self, NO_WORLD);
            if (status.isEmpty()) return place(cx, self, BlockPos.containing(start.start), slot);
            ScriptEngine.waitTicks(1);
        }
        return result(cx, self, NOT_VERIFIED);
    }

    public static Scriptable swapHands(Context cx, Scriptable self, Object[] args, Function fn) {
        HandSwap before = ScriptEngine.submitToGameThread(() -> {
            PlayerSession session = PlayerSession.capture();
            if (session == null || MC.getConnection() == null) return null;
            ItemStack main = MC.player.getMainHandItem().copy();
            ItemStack off = MC.player.getOffhandItem().copy();
            if (!ItemStack.matches(main, off)) {
                MC.getConnection().send(new ServerboundPlayerActionPacket(
                        ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND, BlockPos.ZERO, Direction.DOWN));
            }
            return new HandSwap(session, main, off);
        });
        if (before == null) return result(cx, self, NO_WORLD);
        if (ItemStack.matches(before.main, before.off)) return result(cx, self, BLOCKED);
        ScriptEngine.waitTicks(2);
        return result(cx, self, ScriptEngine.submitToGameThread(() -> !before.session.current() ? NO_WORLD
                : verified(ItemStack.matches(MC.player.getMainHandItem(), before.off)
                && ItemStack.matches(MC.player.getOffhandItem(), before.main))));
    }

    private record HandSwap(PlayerSession session, ItemStack main, ItemStack off) {}

    public static Scriptable drop(Context cx, Scriptable self, Object[] args, Function fn) {
        return dropSelected(cx, self, args.length > 0 && cx.toBoolean(args[0]));
    }

    public static Scriptable dropSelectedStack(Context cx, Scriptable self, Object[] args, Function fn) {
        return dropSelected(cx, self, true);
    }

    private static Scriptable dropSelected(Context cx, Scriptable scope, boolean entireStack) {
        return ScriptEngine.submitToGameThread(() -> {
            if (!inWorld()) return result(cx, scope, NO_WORLD);
            int count = MC.player.getMainHandItem().getCount();
            if (count == 0 || !MC.player.drop(entireStack)) return result(cx, scope, BLOCKED);
            int dropped = count - MC.player.getMainHandItem().getCount();
            return result(cx, scope, verified(dropped == (entireStack ? count : 1)), "dropped", dropped);
        });
    }

    public static Scriptable pickBlock(Context cx, Scriptable self, Object[] args, Function fn) {
        PickAttempt attempt = ScriptEngine.submitToGameThread(() -> {
            if (!inWorld()) return PickAttempt.rejected(NO_WORLD);
            if (!(MC.hitResult instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK) {
                return PickAttempt.rejected(OUT_OF_REACH);
            }
            BlockPos pos = hit.getBlockPos();
            String ready = blockStatus(pos);
            if (!ready.isEmpty()) return PickAttempt.rejected(ready);
            ItemStack expected = MC.level.getBlockState(pos).getCloneItemStack(hit, MC.level, pos, MC.player);
            if (expected.isEmpty()) return PickAttempt.rejected(BLOCKED);
            MC.pickBlock();
            return new PickAttempt(PlayerSession.capture(), expected, OK);
        });
        if (!attempt.reason.isEmpty()) return result(cx, self, attempt.reason);
        ScriptEngine.waitTicks(2);
        return result(cx, self, ScriptEngine.submitToGameThread(() -> !attempt.session.current() ? NO_WORLD
                : verified(ItemStack.isSameItemSameTags(MC.player.getMainHandItem(), attempt.expected))));
    }

    private record PickAttempt(PlayerSession session, ItemStack expected, String reason) {
        static PickAttempt rejected(String reason) {
            return new PickAttempt(null, null, reason);
        }
    }
}
