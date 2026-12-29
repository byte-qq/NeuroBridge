package com.neurobridge.api;

import com.google.gson.JsonObject;

import com.neurobridge.combat.CombatGuard;

import com.neurobridge.config.NeuroConfig;
import com.neurobridge.control.MiningConfirmation;
import com.neurobridge.control.PlayerController;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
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
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.util.Mth;
import com.neurobridge.script.ScriptUndefined;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.vehicle.Boat;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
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

import java.util.Comparator;
import java.util.Locale;
import java.util.List;
import java.util.HashSet;
import java.util.function.Function;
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

    private static JsonObject vector(Vec3 point) {
        JsonObject value = new JsonObject();
        value.addProperty("x", point.x);
        value.addProperty("y", point.y);
        value.addProperty("z", point.z);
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

    public static JsonObject forward(Object[] args) {
        return move(args, 10, PlayerController.get()::setForward, 0);
    }

    public static JsonObject back(Object[] args) {
        return move(args, 10, PlayerController.get()::setBackward, 180);
    }

    public static JsonObject left(Object[] args) {
        return move(args, 10, PlayerController.get()::setLeft, -90);
    }

    public static JsonObject right(Object[] args) {
        return move(args, 10, PlayerController.get()::setRight, 90);
    }

    public static JsonObject strafe(Object[] args) {
        if (args.length > 0 && !integer(args[0])) return ActionResult.jsonResult(INVALID_ARGUMENT);
        int ticks = args.length == 0 ? 5 : ((Number) args[0]).intValue();
        if (ticks == Integer.MIN_VALUE) return ActionResult.jsonResult(INVALID_ARGUMENT);
        return ticks < 0 ? left(new Object[]{-ticks}) : right(new Object[]{ticks});
    }

    private record Movement(PlayerSession session, Vec3 start, Vec3 direction) {}

    private record Drive(PlayerSession session, Boat boat, Vec3 start, float yaw) {}

    private static JsonObject move(Object[] args, int defaultTicks,
                                   Consumer<Boolean> setMovement, float yawOffset) {
        if (args.length > 0 && !integer(args[0])) return ActionResult.jsonResult(INVALID_ARGUMENT);
        int ticks = args.length == 0 ? defaultTicks : ((Number) args[0]).intValue();
        if (ticks <= 0) return ActionResult.jsonResult(INVALID_ARGUMENT);
        // Explicit one-shot opt-in, e.g. mc.player.forward(120, "portal:minecraft:the_nether").
        if (args.length > 1 && args[1] instanceof String mode && mode.startsWith("portal:")) {
            ResourceLocation destination = ResourceLocation.tryParse(mode.substring("portal:".length()));
            if (destination == null) return jsonResult(INVALID_ARGUMENT);
            return crossPortal(ticks, destination, setMovement);
        }
        Drive movement = ScriptEngine.submitToGameThread(() -> {
            PlayerSession session = PlayerSession.capture();
            if (session == null) return null;
            Boat boat = session.player.getVehicle() instanceof Boat b ? b : null;
            Entity body = boat == null ? session.player : boat;
            setMovement.accept(true);
            return new Drive(session, boat, body.position(), body.getYRot());
        });
        if (movement == null) return ActionResult.jsonResult(NO_WORLD);
        try {
            ScriptEngine.waitTicks(ticks);
            return ActionResult.jsonResult(ScriptEngine.submitToGameThread(() -> {
                if (!movement.session.current()) return NO_WORLD;
                Boat boat = movement.boat;
                if (boat != null && (MC.player.getVehicle() != boat || boat.getControllingPassenger() != MC.player))
                    return verified(false);
                // Boat.controlBoat accumulates yaw. Wrapping a long turn would reverse its sign.
                if (boat != null && Math.abs(yawOffset) == 90)
                    return verified((boat.getYRot() - movement.yaw) * Math.signum(yawOffset) > 0.01);
                Entity body = boat == null ? MC.player : boat;
                Vec3 direction = Vec3.directionFromRotation(0, movement.yaw + yawOffset);
                return verified(body.position().subtract(movement.start).dot(direction) > 0.001);
            }));
        } finally {
            ScriptEngine.runOnGameThread(() -> setMovement.accept(false));
        }
    }

    private static JsonObject crossPortal(int ticks, ResourceLocation destination, Consumer<Boolean> move) {
        PlayerSession origin = ScriptEngine.submitToGameThread(() -> {
            PlayerSession session = PlayerSession.capture();
            if (session == null || !ScriptEngine.armPortal(destination.toString(), ticks)) return null;
            move.accept(true);
            return session;
        });
        if (origin == null) return jsonResult(BLOCKED);
        try {
            for (int i = 0; i < ticks; i++) {
                ScriptEngine.waitTicks(1);
                boolean arrived = ScriptEngine.submitToGameThread(() -> {
                    if (!origin.current()) return MC.level != null && MC.level.dimension().location().equals(destination);
                    if (MC.level.getBlockStates(MC.player.getBoundingBox())
                            .anyMatch(state -> state.is(net.minecraft.tags.BlockTags.PORTALS))) move.accept(false);
                    return false;
                });
                if (arrived) return jsonResult(OK);
            }
            return jsonResult(ActionResult.TIMEOUT);
        } finally {
            ScriptEngine.submitToGameThread(() -> {
                ScriptEngine.disarmPortal();
                if (origin.current()) move.accept(false);
            });
        }
    }

    public static JsonObject stopMovement() {
        PlayerController controller = PlayerController.get();
        return ActionResult.jsonResult(performPlayerChange(player -> controller.stopAll(),
                player -> !controller.hasActiveMovement() && !player.isSprinting() && !player.isShiftKeyDown()));
    }

    public static JsonObject jumpHold(Object[] args) {
        if (args.length > 0 && !integer(args[0])) return ActionResult.jsonResult(INVALID_ARGUMENT);
        int ticks = args.length == 0 ? 10 : ((Number) args[0]).intValue();
        return ticks <= 0 ? ActionResult.jsonResult(INVALID_ARGUMENT) : jumpFor(ticks, true);
    }

    public static JsonObject jumpFor(int ticks, boolean hold) {
        PlayerController controller = PlayerController.get();
        Movement movement = ScriptEngine.submitToGameThread(() -> {
            PlayerSession session = PlayerSession.capture();
            if (session == null) return null;
            if (hold) controller.setJumpHold(true);
            else controller.setJumpOnce();
            return new Movement(session, MC.player.position(), new Vec3(0, 1, 0));
        });
        if (movement == null) return ActionResult.jsonResult(NO_WORLD);
        boolean rose = false;
        try {
            for (int i = 0; i < ticks; i++) {
                ScriptEngine.waitTicks(1);
                String observed = ScriptEngine.submitToGameThread(() -> !movement.session.current() ? NO_WORLD
                        : verified(MC.player.getY() > movement.start.y + 0.01));
                if (NO_WORLD.equals(observed)) return ActionResult.jsonResult(NO_WORLD);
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
        return ActionResult.jsonResult(sameWorld ? verified(rose) : NO_WORLD);
    }

    public static JsonObject sneak(boolean on) {
        return ActionResult.jsonResult(performPlayerChange(player -> {
            PlayerController.get().setSneak(on);
            player.setShiftKeyDown(on);
        }, player -> player.isShiftKeyDown() == on));
    }

    public static JsonObject sprint(boolean on) {
        String status = performPlayerChange(player -> {
            PlayerController.get().setSprinting(on);
            if (!on) player.setSprinting(false);
        }, player -> player.isSprinting() == on);
        var result = ActionResult.jsonResult(status);
        result.addProperty("armed", on && !NO_WORLD.equals(status));
        return result;
    }

    // ==================== Rotation ====================

    public static JsonObject lookAt(Object[] args) {
        if (args.length < 3 || !finiteNumber(args[0]) || !finiteNumber(args[1]) || !finiteNumber(args[2])) {
            return ActionResult.jsonResult(INVALID_ARGUMENT);
        }
        Vec3 target = new Vec3(((Number) args[0]).doubleValue(), ((Number) args[1]).doubleValue(), ((Number) args[2]).doubleValue());
        return ActionResult.jsonResult(ScriptEngine.submitToGameThread(() -> {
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

    public static JsonObject lookAtBlock(Object[] args) {
        BlockPos pos = position(args);
        if (pos == null) return ActionResult.jsonResult(INVALID_ARGUMENT);
        return ActionResult.jsonResult(ScriptEngine.submitToGameThread(() -> {
            String ready = blockStatus(pos);
            return ready.isEmpty() ? verified(aimAt(MC.player, Vec3.atCenterOf(pos))) : ready;
        }));
    }

    public static JsonObject setYaw(Object[] args) {
        if (args.length == 0 || !finiteNumber(args[0])) return ActionResult.jsonResult(INVALID_ARGUMENT);
        float yaw = (float) (((Number) args[0]).doubleValue() % 360.0);
        return ActionResult.jsonResult(performPlayerChange(player -> {
            player.setYRot(yaw);
            player.yHeadRot = yaw;
            PlayerController.get().setYaw(yaw);
        }, player -> player.getYRot() == yaw));
    }

    public static JsonObject setPitch(Object[] args) {
        if (args.length == 0 || !finiteNumber(args[0])) return ActionResult.jsonResult(INVALID_ARGUMENT);
        float pitch = Math.max(-90, Math.min(90, ((Number) args[0]).floatValue()));
        return ActionResult.jsonResult(changePitch(pitch));
    }

    public static JsonObject lookForward() {
        return ActionResult.jsonResult(changePitch(0));
    }

    private static String changePitch(float pitch) {
        return performPlayerChange(player -> {
            player.setXRot(pitch);
            PlayerController.get().setPitch(pitch);
        }, player -> player.getXRot() == pitch);
    }


    // ==================== Position & Stats ====================

    public static JsonObject landing(Object[] args) {
        if (args.length != 7 || !(args[5] instanceof Boolean swim) || !(args[6] instanceof Boolean search))
            throw new IllegalArgumentException("Expected x,y,z,radius,maxDy,allowWater,search");
        int[] v = new int[5];
        for (int i=0;i<5;i++) {
            if (!ActionResult.integer(args[i]) || Math.abs(((Number)args[i]).doubleValue()) > 30000000)
                throw new IllegalArgumentException("Expected bounded integers");
            v[i] = ((Number)args[i]).intValue();
        }
        if (v[3]<0 || v[3]>8 || v[4]<0 || v[4]>8) throw new IllegalArgumentException("Expected radius and maxDy 0..8");
        return ScriptEngine.submitToGameThread(() -> {
            LocalPlayer player = requirePlayer();
            JsonObject out = Landing.inspect(player, new BlockPos(v[0],v[1],v[2]), v[3], v[4], swim, search);
            HandSafety.addSignal(out, player, true);
            return out;
        });
    }

    public static JsonObject pilotBoat(Object[] args) {
        if (args.length!=7 || position(args)==null || !integer(args[3]) || !(args[4] instanceof Boolean land)
                || !(args[5] instanceof Boolean launch) || !integer(args[6])) return ActionResult.jsonResult(INVALID_ARGUMENT);
        var goal=position(args);
        int radius=((Number)args[3]).intValue(), seconds=((Number)args[6]).intValue();
        if (radius<1 || radius>12 || seconds<1 || seconds>280 || Math.abs((long)goal.getX())>30000000
                || Math.abs((long)goal.getZ())>30000000 || goal.getY() < -2048 || goal.getY()>2048)
            return ActionResult.jsonResult(INVALID_ARGUMENT);
        return BoatPilot.run(goal.getX(),goal.getY(),goal.getZ(),radius,land,launch,seconds);
    }

    public static JsonObject vehicle() {
        return ScriptEngine.submitToGameThread(() -> {
            LocalPlayer player = requirePlayer();
            Entity vehicle = player.getVehicle();
            var value = new com.google.gson.JsonObject();
            value.addProperty("mounted", vehicle != null);
            if (vehicle != null) {
                value.addProperty("id", vehicle.getId());
                value.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(vehicle.getType()).toString());
                value.addProperty("boat", vehicle instanceof Boat);
                value.addProperty("driver", vehicle.getControllingPassenger() == player);
                value.addProperty("yaw", Mth.wrapDegrees(vehicle.getYRot()));
                value.addProperty("speed", vehicle.getDeltaMovement().horizontalDistance());
                value.addProperty("inWater", vehicle.isInWater());
            }
            return value;
        });
    }

    // ==================== Reach & Fixed Visibility ====================

    public static boolean canReach(Object[] args) {
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        return ScriptEngine.submitToGameThread(() -> {
            requireChunk(new BlockPos(x, y, z));
            double reach = requirePlayer().getBlockReach() + 0.5;
            return requirePlayer().getEyePosition().distanceTo(new Vec3(x + 0.5, y + 0.5, z + 0.5)) <= reach;
        });
    }

    /** Samples the block outline so partial blocks such as slabs can be seen. */
    public static boolean canSeeBlock(Object[] args) {
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        final BlockPos pos = new BlockPos(x, y, z);
        return ScriptEngine.submitToGameThread(() -> {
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

    /** Game thread only. Reuse the same reach and occlusion test as canInteract. */
    public static boolean canReachBlock(BlockPos pos) {
        return OK.equals(blockAccess(pos).reason());
    }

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

    public static JsonObject canInteract(Object[] args) {
        BlockPos pos = position(args);
        if (pos == null) return jsonResult(INVALID_ARGUMENT);
        return ScriptEngine.submitToGameThread(() -> {
            BlockAccess access = blockAccess(pos);
            JsonObject out = access.obstruction() == null
                    ? jsonResult(access.reason())
                    : jsonResult(access.reason(), "blockedBy", serializeObstruction(access.obstruction()));
            if (inWorld()) HandSafety.addSignal(out, MC.player, false);
            return out;
        });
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

    private static JsonObject serializeObstruction(Obstruction obstruction) {
        JsonObject block = new JsonObject();
        block.addProperty("id", obstruction.id());
        block.add("pos", vector(Vec3.atLowerCornerOf(obstruction.pos())));
        return block;
    }


    public static JsonObject chat(Object[] args) {
        return sendMessage(args, false);
    }

    public static JsonObject sendChat(Object[] args) {
        return chat(args);
    }

    public static JsonObject command(Object[] args) {
        return sendMessage(args, true);
    }

    private static JsonObject sendMessage(Object[] args, boolean command) {
        if (args.length == 0 || !(args[0] instanceof CharSequence)) return jsonResult(INVALID_ARGUMENT);
        String text = args[0].toString();
        boolean sendCommand = command || text.startsWith("/");
        String message = text.startsWith("/") ? text.substring(1) : text;
        if (message.isBlank() || message.length() > 256 || message.indexOf('\n') >= 0 || message.indexOf('\r') >= 0) {
            return jsonResult(INVALID_ARGUMENT);
        }
        String status = ScriptEngine.submitToGameThread(() -> {
            if (!inWorld() || MC.getConnection() == null) return NO_WORLD;
            if (sendCommand) MC.getConnection().sendCommand(message);
            else MC.getConnection().sendChat(message);
            return NOT_VERIFIED;
        });
        return jsonResult(status, "sent", NOT_VERIFIED.equals(status));
    }

    // ==================== Interaction ====================

    private static boolean withinReach(Vec3 point) {
        return MC.player.getEyePosition().distanceToSqr(point) <= Mth.square(MC.gameMode.getPickRange());
    }

    private static boolean withinReach(Entity entity) {
        return MC.player.canReach(entity, 0);
    }

    public static JsonObject attack(Object[] args) {
        // Tell the combat guard the agent is fighting, so it does not swing at the same mob.
        CombatGuard.get().noteManualCombat();
        if (args.length > 0 && !integer(args[0])) return jsonResult(INVALID_ARGUMENT);
        return attackTarget(() -> {
            if (args.length > 0) return MC.level.getEntity(((Number) args[0]).intValue());
            return MC.hitResult instanceof EntityHitResult hit ? hit.getEntity() : null;
        }, args.length > 0 ? UNKNOWN_ID : BLOCKED, false);
    }

    public static JsonObject attackEntity(Object[] args) {
        if (args.length == 0) return jsonResult(INVALID_ARGUMENT);
        return attack(args);
    }

    private record AttackAttempt(PlayerSession session, Entity target, float health, int hurtTime, String reason) {
        static AttackAttempt rejected(String reason) {
            return new AttackAttempt(null, null, 0, 0, reason);
        }
    }

    private static JsonObject attackTarget(Supplier<Entity> select, String missing, boolean aim) {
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
        if (!attempt.reason.isEmpty()) return jsonResult(attempt.reason);
        ScriptEngine.waitTicks(2);
        String observed = ScriptEngine.submitToGameThread(() -> {
            if (!attempt.session.current()) return NO_WORLD;
            Entity entity = attempt.target;
            return verified(entity.getRemovalReason() == Entity.RemovalReason.KILLED || entity instanceof LivingEntity living
                    && (living.getHealth() < attempt.health || living.hurtTime > attempt.hurtTime));
        });
        return jsonResult(observed, "target", attempt.target.getName().getString(), "entityId", attempt.target.getId());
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

    public static JsonObject interactEntity(Object[] args) {
        if (args.length == 0 || !integer(args[0])) return jsonResult(INVALID_ARGUMENT);
        int entityId = ((Number) args[0]).intValue();
        return finishInteraction(ScriptEngine.submitToGameThread(() -> {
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

    public static JsonObject interactBlock(Object[] args) {
        return interactBlock(args, null, null, 0, false);
    }

    public static JsonObject interactBlock(Object[] args, ClientLevel level, LocalPlayer player,
                                           long inputEpoch, boolean table) {
        return interactBlock(args, level, player, inputEpoch, table, () -> null);
    }

    public static JsonObject interactBlock(Object[] args, ClientLevel level, LocalPlayer player,
                                           long inputEpoch, boolean table, Supplier<String> interrupt) {
        BlockPos pos = position(args);
        Boolean denyBucket = player == null ? HandSafety.parseDenyBucket(args) : Boolean.FALSE;
        if (pos == null || denyBucket == null) return jsonResult(INVALID_ARGUMENT);
        Supplier<String> guard = () -> {
            String problem = com.neurobridge.mcp.FlowGuard.sessionProblem(level, player, inputEpoch);
            return problem != null ? problem : interrupt.get();
        };
        InteractionAttempt attempt = ScriptEngine.submitToGameThread(() -> {
            if (player != null) {
                String problem = guard.get();
                if (problem != null) return InteractionAttempt.rejected(problem);
                if (MC.screen != null || player.containerMenu != player.inventoryMenu
                        || !player.inventoryMenu.getCarried().isEmpty() || player.isShiftKeyDown()
                        || HandSafety.isHazardBucket(player.getMainHandItem()))
                    return InteractionAttempt.rejected(BLOCKED);
            } else if (denyBucket) {
                if (!inWorld()) return InteractionAttempt.rejected(NO_WORLD);
                String handProblem = HandSafety.checkStationHand(HandSafety.classify(MC.player.getMainHandItem()), true);
                if (handProblem != null) return InteractionAttempt.rejected(handProblem);
            }
            if (inWorld() && HandSafety.isFluidBucket(MC.player.getMainHandItem())) return useBucketAt(pos);
            BlockAccess access = blockAccess(pos);
            if (!access.reason().isEmpty()) {
                return new InteractionAttempt(null, null, null, access.reason(), access.obstruction());
            }
            BlockHitResult hit = access.hit();
            BlockPos next = pos.relative(hit.getDirection());
            if (!chunkLoaded(next)) return InteractionAttempt.rejected(CHUNK_NOT_LOADED);
            InteractionState before = InteractionState.capture(pos, next);
            if (player != null && !ScriptEngine.expectMenu(pos, table))
                return InteractionAttempt.rejected("menu_busy");
            var interaction = MC.gameMode.useItemOn(MC.player, InteractionHand.MAIN_HAND, hit);
            if (interaction == InteractionResult.FAIL) {
                if (player != null) ScriptEngine.closeOwnedMenu(null);
                return InteractionAttempt.rejected(BLOCKED);
            }
            if (interaction.shouldSwing()) MC.player.swing(InteractionHand.MAIN_HAND);
            return new InteractionAttempt(before, hit, next, OK);
        });
        if (player == null) return finishInteraction(attempt);
        // Generic interaction verification samples after two ticks, too early for a delayed menu.
        if (!attempt.reason().isEmpty()) return jsonResult(attempt.reason());
        String result = ScriptEngine.awaitMenu(guard);
        if (!result.isEmpty()) ScriptEngine.closeOwnedMenu(null);
        return jsonResult(result);
    }

    /** Target is the destination cell. Reject side hits before sending a use packet. */
    public static JsonObject pourWaterAt(Object[] args) {
        BlockPos target = position(args);
        if (target == null) return jsonResult(INVALID_ARGUMENT);
        return finishInteraction(ScriptEngine.submitToGameThread(() -> {
            if (!inWorld()) return InteractionAttempt.rejected(NO_WORLD);
            if (!chunkLoaded(target) || !chunkLoaded(target.below())) return InteractionAttempt.rejected(CHUNK_NOT_LOADED);
            if (!MC.player.getMainHandItem().is(Items.WATER_BUCKET) || !MC.level.isEmptyBlock(target)
                    || MC.player.getBoundingBox().intersects(new net.minecraft.world.phys.AABB(target)))
                return InteractionAttempt.rejected(BLOCKED);
            Vec3 aim = Vec3.atBottomCenterOf(target).add(0,-0.01,0);
            if (!withinReach(aim)) return InteractionAttempt.rejected(OUT_OF_REACH);
            aimAt(MC.player,aim);
            Vec3 eye = MC.player.getEyePosition();
            Vec3 end = eye.add(MC.player.getViewVector(1.0f).scale(MC.gameMode.getPickRange()));
            var hit = MC.level.clip(new ClipContext(eye,end,ClipContext.Block.OUTLINE,ClipContext.Fluid.NONE,MC.player));
            if (hit.getType() != HitResult.Type.BLOCK || !hit.getBlockPos().equals(target.below())
                    || hit.getDirection() != net.minecraft.core.Direction.UP) return InteractionAttempt.rejected("bucket_aim");
            return useBucketHit(hit);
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
    private static JsonObject finishInteraction(InteractionAttempt attempt) {
        if ("bucket_aim".equals(attempt.reason)) return jsonResult(BLOCKED, "detail", "Aim at a fluid source or a block");
        if (attempt.obstruction() != null) {
            JsonObject detail = new JsonObject();
            detail.add("obstructedBy", serializeObstruction(attempt.obstruction()));
            return jsonResult(attempt.reason(), "detail", detail);
        }
        if (!attempt.reason.isEmpty()) return jsonResult(attempt.reason);
        ScriptEngine.waitTicks(2);
        BlockPos pos = attempt.hit == null ? null : attempt.hit.getBlockPos();
        String observed = NOT_VERIFIED;
        for (int check = 0; check <= 10; check++) {
            String status = ScriptEngine.submitToGameThread(() -> {
                if (!attempt.before.session.current()) return NO_WORLD;
                BlockRead read = BlockRead.interaction(pos, attempt.next,
                        PlayerApi::chunkLoaded, PlayerApi::pendingBlockUpdate);
                if (read == BlockRead.UNLOADED) return CHUNK_NOT_LOADED;
                if (read == BlockRead.WAIT) return null;
                return verified(attempt.before.changed(pos, attempt.next));
            });
            if (status != null) {
                observed = status;
                break;
            }
            if (check < 10) ScriptEngine.waitTicks(1);
        }
        if (attempt.hit == null) return jsonResult(observed);
        BlockState blockAfter = ScriptEngine.submitToGameThread(() ->
                attempt.before.session.current() && pos != null && chunkLoaded(pos) ? MC.level.getBlockState(pos) : null);
        if (blockAfter != null && observed.isEmpty()) {
            String blockId = BuiltInRegistries.BLOCK.getKey(blockAfter.getBlock()).toString();
            if (blockAfter.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.OPEN)) {
                return jsonResult(observed, "face", attempt.hit.getDirection().getName(),
                        "hit", vector(attempt.hit.getLocation()),
                        "block", blockId,
                        "open", blockAfter.getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.OPEN));
            }
            return jsonResult(observed, "face", attempt.hit.getDirection().getName(),
                    "hit", vector(attempt.hit.getLocation()),
                    "block", blockId);
        }
        return jsonResult(observed, "face", attempt.hit.getDirection().getName(),
                "hit", vector(attempt.hit.getLocation()));
    }

    public static JsonObject use(Object[] args) {
        return useItem(args);
    }

    private static int optionalHotbarSlot(Object[] args, int index) {
        if (args.length <= index) return -1;
        if (!integer(args[index])) return -2;
        int slot = ((Number) args[index]).intValue();
        return slot >= -1 && slot <= 8 ? slot : -2;
    }

    public static JsonObject useItem(Object[] args) {
        int slot = optionalHotbarSlot(args, 0);
        if (slot == -2) return jsonResult(INVALID_ARGUMENT);
        boolean sneak = args.length > 1 && (boolean) args[1];
        try {
            return finishInteraction(ScriptEngine.submitToGameThread(() -> {
                if (!inWorld()) return InteractionAttempt.rejected(NO_WORLD);
                if (slot >= 0) MC.player.getInventory().selected = slot;
                if (sneak) {
                    PlayerController.get().setSneak(true);
                    MC.player.setShiftKeyDown(true);
                }
                if (HandSafety.isFluidBucket(MC.player.getMainHandItem())) {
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

    public static JsonObject startUse(Object[] args) {
        return holdUse(true);
    }

    public static JsonObject stopUse(Object[] args) {
        return holdUse(false);
    }

    private static JsonObject holdUse(boolean start) {
        PlayerSession session = ScriptEngine.submitToGameThread(() -> {
            PlayerSession current = PlayerSession.capture();
            if (current == null) return null;
            if (start) PlayerController.get().startUseItem();
            else PlayerController.get().stopUseItem();
            return current;
        });
        if (session == null) return jsonResult(NO_WORLD);
        ScriptEngine.waitTicks(2);
        return jsonResult(ScriptEngine.submitToGameThread(() -> !session.current() ? NO_WORLD
                : verified(MC.player.isUsingItem() == start)));
    }


    private record Meal(PlayerSession session, String reason, int slot, int previousSlot, ItemStack food,
                        int hunger, float hp) {
        static Meal rejected(String reason) {
            return new Meal(null, reason, -1, -1, ItemStack.EMPTY, 0, 0);
        }
    }

    public static JsonObject eat(Object[] args) {
        return eatSmart(args);
    }

    public static JsonObject eatSmart(Object[] args) {
        Integer slot = null;
        String query = null;
        if (args.length > 0 && args[0] != null && args[0] != ScriptUndefined.VALUE) {
            if (args[0] instanceof Number && integer(args[0])) {
                slot = ((Number) args[0]).intValue();
                if (slot < 0 || slot > 35) return jsonResult(INVALID_ARGUMENT);
            } else if (args[0] instanceof CharSequence) {
                query = args[0].toString().trim().toLowerCase(Locale.ROOT);
                if (query.isEmpty()) return jsonResult(INVALID_ARGUMENT);
            } else return jsonResult(INVALID_ARGUMENT);
        }
        boolean pull = args.length <= 1 || (boolean) args[1];
        Integer requestedSlot = slot;
        String itemQuery = query;
        Meal meal = ScriptEngine.submitToGameThread(() -> prepareMeal(requestedSlot, itemQuery, pull));
        if (!meal.reason.isEmpty()) return jsonResult(meal.reason);
        try {
            for (int i = 0; i < 60; i++) {
                ScriptEngine.waitTicks(1);
                JsonObject observed = ScriptEngine.submitToGameThread(() -> {
                    if (!meal.session.current()) return jsonResult(NO_WORLD);
                    int hunger = MC.player.getFoodData().getFoodLevel();
                    ItemStack remaining = MC.player.getInventory().getItem(meal.slot);
                    if (hunger <= meal.hunger && (ItemStack.matches(meal.food, remaining) || MC.player.isUsingItem())) return null;
                    return jsonResult(OK, "item", BuiltInRegistries.ITEM.getKey(meal.food.getItem()).toString(),
                            "slot", meal.slot, "hungerBefore", meal.hunger, "hungerAfter", hunger,
                            "hpBefore", meal.hp, "hpAfter", MC.player.getHealth());
                });
                if (observed != null) return observed;
            }
            return jsonResult(TIMEOUT);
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

    private static JsonObject serializeSleep(SleepOutcome outcome) {
        JsonObject res = jsonResult(outcome.reason, "slept", outcome.slept, "isDayAfter", outcome.day);
        if (outcome.bedPos != null) {
            BlockPos bed = outcome.bedPos;
            res.add("bedPos", vector(new Vec3(bed.getX(), bed.getY(), bed.getZ())));
        }
        return res;
    }

    public static JsonObject wakeUp(Object[] args) {
        PlayerSession session = ScriptEngine.submitToGameThread(() -> {
            PlayerSession current = PlayerSession.capture();
            if (current == null) return null;
            if (MC.player.isSleeping()) MC.player.stopSleeping();
            if (MC.screen instanceof InBedChatScreen) MC.setScreen(null);
            return current;
        });
        if (session == null) return jsonResult(NO_WORLD);
        ScriptEngine.waitTicks(2);
        return jsonResult(ScriptEngine.submitToGameThread(() ->
                !session.current() ? NO_WORLD : verified(!MC.player.isSleeping() && !(MC.screen instanceof InBedChatScreen))));
    }

    public static JsonObject sleepAt(Object[] args) {
        BlockPos pos = position(args);
        if (pos == null) return jsonResult(INVALID_ARGUMENT);
        PlayerSession session = ScriptEngine.submitToGameThread(PlayerSession::capture);
        return session == null ? jsonResult(NO_WORLD) : serializeSleep(sleepAtInternal(session, pos));
    }

    public static JsonObject sleepNearestBed(Object[] args) {
        if (args.length > 0 && (!integer(args[0]) || ((Number) args[0]).intValue() < 1)) {
            return jsonResult(INVALID_ARGUMENT);
        }
        int radius = args.length > 0 ? ((Number) args[0]).intValue() : 32;
        boolean walk = args.length <= 1 || (boolean) args[1];
        PlayerSession session = ScriptEngine.submitToGameThread(PlayerSession::capture);
        if (session == null) return jsonResult(NO_WORLD);
        var beds = ScriptEngine.submitToGameThread(() -> session.current()
                ? WorldApi.findMatchingBlocks(st -> st.getBlock() instanceof BedBlock, radius, 1) : null);
        if (beds == null) return jsonResult(NO_WORLD);
        if (beds.blocks().isEmpty()) {
            return jsonResult(beds.unloadedChunks() > 0 ? CHUNK_NOT_LOADED : BLOCKED);
        }

        BlockPos bed = beds.blocks().get(0);
        if (walk && BaritoneBridge.isAnyAvailable()) {
            String status = ScriptEngine.submitToGameThread(() -> !session.current() ? NO_WORLD
                    : withinReach(Vec3.atCenterOf(bed)) ? OK : OUT_OF_REACH);
            if (NO_WORLD.equals(status)) return jsonResult(NO_WORLD);
            if (OUT_OF_REACH.equals(status)) {
                String walkResult = walkNear(session, bed, 2, 18, () -> withinReach(Vec3.atCenterOf(bed)));
                if (!walkResult.isEmpty()) return jsonResult(walkResult);
            }
        }
        return serializeSleep(sleepAtInternal(session, bed));
    }

    public static JsonObject skipNight(Object[] args) {
        Boolean day = ScriptEngine.submitToGameThread(() -> inWorld() ? MC.level.isDay() && !MC.level.isThundering() : null);
        if (day == null) return jsonResult(NO_WORLD);
        if (day) return serializeSleep(new SleepOutcome(OK, null, false, true));
        return sleepNearestBed(new Object[]{args.length == 0 ? 32 : args[0], true});
    }

    private static String walkNear(PlayerSession session, BlockPos pos, int range, int seconds, Supplier<Boolean> reached) {
        String start = ScriptEngine.submitToGameThread(() -> {
            if (!session.current()) return NO_WORLD;
            if (MC.screen != null) return "screen_open";
            if (!BaritoneBridge.idleForFlow()) return "navigation_busy";
            return BaritoneBridge.gotoNearInternal(pos.getX(), pos.getY(), pos.getZ(), range) ? OK : BLOCKED;
        });
        if (!start.isEmpty()) return start;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        try {
            ScriptEngine.waitTicks(4);
            while (System.nanoTime() < deadline) {
                String status = ScriptEngine.submitToGameThread(() -> {
                    if (!session.current()) return NO_WORLD;
                    if (!ScriptEngine.ownsNavigation()) return "navigation_changed";
                    if (MC.screen != null) return "screen_open";
                    return verified(reached.get());
                });
                if (!NOT_VERIFIED.equals(status)) return status;
                if (!BaritoneBridge.isActiveInternal()) return NOT_VERIFIED;
                ScriptEngine.waitTicks(2);
            }
            return TIMEOUT;
        } finally {
            if (!ScriptEngine.get().isAborted()) BaritoneBridge.cancelOwned(new Object[0]);
        }
    }

    public static JsonObject attackNearestHostile(Object[] args) {
        CombatGuard.get().noteManualCombat();
        if (args.length > 0 && (!finiteNumber(args[0]) || ((Number) args[0]).doubleValue() <= 0)) {
            return jsonResult(INVALID_ARGUMENT);
        }
        double maxRange = args.length > 0 ? ((Number) args[0]).doubleValue() : 4.2;
        for (int tick = 0; tick < 15; tick++) {
            Boolean ready = ScriptEngine.submitToGameThread(() -> inWorld() ? MC.player.getAttackStrengthScale(0) >= 0.9F : null);
            if (ready == null) return jsonResult(NO_WORLD);
            if (ready) break;
            ScriptEngine.waitTicks(1);
        }
        return attackTarget(() -> {
            double range = Math.min(maxRange, MC.player.getEntityReach() + 1);
            AABB box = MC.player.getBoundingBox().inflate(range);
            return MC.level.getEntities(MC.player, box, e -> e instanceof Enemy && e.isAlive()
                            && withinReach(e) && MC.player.distanceToSqr(e) <= range * range)
                    .stream().min(java.util.Comparator.comparingDouble(MC.player::distanceToSqr)).orElse(null);
        }, BLOCKED, true);
    }

    private record Loot(ItemEntity entity, ItemStack stack, Vec3 position, int previousCount) {}

    public static JsonObject collectNearbyDrops(Object[] args) {
        if (args.length > 0 && !finiteNumber(args[0]) || args.length > 1 && !integer(args[1])) {
            return jsonResult(INVALID_ARGUMENT);
        }
        double radius = args.length > 0 ? ((Number) args[0]).doubleValue() : 10;
        int maxItems = args.length > 1 ? ((Number) args[1]).intValue() : 10;
        if (radius <= 0 || radius > 64 || maxItems <= 0) return jsonResult(INVALID_ARGUMENT);
        var filter = new HashSet<Item>();
        if (args.length > 2) {
            if (!(args[2] instanceof List<?> ids) || ids.isEmpty()) return jsonResult(INVALID_ARGUMENT);
            for (Object id : ids) {
                if (!(id instanceof String name)) return jsonResult(INVALID_ARGUMENT);
                Item item = registeredItem(name);
                if (item == null) return jsonResult(UNKNOWN_ID);
                filter.add(item);
            }
        }
        PlayerSession session = ScriptEngine.submitToGameThread(PlayerSession::capture);
        if (session == null) return jsonResult(NO_WORLD);
        int collected = 0;
        for (int i = 0; i < maxItems; i++) {
            Loot loot = ScriptEngine.submitToGameThread(() -> {
                if (!session.current()) return null;
                return MC.level.getEntitiesOfClass(ItemEntity.class, MC.player.getBoundingBox().inflate(radius),
                                e -> e.isAlive() && !e.hasPickUpDelay() && MC.player.distanceToSqr(e) <= radius * radius
                                        && (filter.isEmpty() || filter.contains(e.getItem().getItem())))
                        .stream().min(java.util.Comparator.comparingDouble(MC.player::distanceToSqr))
                        .map(e -> new Loot(e, e.getItem().copy(), e.position(), countInventory(e.getItem()))).orElse(null);
            });
            if (loot == null) {
                boolean sameWorld = ScriptEngine.submitToGameThread(session::current);
                return jsonResult(sameWorld ? OK : NO_WORLD, "collected", collected);
            }
            if (!BaritoneBridge.isAnyAvailable()) {
                return jsonResult(BLOCKED, "collected", collected, "detail", "Baritone is unavailable");
            }
            String approach = walkNear(session, BlockPos.containing(loot.position), 0, 6,
                    () -> !loot.entity.isAlive() || MC.player.position().distanceTo(loot.position) <= 1.2);
            if (!approach.isEmpty()) return jsonResult(approach, "collected", collected);
            ScriptEngine.waitTicks(4);
            String pickedUp = ScriptEngine.submitToGameThread(() -> !session.current() ? NO_WORLD
                    : verified(countInventory(loot.stack) > loot.previousCount
                        && (!loot.entity.isAlive() || loot.entity.getItem().getCount() < loot.stack.getCount())));
            if (!pickedUp.isEmpty()) return jsonResult(pickedUp, "collected", collected);
            collected++;
        }
        return jsonResult(OK, "collected", collected);
    }

    private static int countInventory(ItemStack item) {
        return MC.player.getInventory().items.stream().filter(s -> ItemStack.isSameItemSameTags(s, item))
                .mapToInt(ItemStack::getCount).sum();
    }


    public static JsonObject breakBlock(Object[] args) {
        if (args.length > 0) {
            var failure = ActionResult.jsonResult(INVALID_ARGUMENT);
            failure.addProperty("detail", "Use breakBlockAt(x, y, z) for coordinates");
            return failure;
        }
        return breakTarget(() -> MC.hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK
                ? hit.getBlockPos() : null, -1);
    }

    public static JsonObject breakBlockAt(Object[] args) {
        if (!NeuroConfig.get().allowBreak) return ActionResult.jsonResult(CONFIG_DISABLED);
        BlockPos target = position(args);
        if (target == null) return ActionResult.jsonResult(INVALID_ARGUMENT);
        int minDur = -1;
        if (args.length > 3) {
            if (args[3] instanceof Number) {
                if (!integer(args[3]) || ((Number) args[3]).intValue() < 0) return ActionResult.jsonResult(INVALID_ARGUMENT);
                minDur = ((Number) args[3]).intValue();
            } else if (Boolean.TRUE.equals(args[3])) minDur = 5;
        }
        if (args.length < 5) return breakTarget(() -> target, minDur);
        // Optional guarded break. Check again on the very tick that starts mining.
        String expected = (String) args[4];
        boolean matureWheat = args.length > 5 && Boolean.TRUE.equals(args[5]);
        return guardedBreak(target, expected, minDur, matureWheat, () -> OK);
    }

    /** Java-only gather precondition, evaluated on the same tick as startBreaking. */
    public static JsonObject guardedBreak(BlockPos target, String expected, int reserve, boolean matureWheat,
                                          Supplier<String> precondition) {
        return breakTarget(() -> target, -1, pos -> {
            if (!chunkLoaded(pos)) return CHUNK_NOT_LOADED;
            if (MC.screen != null) return "screen_open";
            BlockState state = MC.level.getBlockState(pos);
            if (!expected.equals(WorldApi.blockId(state.getBlock()))) return "target_changed";
            if (matureWheat && (!state.is(net.minecraft.world.level.block.Blocks.WHEAT)
                    || !((net.minecraft.world.level.block.CropBlock) state.getBlock()).isMaxAge(state))) return "crop_not_mature";
            if (state.hasBlockEntity() || !state.getFluidState().isEmpty()
                    || MC.player.getBoundingBox().expandTowards(0, -0.1, 0).intersects(new AABB(pos))) return "unsafe_target";
            String problem = precondition.get();
            if (!problem.isEmpty()) return problem;
            if (reserve >= 0) InventoryApi.selectBestToolInternal(pos, reserve);
            ItemStack held = MC.player.getMainHandItem();
            if (held.isDamageableItem() && held.getMaxDamage() - held.getDamageValue() <= reserve) return "low_durability";
            return MC.player.hasCorrectToolForDrops(state) ? OK : "wrong_tool";
        });
    }

    private record BreakAttempt(PlayerSession session, BlockPos pos, MiningConfirmation confirmation, String reason) {
        static BreakAttempt rejected(String reason) {
            return new BreakAttempt(null, null, null, reason);
        }
    }

    static JsonObject breakScaffold(BlockPos pos, Predicate<BlockPos> eligible) {
        return breakTarget(() -> pos, 5, target -> eligible.test(target) ? OK : "scaffold_changed");
    }

    private static JsonObject breakTarget(Supplier<BlockPos> select, int minDur) {
        return breakTarget(select, minDur, pos -> OK);
    }

    private static JsonObject breakTarget(Supplier<BlockPos> select, int minDur, Function<BlockPos, String> guard) {
        if (!NeuroConfig.get().allowBreak) return ActionResult.jsonResult(CONFIG_DISABLED);
        BreakAttempt attempt = ScriptEngine.submitToGameThread(() -> {
            if (!inWorld()) return BreakAttempt.rejected(NO_WORLD);
            BlockPos pos = select.get();
            if (pos == null) return BreakAttempt.rejected(OUT_OF_REACH);
            String reason = guard.apply(pos);
            if (!reason.isEmpty()) return BreakAttempt.rejected(reason);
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
        if (!attempt.reason.isEmpty()) return ActionResult.jsonResult(attempt.reason);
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
                if (!NOT_VERIFIED.equals(observed)) return ActionResult.jsonResult(observed);
            }
            return ActionResult.jsonResult(TIMEOUT);
        } finally {
            ScriptEngine.runOnGameThread(() -> PlayerController.get().stopBreaking(attempt.confirmation));
        }
    }

    private static boolean pendingBlockUpdate(BlockPos pos) {
        return BlockPrediction.isPending(MC.level, pos);
    }

    /** READ permits inspecting the result. It does not confirm the action. */
    enum BlockRead {
        UNLOADED, WAIT, READ;

        static <P> BlockRead interaction(P hit, P next, Predicate<P> loaded, Predicate<P> pending) {
            if (hit == null) return READ;
            if (!loaded.test(hit) || !loaded.test(next)) return UNLOADED;
            return pending.test(hit) || pending.test(next) ? WAIT : READ;
        }

        static <P> BlockRead placement(P target, P bedHead, Predicate<P> loaded, Predicate<P> pending) {
            if (!loaded.test(target)) return UNLOADED;
            if (pending.test(target)) return WAIT;
            if (bedHead == null) return READ;
            if (!loaded.test(bedHead)) return UNLOADED;
            return pending.test(bedHead) ? WAIT : READ;
        }
    }

    public static JsonObject placeBlock(Object[] args) {
        return place(null, optionalHotbarSlot(args, 0));
    }

    public static JsonObject placeBlockAt(Object[] args) {
        if (!NeuroConfig.get().allowPlace) return jsonResult(CONFIG_DISABLED);
        BlockPos target = position(args);
        if (target == null) return jsonResult(INVALID_ARGUMENT);
        if (args.length <= 3 || args[3] == null || args[3] == ScriptUndefined.VALUE) return place(target, -1);
        if (args[3] instanceof CharSequence itemId) {
            Item item = registeredItem(itemId);
            if (item == null) return jsonResult(UNKNOWN_ID, "detail", "Unknown item id: " + itemId);
            String half = args.length > 4 ? String.valueOf(args[4]) : null;
            if (half != null && (!(item instanceof BlockItem blockItem)
                    || !(blockItem.getBlock() instanceof net.minecraft.world.level.block.SlabBlock)
                    || !("top".equals(half) || "bottom".equals(half)))) return jsonResult(INVALID_ARGUMENT);
            return finishPlacement(ScriptEngine.submitToGameThread(() -> startPlacement(target, -1, item, null, half)));
        }
        int slot = optionalHotbarSlot(args, 3);
        if (slot == -2) return jsonResult(INVALID_ARGUMENT, "detail", "Expected an item id or hotbar slot 0..8");
        return place(target, slot);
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

    private static JsonObject place(BlockPos target, int slot) {
        if (!NeuroConfig.get().allowPlace) return jsonResult(CONFIG_DISABLED);
        if (slot == -2) return jsonResult(INVALID_ARGUMENT);
        return finishPlacement(ScriptEngine.submitToGameThread(() -> startPlacement(target, slot, null)));
    }

    private static JsonObject finishPlacement(PlacementAttempt attempt) {
        if (attempt.detail() != null) return jsonResult(attempt.reason(), "detail", attempt.detail());
        if (!attempt.reason.isEmpty()) return jsonResult(attempt.reason);

        ScriptEngine.waitTicks(2);
        // Read the confirmed server state. The local BlockItem prediction can be rolled back.
        for (int check = 0; check <= 10; check++) {
            String observed = ScriptEngine.submitToGameThread(() -> {
                if (!attempt.session.current()) return NO_WORLD;
                BlockRead read = BlockRead.placement(attempt.target, attempt.bedHead(),
                        PlayerApi::chunkLoaded, PlayerApi::pendingBlockUpdate);
                if (read == BlockRead.UNLOADED) return CHUNK_NOT_LOADED;
                if (read == BlockRead.WAIT) return null;
                if (attempt.bedHead() != null && !MC.level.getBlockState(attempt.bedHead()).is(attempt.expected())) {
                    return NOT_VERIFIED;
                }
                BlockState actual = MC.level.getBlockState(attempt.target);
                boolean expectedBlock = actual.is(attempt.expected())
                        || (attempt.expected() == Blocks.TORCH && actual.is(Blocks.WALL_TORCH));
                return verified(expectedBlock && !actual.equals(attempt.before()));
            });
            if (observed != null) return jsonResult(observed);
            if (check < 10) ScriptEngine.waitTicks(1);
        }
        return jsonResult(NOT_VERIFIED);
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
        return startPlacement(target, slot, requested, support, null);
    }

    private static PlacementAttempt startPlacement(BlockPos target, int slot, Item requested, BlockHitResult support, String half) {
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
            BlockState cell = MC.level.getBlockState(target);
            boolean thinSnow = cell.is(Blocks.SNOW)
                    && cell.getValue(net.minecraft.world.level.block.SnowLayerBlock.LAYERS) == 1;
            if (!thinSnow && !cell.canBeReplaced()) return PlacementAttempt.rejected(BLOCKED);
            if (!MC.player.canReach(target, 0)) return PlacementAttempt.rejected(OUT_OF_REACH);
            if (item.getBlock() instanceof net.minecraft.world.level.block.SaplingBlock
                    && !item.getBlock().defaultBlockState().canSurvive(MC.level,target))
                return PlacementAttempt.rejected(BLOCKED, "invalid_soil");
            hit = support == null ? supportFace(target, selected, half) : support;
            if (hit == null) return PlacementAttempt.rejected(BLOCKED, half == null ? "no_visible_support" : "no_" + half + "_slab_support");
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
        var player = MC.player;
        var supportState = MC.level.getBlockState(hit.getBlockPos());
        boolean sneak = !player.isShiftKeyDown() && (supportState.hasBlockEntity()
                || supportState.getMenuProvider(MC.level, hit.getBlockPos()) != null);
        InteractionResult use;
        try {
            if (sneak) {
                player.connection.send(new ServerboundPlayerCommandPacket(player, ServerboundPlayerCommandPacket.Action.PRESS_SHIFT_KEY));
                player.setShiftKeyDown(true);
            }
            use = MC.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
        } finally {
            if (sneak) {
                player.setShiftKeyDown(false);
                player.connection.send(new ServerboundPlayerCommandPacket(player, ServerboundPlayerCommandPacket.Action.RELEASE_SHIFT_KEY));
            }
        }
        if (use == InteractionResult.FAIL) return PlacementAttempt.rejected(BLOCKED);
        if (use.shouldSwing()) MC.player.swing(InteractionHand.MAIN_HAND);
        return new PlacementAttempt(PlayerSession.capture(), actualTarget, before, item.getBlock(), bedHead, OK, null);
    }

    public static JsonObject placeNear(Object[] args) {
        if (!NeuroConfig.get().allowPlace) return jsonResult(CONFIG_DISABLED);
        Item item = null;
        if (args.length > 0 && args[0] != null && args[0] != ScriptUndefined.VALUE) {
            if (!(args[0] instanceof CharSequence id) || id.toString().isBlank()) {
                return jsonResult(INVALID_ARGUMENT, "detail", "Expected an item id");
            }
            item = registeredItem(id);
            if (item == null) return jsonResult(UNKNOWN_ID, "detail", "Unknown item id: " + id);
        }
        int radius = 3;
        if (args.length > 1 && args[1] != null && args[1] != ScriptUndefined.VALUE) {
            if (!(args[1] instanceof java.util.Map<?,?> options)) return jsonResult(INVALID_ARGUMENT, "detail", "Expected an options object");
            Object value = options.get("radius");
            if (options.containsKey("radius") && value != ScriptUndefined.VALUE) {
                if (!integer(value) || ((Number) value).intValue() < 1 || ((Number) value).intValue() > 5) {
                    return jsonResult(INVALID_ARGUMENT, "detail", "radius must be an integer from 1 to 5");
                }
                radius = ((Number) value).intValue();
            }
        }
        Item requested = item;
        int range = radius;
        PlacementAttempt attempt = ScriptEngine.submitToGameThread(() -> startNearPlacement(requested, range));
        JsonObject placed = finishPlacement(attempt);
        if (attempt.target() != null) placed.add("pos", vector(Vec3.atLowerCornerOf(attempt.target())));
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

    private static BlockHitResult supportFace(BlockPos target, ItemStack selected, String half) {
        // A snow layer can intercept the ray to the floor. Try the visible layer itself.
        if (!MC.level.getBlockState(target).isAir()) {
            BlockHitResult direct = hitOnBlock(target);
            if (direct != null && withinReach(direct.getLocation()) && fitsTarget(direct, target, selected, half))
                return direct;
        }
        Vec3 eye = MC.player.getEyePosition();
        BlockHitResult best = null;
        double distance = Double.POSITIVE_INFINITY;
        for (Direction direction : Direction.values()) {
            BlockPos neighbor = target.relative(direction);
            if (!chunkLoaded(neighbor)) continue;
            BlockState state = MC.level.getBlockState(neighbor);
            if (state.isAir() || state.liquid() || state.canBeReplaced()) continue;
            Vec3 sample = Vec3.atCenterOf(neighbor).subtract(Vec3.atLowerCornerOf(direction.getNormal()).scale(0.48));
            if (half != null && direction.getAxis().isHorizontal())
                sample = sample.add(0, "top".equals(half) ? 0.25 : -0.25, 0);
            BlockHitResult hit = trace(eye, sample);
            if (hit.getType() != HitResult.Type.BLOCK || !hit.getBlockPos().equals(neighbor)
                    || hit.getDirection() != direction.getOpposite()) continue;
            if (!fitsTarget(hit, target, selected, half)) continue;
            double d = eye.distanceToSqr(hit.getLocation());
            if (d < distance) {
                best = hit;
                distance = d;
            }
        }
        return best;
    }

    private static boolean fitsTarget(BlockHitResult hit, BlockPos target, ItemStack selected, String half) {
        var ctx = new BlockPlaceContext(MC.player, InteractionHand.MAIN_HAND, selected, hit);
        if (!target.equals(ctx.getClickedPos()) || !ctx.canPlace()) return false;
        if (half == null) return true;
        var predicted = ((BlockItem)selected.getItem()).getBlock().getStateForPlacement(ctx);
        return predicted != null && half.equals(predicted.getValue(
                net.minecraft.world.level.block.SlabBlock.TYPE).getSerializedName());
    }

    public static JsonObject jumpAndPlaceBelow(Object[] args) {
        if (!NeuroConfig.get().allowPlace) return jsonResult(CONFIG_DISABLED);
        int slot = optionalHotbarSlot(args, 0);
        if (slot == -2) return jsonResult(INVALID_ARGUMENT);
        Movement start = ScriptEngine.submitToGameThread(() -> inWorld()
                ? new Movement(PlayerSession.capture(), MC.player.position(), new Vec3(0, 1, 0)) : null);
        if (start == null) return jsonResult(NO_WORLD);
        JsonObject jump = jumpFor(2, false);
        if (!jump.get("ok").getAsBoolean()) return jump;
        for (int tick = 0; tick < 7; tick++) {
            String status = ScriptEngine.submitToGameThread(() -> !start.session.current() ? NO_WORLD
                    : verified(MC.player.getY() >= start.start.y + 1.02));
            if (NO_WORLD.equals(status)) return jsonResult(NO_WORLD);
            if (status.isEmpty()) return place(BlockPos.containing(start.start), slot);
            ScriptEngine.waitTicks(1);
        }
        return jsonResult(NOT_VERIFIED);
    }

    public static JsonObject swapHands(Object[] args) {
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
        if (before == null) return jsonResult(NO_WORLD);
        if (ItemStack.matches(before.main, before.off)) return jsonResult(BLOCKED);
        ScriptEngine.waitTicks(2);
        return jsonResult(ScriptEngine.submitToGameThread(() -> !before.session.current() ? NO_WORLD
                : verified(ItemStack.matches(MC.player.getMainHandItem(), before.off)
                && ItemStack.matches(MC.player.getOffhandItem(), before.main))));
    }

    private record HandSwap(PlayerSession session, ItemStack main, ItemStack off) {}

    public static JsonObject drop(Object[] args) {
        return dropSelected(args.length > 0 && (boolean) args[0]);
    }

    public static JsonObject dropSelectedStack(Object[] args) {
        return dropSelected(true);
    }

    private static JsonObject dropSelected(boolean entireStack) {
        return ScriptEngine.submitToGameThread(() -> {
            if (!inWorld()) return jsonResult(NO_WORLD);
            int count = MC.player.getMainHandItem().getCount();
            if (count == 0 || !MC.player.drop(entireStack)) return jsonResult(BLOCKED);
            int dropped = count - MC.player.getMainHandItem().getCount();
            return jsonResult(verified(dropped == (entireStack ? count : 1)), "dropped", dropped);
        });
    }

    public static JsonObject pickBlock(Object[] args) {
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
        if (!attempt.reason.isEmpty()) return jsonResult(attempt.reason);
        ScriptEngine.waitTicks(2);
        return jsonResult(ScriptEngine.submitToGameThread(() -> !attempt.session.current() ? NO_WORLD
                : verified(ItemStack.isSameItemSameTags(MC.player.getMainHandItem(), attempt.expected))));
    }

    private record PickAttempt(PlayerSession session, ItemStack expected, String reason) {
        static PickAttempt rejected(String reason) {
            return new PickAttempt(null, null, reason);
        }
    }
}
