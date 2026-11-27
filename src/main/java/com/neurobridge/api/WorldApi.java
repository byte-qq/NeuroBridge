package com.neurobridge.api;

import com.neurobridge.script.ScriptEngine;
import dev.latvian.mods.rhino.Context;
import dev.latvian.mods.rhino.Function;
import dev.latvian.mods.rhino.NativeArray;
import dev.latvian.mods.rhino.Scriptable;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;

/**
 * World, block, entity, raycast, and time/environment JS API ("mc.world").
 */
@SuppressWarnings("unused")
public final class WorldApi {
    private static final Minecraft MC = Minecraft.getInstance();

    public static final List<String> FUNCTIONS = Arrays.asList(
            "getBlock", "getBlockInfo", "getBlockState", "isBlock", "isBlockByTag",
            "findBlocks", "findBlocksByTag", "findBlocksInBox", "findBeds", "findContainers",
            "isSafeStand",
            "rayTrace", "facingBlock", "facingEntity",
            "getNearbyEntities", "getNearbyPlayers", "getHostileMobs", "getDroppedItems",
            "getDayTime", "getGameTime", "isDay", "isNight",
            "isRaining", "isThundering", "getDimension", "getBiome", "getBiomeAt",
            "getLightLevel", "getDifficulty"
    );

    private WorldApi() {}

    static String blockId(Block block) {
        ResourceLocation key = BuiltInRegistries.BLOCK.getKey(block);
        return key != null ? key.toString() : "minecraft:air";
    }

    private static String normalizeBlockFilter(String id) {
        return id.contains(":") ? id : ("minecraft:" + id);
    }

    public static String getBlock(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.level == null) return "minecraft:air";
            return blockId(MC.level.getBlockState(new BlockPos(x, y, z)).getBlock());
        });
    }

    public static Scriptable getBlockInfo(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        return ScriptEngine.submitToGameThread(() -> {
            Scriptable obj = cx.newObject(thisObj);
            if (MC.level == null) return obj;
            BlockPos pos = new BlockPos(x, y, z);
            BlockState st = MC.level.getBlockState(pos);
            obj.put(cx, "id", obj, blockId(st.getBlock()));
            obj.put(cx, "air", obj, st.isAir());
            obj.put(cx, "liquid", obj, st.liquid());
            obj.put(cx, "solid", obj, st.isSolid());
            obj.put(cx, "replaceable", obj, st.canBeReplaced());
            obj.put(cx, "hardness", obj, st.getDestroySpeed(MC.level, pos));
            Scriptable props = cx.newObject(thisObj);
            for (Property<?> prop : st.getProperties()) {
                props.put(cx, prop.getName(), props, st.getValue(prop).toString());
            }
            obj.put(cx, "properties", obj, props);
            return obj;
        });
    }

    public static Scriptable getBlockState(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return getBlockInfo(cx, thisObj, args, funObj);
    }

    public static boolean isBlock(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        String expected = normalizeBlockFilter(cx.toString(args[3]));
        return getBlock(cx, thisObj, new Object[]{x, y, z}, funObj).equals(expected);
    }

    public static boolean isBlockByTag(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        String tagStr = cx.toString(args[3]).replace("#", "");
        ResourceLocation rl = ResourceLocation.tryParse(tagStr.contains(":") ? tagStr : ("minecraft:" + tagStr));
        if (rl == null) return false;
        TagKey<Block> tag = TagKey.create(net.minecraft.core.registries.Registries.BLOCK, rl);
        return ScriptEngine.submitToGameThread(() ->
                MC.level != null && MC.level.getBlockState(new BlockPos(x, y, z)).is(tag));
    }

    /**
     * Expands outward in Chebyshev rings (and vertically from player Y) so frequent blocks
     * like stone/dirt never hit the cap in a distant corner and skip blocks right under the player.
     */
    public static List<BlockPos> findMatchingBlocksList(Predicate<BlockState> predicate, int radius, int maxCount) {
        List<BlockPos> matches = new ArrayList<>();
        if (MC.level == null || MC.player == null || maxCount <= 0) return matches;
        int clampedR = Math.max(1, Math.min(radius, 96));
        BlockPos center = MC.player.blockPosition();
        int yMin = Math.max(MC.level.getMinBuildHeight(), center.getY() - clampedR);
        int yMax = Math.min(MC.level.getMaxBuildHeight() - 1, center.getY() + clampedR);
        int collectLimit = Math.max(maxCount * 4, 512);
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        for (int r = 0; r <= clampedR && matches.size() < collectLimit; r++) {
            for (int dy = -r; dy <= r && matches.size() < collectLimit; dy++) {
                int wy = center.getY() + dy;
                if (wy < yMin || wy > yMax) continue;
                boolean yOnShell = Math.abs(dy) == r;
                for (int dx = -r; dx <= r && matches.size() < collectLimit; dx++) {
                    boolean xOnShell = Math.abs(dx) == r;
                    for (int dz = -r; dz <= r && matches.size() < collectLimit; dz++) {
                        if (r > 0 && !yOnShell && !xOnShell && Math.abs(dz) != r) continue;
                        cursor.set(center.getX() + dx, wy, center.getZ() + dz);
                        if (predicate.test(MC.level.getBlockState(cursor))) {
                            matches.add(cursor.immutable());
                        }
                    }
                }
            }
        }
        matches.sort(Comparator.comparingDouble(p -> p.distSqr(center)));
        if (matches.size() > maxCount) {
            return matches.subList(0, maxCount);
        }
        return matches;
    }

    private static NativeArray toJsBlockList(Context cx, Scriptable scope, List<BlockPos> list, boolean includeId) {
        NativeArray arr = (NativeArray) cx.newArray(scope, 0);
        int idx = 0;
        for (BlockPos pos : list) {
            Scriptable p = cx.newObject(scope);
            p.put(cx, "x", p, pos.getX());
            p.put(cx, "y", p, pos.getY());
            p.put(cx, "z", p, pos.getZ());
            if (includeId && MC.level != null) {
                p.put(cx, "id", p, blockId(MC.level.getBlockState(pos).getBlock()));
            }
            arr.put(cx, idx++, arr, p);
        }
        return arr;
    }

    public static Scriptable findBlocks(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String filter = normalizeBlockFilter(cx.toString(args[0]));
        int radius = args.length > 1 ? ((Number) args[1]).intValue() : 16;
        int maxCount = args.length > 2 ? ((Number) args[2]).intValue() : 2000;

        return ScriptEngine.submitToGameThread(() -> {
            List<BlockPos> found = findMatchingBlocksList(st -> blockId(st.getBlock()).equals(filter), radius, maxCount);
            return toJsBlockList(cx, thisObj, found, false);
        });
    }

    public static Scriptable findBlocksByTag(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String tagStr = cx.toString(args[0]).replace("#", "");
        ResourceLocation rl = ResourceLocation.tryParse(tagStr.contains(":") ? tagStr : ("minecraft:" + tagStr));
        int radius = args.length > 1 ? ((Number) args[1]).intValue() : 16;
        int maxCount = args.length > 2 ? ((Number) args[2]).intValue() : 2000;

        return ScriptEngine.submitToGameThread(() -> {
            if (rl == null) return (NativeArray) cx.newArray(thisObj, 0);
            TagKey<Block> tag = TagKey.create(net.minecraft.core.registries.Registries.BLOCK, rl);
            List<BlockPos> found = findMatchingBlocksList(st -> st.is(tag), radius, maxCount);
            return toJsBlockList(cx, thisObj, found, false);
        });
    }

    public static Scriptable findBeds(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int radius = args.length > 0 ? ((Number) args[0]).intValue() : 32;
        int maxCount = args.length > 1 ? ((Number) args[1]).intValue() : 20;
        return ScriptEngine.submitToGameThread(() -> {
            List<BlockPos> found = findMatchingBlocksList(st -> st.getBlock() instanceof BedBlock, radius, maxCount);
            return toJsBlockList(cx, thisObj, found, true);
        });
    }

    public static Scriptable findContainers(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int radius = args.length > 0 ? ((Number) args[0]).intValue() : 24;
        int maxCount = args.length > 1 ? ((Number) args[1]).intValue() : 50;
        return ScriptEngine.submitToGameThread(() -> {
            List<BlockPos> found = findMatchingBlocksList(st -> {
                Block b = st.getBlock();
                return b instanceof ChestBlock || b instanceof BarrelBlock || b instanceof ShulkerBoxBlock
                        || b instanceof AbstractFurnaceBlock || b instanceof CraftingTableBlock;
            }, radius, maxCount);
            return toJsBlockList(cx, thisObj, found, true);
        });
    }

    public static boolean isSafeStand(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.level == null) return false;
            BlockPos floor = new BlockPos(x, y - 1, z);
            BlockPos feet = new BlockPos(x, y, z);
            BlockPos head = new BlockPos(x, y + 1, z);
            BlockState fs = MC.level.getBlockState(floor);
            if (!fs.isSolid() || fs.is(Blocks.MAGMA_BLOCK) || fs.is(Blocks.CACTUS)) return false;
            BlockState ft = MC.level.getBlockState(feet);
            BlockState hd = MC.level.getBlockState(head);
            return !ft.isSolid() && ft.getFluidState().isEmpty()
                    && !hd.isSolid() && hd.getFluidState().isEmpty();
        });
    }

    public static Scriptable findBlocksInBox(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String filter = normalizeBlockFilter(cx.toString(args[0]));
        int x1 = Math.min(((Number) args[1]).intValue(), ((Number) args[4]).intValue());
        int y1 = Math.min(((Number) args[2]).intValue(), ((Number) args[5]).intValue());
        int z1 = Math.min(((Number) args[3]).intValue(), ((Number) args[6]).intValue());
        int x2 = Math.max(((Number) args[1]).intValue(), ((Number) args[4]).intValue());
        int y2 = Math.max(((Number) args[2]).intValue(), ((Number) args[5]).intValue());
        int z2 = Math.max(((Number) args[3]).intValue(), ((Number) args[6]).intValue());

        return ScriptEngine.submitToGameThread(() -> {
            NativeArray arr = (NativeArray) cx.newArray(thisObj, 0);
            if (MC.level == null) return arr;
            int idx = 0;
            for (int x = x1; x <= x2 && idx < 5000; x++) {
                for (int z = z1; z <= z2 && idx < 5000; z++) {
                    for (int y = y1; y <= y2 && idx < 5000; y++) {
                        BlockPos pos = new BlockPos(x, y, z);
                        if (blockId(MC.level.getBlockState(pos).getBlock()).equals(filter)) {
                            Scriptable p = cx.newObject(thisObj);
                            p.put(cx, "x", p, x);
                            p.put(cx, "y", p, y);
                            p.put(cx, "z", p, z);
                            arr.put(cx, idx++, arr, p);
                        }
                    }
                }
            }
            return arr;
        });
    }

    public static Scriptable rayTrace(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        double dist = args.length > 0 ? ((Number) args[0]).doubleValue() : 5.0;
        return ScriptEngine.submitToGameThread(() -> {
            Scriptable res = cx.newObject(thisObj);
            res.put(cx, "type", res, "miss");
            if (MC.player == null || MC.level == null) return res;
            Vec3 eye = MC.player.getEyePosition();
            Vec3 look = MC.player.getLookAngle();
            Vec3 end = eye.add(look.scale(dist));
            BlockHitResult bhr = MC.level.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, MC.player));
            if (bhr.getType() == HitResult.Type.BLOCK) {
                BlockPos pos = bhr.getBlockPos();
                res.put(cx, "type", res, "block");
                res.put(cx, "x", res, pos.getX());
                res.put(cx, "y", res, pos.getY());
                res.put(cx, "z", res, pos.getZ());
                res.put(cx, "face", res, bhr.getDirection().getName());
                res.put(cx, "id", res, blockId(MC.level.getBlockState(pos).getBlock()));
            }
            return res;
        });
    }

    public static Scriptable facingBlock(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return rayTrace(cx, thisObj, args, funObj);
    }

    public static Scriptable facingEntity(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.hitResult instanceof EntityHitResult ehr) {
                return serializeEntity(cx, thisObj, ehr.getEntity());
            }
            return null;
        });
    }

    private static Scriptable serializeEntity(Context cx, Scriptable scope, Entity e) {
        Scriptable obj = cx.newObject(scope);
        obj.put(cx, "id", obj, e.getId());
        obj.put(cx, "type", obj, BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString());
        obj.put(cx, "name", obj, e.getName().getString());
        obj.put(cx, "x", obj, e.getX());
        obj.put(cx, "y", obj, e.getY());
        obj.put(cx, "z", obj, e.getZ());
        if (MC.player != null) {
            obj.put(cx, "distance", obj, MC.player.distanceTo(e));
        }
        if (e instanceof LivingEntity le) {
            obj.put(cx, "health", obj, le.getHealth());
            obj.put(cx, "maxHealth", obj, le.getMaxHealth());
            obj.put(cx, "hostile", obj, e instanceof Enemy);
        }
        if (e instanceof ItemEntity ie) {
            ItemStack st = ie.getItem();
            ResourceLocation ik = BuiltInRegistries.ITEM.getKey(st.getItem());
            obj.put(cx, "itemId", obj, ik != null ? ik.toString() : "minecraft:air");
            obj.put(cx, "count", obj, st.getCount());
        }
        return obj;
    }

    private static Scriptable collectEntities(Context cx, Scriptable scope, double radius, Predicate<Entity> filter) {
        NativeArray arr = (NativeArray) cx.newArray(scope, 0);
        if (MC.level == null || MC.player == null) return arr;
        AABB box = MC.player.getBoundingBox().inflate(radius);
        List<Entity> list = new ArrayList<>();
        for (Entity e : MC.level.getEntities(MC.player, box)) {
            if (e.distanceTo(MC.player) <= radius && filter.test(e)) {
                list.add(e);
            }
        }
        list.sort(Comparator.comparingDouble(e -> e.distanceToSqr(MC.player)));
        int idx = 0;
        for (Entity e : list) {
            arr.put(cx, idx++, arr, serializeEntity(cx, scope, e));
        }
        return arr;
    }

    public static Scriptable getNearbyEntities(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        double radius = args.length > 0 ? ((Number) args[0]).doubleValue() : 16.0;
        return ScriptEngine.submitToGameThread(() -> collectEntities(cx, thisObj, radius, e -> true));
    }

    public static Scriptable getHostileMobs(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        double radius = args.length > 0 ? ((Number) args[0]).doubleValue() : 16.0;
        return ScriptEngine.submitToGameThread(() ->
                collectEntities(cx, thisObj, radius, e -> e instanceof Enemy && e.isAlive()));
    }

    public static Scriptable getDroppedItems(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        double radius = args.length > 0 ? ((Number) args[0]).doubleValue() : 16.0;
        return ScriptEngine.submitToGameThread(() ->
                collectEntities(cx, thisObj, radius, e -> e instanceof ItemEntity && e.isAlive()));
    }

    public static Scriptable getNearbyPlayers(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        double radius = args.length > 0 ? ((Number) args[0]).doubleValue() : 32.0;
        return ScriptEngine.submitToGameThread(() -> {
            NativeArray arr = (NativeArray) cx.newArray(thisObj, 0);
            if (MC.level == null || MC.player == null) return arr;
            int idx = 0;
            for (Player p : MC.level.players()) {
                if (p != MC.player && p.distanceTo(MC.player) <= radius) {
                    arr.put(cx, idx++, arr, serializeEntity(cx, thisObj, p));
                }
            }
            return arr;
        });
    }

    public static double getDayTime(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.level != null ? (double) (MC.level.getDayTime() % 24000L) : 0.0);
    }

    public static double getGameTime(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.level != null ? (double) MC.level.getGameTime() : 0.0);
    }

    public static boolean isDay(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.level != null && MC.level.isDay());
    }

    public static boolean isNight(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.level != null && MC.level.isNight());
    }

    public static boolean isRaining(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.level != null && MC.level.isRaining());
    }

    public static boolean isThundering(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.level != null && MC.level.isThundering());
    }

    public static String getDimension(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.level != null ? MC.level.dimension().location().toString() : "unknown");
    }

    public static String getBiome(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return getBiomeAt(cx, thisObj, args, funObj);
    }

    public static String getBiomeAt(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.level == null) return "unknown";
            BlockPos pos = args.length >= 3
                    ? new BlockPos(((Number) args[0]).intValue(), ((Number) args[1]).intValue(), ((Number) args[2]).intValue())
                    : (MC.player != null ? MC.player.blockPosition() : BlockPos.ZERO);
            return MC.level.getBiome(pos).unwrapKey().map(k -> k.location().toString()).orElse("unknown");
        });
    }

    public static double getLightLevel(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        return ScriptEngine.submitToGameThread(() ->
                MC.level != null ? (double) MC.level.getMaxLocalRawBrightness(new BlockPos(x, y, z)) : 0.0);
    }

    public static String getDifficulty(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() ->
                MC.level != null ? MC.level.getDifficulty().getKey() : "unknown");
    }
}
