package com.neurobridge.api;

import com.mojang.logging.LogUtils;
import com.neurobridge.script.ScriptEngine;
import dev.latvian.mods.rhino.Context;
import dev.latvian.mods.rhino.Function;
import dev.latvian.mods.rhino.NativeArray;
import dev.latvian.mods.rhino.Scriptable;
import org.slf4j.Logger;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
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
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * World, block, entity, raycast, and time/environment JS API ("mc.world").
 */
@SuppressWarnings("unused")
public final class WorldApi {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Minecraft MC = Minecraft.getInstance();
    private static final int MAX_RADIUS = 96;
    private static final int MAX_RESULTS = 5000;
    private static final long MAX_SCAN_BLOCKS = 300_000L;
    private static final long MAX_BOX_VOLUME = 100_000L;

    public static final List<String> FUNCTIONS = Arrays.asList(
            "getBlock", "getBlockInfo", "getBlockState", "isBlock", "isBlockByTag",
            "findBlocks", "findBlocksByTag", "findBlocksInBox", "findBeds", "findContainers",
            "isSafeStand",
            "rayTrace", "facingBlock", "facingEntity",
            "getNearbyEntities", "getNearbyPlayers", "getHostileMobs", "getDroppedItems",
            "getDayTime", "getGameTime", "isDay", "isNight", "isSleepTime", "getTimePhase",
            "isRaining", "isThundering", "getDimension", "getBiome", "getBiomeAt",
            "getLightLevel", "getDifficulty", "getSnapshot"
    );

    private WorldApi() {}

    static String blockId(Block block) {
        ResourceLocation key = BuiltInRegistries.BLOCK.getKey(block);
        return key != null ? key.toString() : "minecraft:air";
    }

    private static String normalizeBlockFilter(String id) {
        return BlockIds.normalize(id);
    }

    private static void requireWorld() {
        if (MC.level == null) {
            throw new IllegalStateException("No world loaded (no_world)");
        }
    }

    private static void requirePlayerWorld() {
        if (MC.level == null || MC.player == null) {
            throw new IllegalStateException("No world or player loaded (no_world)");
        }
    }

    private static void requireLoadedChunk(int x, int y, int z) {
        requireWorld();
        if (MC.level.getChunkSource().getChunk(x >> 4, z >> 4, ChunkStatus.FULL, false) == null) {
            throw new IllegalStateException(String.format(Locale.ROOT,
                    "Chunk not loaded at %d, %d, %d (chunk_not_loaded)", x, y, z));
        }
    }

    private static Block resolveRegisteredBlock(String rawId) {
        if (rawId == null || rawId.isBlank()) {
            throw new IllegalArgumentException("Unknown block id: <empty> (unknown_id)");
        }
        ResourceLocation id = ResourceLocation.tryParse(normalizeBlockFilter(rawId));
        Block block = id == null ? null : BuiltInRegistries.BLOCK.getOptional(id).orElse(null);
        if (block == null) {
            throw new IllegalArgumentException("Unknown block id: " + rawId + " (unknown_id)");
        }
        return block;
    }

    private static TagKey<Block> resolveBlockTag(String rawTag) {
        if (rawTag == null || rawTag.isBlank()) {
            throw new IllegalArgumentException("Unknown block tag: <empty> (unknown_id)");
        }
        String tagStr = rawTag.replace("#", "").trim().toLowerCase(Locale.ROOT);
        ResourceLocation rl = ResourceLocation.tryParse(tagStr.contains(":") ? tagStr : ("minecraft:" + tagStr));
        if (rl == null) {
            throw new IllegalArgumentException("Invalid block tag: " + rawTag + " (unknown_id)");
        }
        TagKey<Block> tag = TagKey.create(net.minecraft.core.registries.Registries.BLOCK, rl);
        if (BuiltInRegistries.BLOCK.getTag(tag).map(set -> set.size() == 0).orElse(true)) {
            throw new IllegalArgumentException("Unknown block tag: " + rawTag + " (unknown_id)");
        }
        return tag;
    }

    public static String getBlock(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        return ScriptEngine.submitToGameThread(() -> {
            requireLoadedChunk(x, y, z);
            return blockId(MC.level.getBlockState(new BlockPos(x, y, z)).getBlock());
        });
    }

    public static Scriptable getBlockInfo(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        return ScriptEngine.submitToGameThread(() -> {
            requireLoadedChunk(x, y, z);
            Scriptable obj = cx.newObject(thisObj);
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
        String rawExpected = cx.toString(args[3]);
        Block expectedBlock = resolveRegisteredBlock(rawExpected);
        String expectedId = blockId(expectedBlock);
        return getBlock(cx, thisObj, new Object[]{x, y, z}, funObj).equals(expectedId);
    }

    public static boolean isBlockByTag(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        String rawTag = cx.toString(args[3]);
        return ScriptEngine.submitToGameThread(() -> {
            requireLoadedChunk(x, y, z);
            TagKey<Block> tag = resolveBlockTag(rawTag);
            return MC.level.getBlockState(new BlockPos(x, y, z)).is(tag);
        });
    }

    public record BlockSearchOutcome(
            List<BlockPos> blocks,
            boolean radiusTruncated,
            int effectiveRadius,
            boolean scanLimitHit,
            int unloadedChunks) {
        public boolean truncated() {
            return radiusTruncated || scanLimitHit;
        }
    }

    /**
     * Searches loaded sections within the radius cube, closest possible match first,
     * with a hard cap on both radius and scanned block volume to avoid stalling the game thread.
     * Call on the game thread so the chunk cache and section palettes stay consistent.
     */
    public static List<BlockPos> findMatchingBlocksList(Predicate<BlockState> predicate, int radius, int maxCount) {
        return findMatchingBlocks(predicate, radius, maxCount).blocks();
    }

    /**
     * Searches loaded sections within the radius cube and reports truncation/unloaded-chunk metadata.
     * Call on the game thread so the chunk cache and section palettes stay consistent.
     */
    public static BlockSearchOutcome findMatchingBlocks(Predicate<BlockState> predicate, int radius, int maxCount) {
        boolean radiusTruncated = radius > MAX_RADIUS;
        int clampedR = Math.max(1, Math.min(radius, MAX_RADIUS));
        if (radiusTruncated) {
            LOGGER.warn("Clamping block search radius {} to max {}", radius, MAX_RADIUS);
        }
        if (MC.level == null || MC.player == null || maxCount <= 0) {
            return new BlockSearchOutcome(List.of(), radiusTruncated, clampedR, false, 0);
        }
        int effectiveMax = Math.min(maxCount, MAX_RESULTS);
        BlockPos center = MC.player.blockPosition();
        int minX = center.getX() - clampedR;
        int maxX = center.getX() + clampedR;
        int minY = Math.max(MC.level.getMinBuildHeight(), center.getY() - clampedR);
        int maxY = Math.min(MC.level.getMaxBuildHeight() - 1, center.getY() + clampedR);
        int minZ = center.getZ() - clampedR;
        int maxZ = center.getZ() + clampedR;
        if (minY > maxY) {
            return new BlockSearchOutcome(List.of(), radiusTruncated, clampedR, false, 0);
        }

        List<SearchSection> sections = new ArrayList<>();
        var chunks = MC.level.getChunkSource();
        int unloadedChunks = 0;
        for (int chunkX = minX >> 4; chunkX <= maxX >> 4; chunkX++) {
            for (int chunkZ = minZ >> 4; chunkZ <= maxZ >> 4; chunkZ++) {
                LevelChunk chunk = chunks.getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
                if (chunk == null) {
                    unloadedChunks++;
                    continue;
                }
                int x = chunkX << 4;
                int z = chunkZ << 4;
                for (int sectionY = minY >> 4; sectionY <= maxY >> 4; sectionY++) {
                    int y = sectionY << 4;
                    LevelChunkSection section = chunk.getSection(chunk.getSectionIndex(y));
                    // LevelChunk reports regular air for an entirely empty section.
                    boolean empty = section.hasOnlyAir();
                    if (empty ? !predicate.test(Blocks.AIR.defaultBlockState()) : !section.maybeHas(predicate)) {
                        continue;
                    }
                    sections.add(new SearchSection(section, empty,
                            Math.max(minX, x), Math.min(maxX, x + 15),
                            Math.max(minY, y), Math.min(maxY, y + 15),
                            Math.max(minZ, z), Math.min(maxZ, z + 15)));
                }
            }
        }

        sections.sort(Comparator.comparingDouble(section -> section.distanceSquared(center.getX(), center.getY(), center.getZ())));
        Comparator<BlockPos> nearestFirst = Comparator
                .<BlockPos>comparingDouble(pos -> pos.distSqr(center))
                .thenComparingInt(BlockPos::getX)
                .thenComparingInt(BlockPos::getY)
                .thenComparingInt(BlockPos::getZ);
        PriorityQueue<BlockPos> matches = new PriorityQueue<>(nearestFirst.reversed());
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        long scannedBlocks = 0L;
        boolean scanLimitHit = false;
        outer:
        for (SearchSection section : sections) {
            if (scannedBlocks >= MAX_SCAN_BLOCKS) {
                scanLimitHit = true;
                LOGGER.warn("Block search hit traversal volume limit ({} blocks) at radius {}", MAX_SCAN_BLOCKS, clampedR);
                break;
            }
            if (matches.size() == effectiveMax
                    && section.distanceSquared(center.getX(), center.getY(), center.getZ()) > matches.element().distSqr(center)) {
                break;
            }
            for (int x = section.minX(); x <= section.maxX(); x++) {
                for (int y = section.minY(); y <= section.maxY(); y++) {
                    for (int z = section.minZ(); z <= section.maxZ(); z++) {
                        if (scannedBlocks >= MAX_SCAN_BLOCKS) {
                            scanLimitHit = true;
                            LOGGER.warn("Block search hit traversal volume limit ({} blocks) at radius {}", MAX_SCAN_BLOCKS, clampedR);
                            break outer;
                        }
                        scannedBlocks++;
                        cursor.set(x, y, z);
                        if (matches.size() == effectiveMax && nearestFirst.compare(cursor, matches.element()) >= 0) continue;
                        BlockState state = section.empty() ? net.minecraft.world.level.block.Blocks.AIR.defaultBlockState()
                                : section.blocks().getBlockState(x & 15, y & 15, z & 15);
                        if (!predicate.test(state)) {
                            continue;
                        }
                        if (matches.size() == effectiveMax) matches.remove();
                        matches.add(cursor.immutable());
                    }
                }
            }
        }
        List<BlockPos> ordered = new ArrayList<>(matches);
        ordered.sort(nearestFirst);
        return new BlockSearchOutcome(ordered, radiusTruncated, clampedR, scanLimitHit, unloadedChunks);
    }

    private record SearchSection(LevelChunkSection blocks, boolean empty,
                                 int minX, int maxX, int minY, int maxY, int minZ, int maxZ) {
        double distanceSquared(int x, int y, int z) {
            double dx = Math.max(0, Math.max(minX - x, x - maxX));
            double dy = Math.max(0, Math.max(minY - y, y - maxY));
            double dz = Math.max(0, Math.max(minZ - z, z - maxZ));
            return dx * dx + dy * dy + dz * dz;
        }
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

    private static Scriptable toJsSearchResult(Context cx, Scriptable scope, BlockSearchOutcome outcome, boolean includeId) {
        Scriptable res = cx.newObject(scope);
        res.put(cx, "blocks", res, toJsBlockList(cx, scope, outcome.blocks(), includeId));
        res.put(cx, "truncated", res, outcome.truncated());
        res.put(cx, "effectiveRadius", res, outcome.effectiveRadius());
        res.put(cx, "radiusTruncated", res, outcome.radiusTruncated());
        res.put(cx, "scanLimitHit", res, outcome.scanLimitHit());
        res.put(cx, "unloadedChunks", res, outcome.unloadedChunks());
        return res;
    }

    /**
     * Finds blocks matching {@code blockId} within {@code radius} (clamped to {@value #MAX_RADIUS}).
     * Throws on unknown block id ({@code unknown_id}) or missing world ({@code no_world}).
     * Returns {@code {blocks, truncated, effectiveRadius, radiusTruncated, scanLimitHit, unloadedChunks}}.
     */
    public static Scriptable findBlocks(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        List<String> rawIds = new ArrayList<>();
        if (args[0] instanceof NativeArray array) {
            for (int i = 0; i < array.getLength(); i++) rawIds.add(cx.toString(array.get(i, cx)));
        } else rawIds.add(cx.toString(args[0]));
        List<String> ids = BlockIds.parse(rawIds);
        if (ids.isEmpty()) throw new IllegalArgumentException("Expected a block id");
        List<Block> blocks = ids.stream().map(WorldApi::resolveRegisteredBlock).toList();
        int radius = args.length > 1 ? ((Number) args[1]).intValue() : 16;
        int maxCount = args.length > 2 ? ((Number) args[2]).intValue() : 2000;

        return ScriptEngine.submitToGameThread(() -> {
            requirePlayerWorld();
            BlockSearchOutcome outcome = findMatchingBlocks(st -> blocks.contains(st.getBlock()), radius, maxCount);
            return toJsSearchResult(cx, thisObj, outcome, false);
        });
    }

    /**
     * Finds blocks matching {@code blockTag} within {@code radius} (clamped to {@value #MAX_RADIUS}).
     * Throws on unknown/invalid tag ({@code unknown_id}) or missing world ({@code no_world}).
     * Returns {@code {blocks, truncated, effectiveRadius, radiusTruncated, scanLimitHit, unloadedChunks}}.
     */
    public static Scriptable findBlocksByTag(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String rawTag = cx.toString(args[0]);
        int radius = args.length > 1 ? ((Number) args[1]).intValue() : 16;
        int maxCount = args.length > 2 ? ((Number) args[2]).intValue() : 2000;

        return ScriptEngine.submitToGameThread(() -> {
            requirePlayerWorld();
            TagKey<Block> tag = resolveBlockTag(rawTag);
            BlockSearchOutcome outcome = findMatchingBlocks(st -> st.is(tag), radius, maxCount);
            return toJsSearchResult(cx, thisObj, outcome, false);
        });
    }

    /**
     * Finds bed blocks within {@code radius} (clamped to {@value #MAX_RADIUS}).
     * Returns {@code {blocks, truncated, effectiveRadius, radiusTruncated, scanLimitHit, unloadedChunks}}.
     */
    public static Scriptable findBeds(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int radius = args.length > 0 ? ((Number) args[0]).intValue() : 32;
        int maxCount = args.length > 1 ? ((Number) args[1]).intValue() : 20;
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayerWorld();
            BlockSearchOutcome outcome = findMatchingBlocks(st -> st.getBlock() instanceof BedBlock, radius, maxCount);
            return toJsSearchResult(cx, thisObj, outcome, true);
        });
    }

    /**
     * Finds container/workstation blocks within {@code radius} (clamped to {@value #MAX_RADIUS}).
     * Returns {@code {blocks, truncated, effectiveRadius, radiusTruncated, scanLimitHit, unloadedChunks}}.
     */
    public static Scriptable findContainers(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int radius = args.length > 0 ? ((Number) args[0]).intValue() : 24;
        int maxCount = args.length > 1 ? ((Number) args[1]).intValue() : 50;
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayerWorld();
            BlockSearchOutcome outcome = findMatchingBlocks(st -> {
                Block b = st.getBlock();
                return b instanceof ChestBlock || b instanceof BarrelBlock || b instanceof ShulkerBoxBlock
                        || b instanceof AbstractFurnaceBlock || b instanceof CraftingTableBlock;
            }, radius, maxCount);
            return toJsSearchResult(cx, thisObj, outcome, true);
        });
    }

    public static boolean isSafeStand(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        return ScriptEngine.submitToGameThread(() -> {
            requireLoadedChunk(x, y, z);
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
        String rawId = cx.toString(args[0]);
        Block block = resolveRegisteredBlock(rawId);
        int x1 = Math.min(((Number) args[1]).intValue(), ((Number) args[4]).intValue());
        int y1 = Math.min(((Number) args[2]).intValue(), ((Number) args[5]).intValue());
        int z1 = Math.min(((Number) args[3]).intValue(), ((Number) args[6]).intValue());
        int x2 = Math.max(((Number) args[1]).intValue(), ((Number) args[4]).intValue());
        int y2 = Math.max(((Number) args[2]).intValue(), ((Number) args[5]).intValue());
        int z2 = Math.max(((Number) args[3]).intValue(), ((Number) args[6]).intValue());
        int maxCount = args.length > 7 ? Math.max(0, Math.min(((Number) args[7]).intValue(), MAX_RESULTS)) : MAX_RESULTS;

        long dx = (long) x2 - (long) x1 + 1L;
        long dy = (long) y2 - (long) y1 + 1L;
        long dz = (long) z2 - (long) z1 + 1L;
        if (dx > MAX_BOX_VOLUME || dy > MAX_BOX_VOLUME || dz > MAX_BOX_VOLUME
                || dx * dy > MAX_BOX_VOLUME || (dx * dy) * dz > MAX_BOX_VOLUME) {
            throw new IllegalArgumentException(String.format(Locale.ROOT,
                    "Box too large (%dx%dx%d): exceeds max volume of %d blocks",
                    dx, dy, dz, MAX_BOX_VOLUME));
        }

        return ScriptEngine.submitToGameThread(() -> {
            requireWorld();
            if (maxCount <= 0) return (NativeArray) cx.newArray(thisObj, 0);

            int clampedY1 = Math.max(MC.level.getMinBuildHeight(), y1);
            int clampedY2 = Math.min(MC.level.getMaxBuildHeight() - 1, y2);
            if (clampedY1 > clampedY2) return (NativeArray) cx.newArray(thisObj, 0);

            Predicate<BlockState> predicate = st -> st.is(block);
            boolean matchAir = predicate.test(Blocks.AIR.defaultBlockState());
            List<BlockPos> found = new ArrayList<>();
            var chunks = MC.level.getChunkSource();
            BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
            int unloadedChunks = 0;

            outer:
            for (int chunkX = x1 >> 4; chunkX <= x2 >> 4; chunkX++) {
                for (int chunkZ = z1 >> 4; chunkZ <= z2 >> 4; chunkZ++) {
                    LevelChunk chunk = chunks.getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
                    if (chunk == null) {
                        unloadedChunks++;
                        continue;
                    }
                    int secMinX = Math.max(x1, chunkX << 4);
                    int secMaxX = Math.min(x2, (chunkX << 4) + 15);
                    int secMinZ = Math.max(z1, chunkZ << 4);
                    int secMaxZ = Math.min(z2, (chunkZ << 4) + 15);

                    for (int sectionY = clampedY1 >> 4; sectionY <= clampedY2 >> 4; sectionY++) {
                        int yBase = sectionY << 4;
                        LevelChunkSection section = chunk.getSection(chunk.getSectionIndex(yBase));
                        boolean empty = section.hasOnlyAir();
                        if (empty ? !matchAir : !section.maybeHas(predicate)) {
                            continue;
                        }
                        int secMinY = Math.max(clampedY1, yBase);
                        int secMaxY = Math.min(clampedY2, yBase + 15);
                        for (int x = secMinX; x <= secMaxX; x++) {
                            for (int z = secMinZ; z <= secMaxZ; z++) {
                                for (int y = secMinY; y <= secMaxY; y++) {
                                    if (!empty && !predicate.test(section.getBlockState(x & 15, y & 15, z & 15))) {
                                        continue;
                                    }
                                    cursor.set(x, y, z);
                                    found.add(cursor.immutable());
                                    if (found.size() >= maxCount) {
                                        break outer;
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (unloadedChunks > 0) {
                LOGGER.debug("findBlocksInBox skipped {} unloaded chunk(s)", unloadedChunks);
            }
            return toJsBlockList(cx, thisObj, found, false);
        });
    }

    public static Scriptable rayTrace(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        double dist = args.length > 0 ? ((Number) args[0]).doubleValue() : 5.0;
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayerWorld();
            Scriptable res = cx.newObject(thisObj);
            res.put(cx, "type", res, "miss");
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
            requirePlayerWorld();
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
        requirePlayerWorld();
        NativeArray arr = (NativeArray) cx.newArray(scope, 0);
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
            requirePlayerWorld();
            NativeArray arr = (NativeArray) cx.newArray(thisObj, 0);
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
        return ScriptEngine.submitToGameThread(() -> {
            requireWorld();
            return (double) (MC.level.getDayTime() % 24000L);
        });
    }

    public static double getGameTime(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            requireWorld();
            return (double) MC.level.getGameTime();
        });
    }

    public static boolean isDay(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            requireWorld();
            return DayCycle.isDay(MC.level.getDayTime());
        });
    }

    public static boolean isNight(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            requireWorld();
            return !DayCycle.isDay(MC.level.getDayTime());
        });
    }

    public static boolean isSleepTime(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> {
            if (MC.level == null) throw new ApiRead.Unavailable("No world loaded (no_world)");
            return DayCycle.isSleepTime(MC.level.getDayTime(), MC.level.isThundering());
        });
    }

    public static String getTimePhase(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> {
            if (MC.level == null) throw new ApiRead.Unavailable("No world loaded (no_world)");
            return DayCycle.phase(MC.level.getDayTime());
        });
    }

    public static boolean isRaining(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            requireWorld();
            return MC.level.isRaining();
        });
    }

    public static boolean isThundering(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            requireWorld();
            return MC.level.isThundering();
        });
    }

    public static String getDimension(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            requireWorld();
            return MC.level.dimension().location().toString();
        });
    }

    public static String getBiome(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return getBiomeAt(cx, thisObj, args, funObj);
    }

    public static String getBiomeAt(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            BlockPos pos;
            if (args.length >= 3) {
                pos = new BlockPos(((Number) args[0]).intValue(), ((Number) args[1]).intValue(), ((Number) args[2]).intValue());
            } else {
                requirePlayerWorld();
                pos = MC.player.blockPosition();
            }
            requireLoadedChunk(pos.getX(), pos.getY(), pos.getZ());
            return MC.level.getBiome(pos).unwrapKey()
                    .map(k -> k.location().toString())
                    .orElseThrow(() -> new IllegalStateException("Biome unavailable at " + pos.toShortString()));
        });
    }

    public static double getLightLevel(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        return ScriptEngine.submitToGameThread(() -> {
            requireLoadedChunk(x, y, z);
            return (double) MC.level.getMaxLocalRawBrightness(new BlockPos(x, y, z));
        });
    }

    public static Scriptable getSnapshot(Context cx, Scriptable scope, Object[] args, Function fn) {
        return ApiRead.read(cx, () -> {
            if (MC.level == null || MC.player == null) {
                throw new ApiRead.Unavailable("No world or player loaded (no_world)");
            }
            var player = MC.player;
            var level = MC.level;
            long dayTime = level.getDayTime();
            Scriptable snapshot = cx.newObject(scope);
            snapshot.put(cx, "pos", snapshot, snapshotPosition(cx, scope, player.position()));
            snapshot.put(cx, "hp", snapshot, player.getHealth());
            snapshot.put(cx, "hunger", snapshot, player.getFoodData().getFoodLevel());
            snapshot.put(cx, "armor", snapshot, player.getArmorValue());
            int skyLight = level.getBrightness(net.minecraft.world.level.LightLayer.SKY, player.blockPosition());
            int blockLight = level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, player.blockPosition());
            int darkening = DayCycle.skyDarkening(level.dimensionType().timeOfDay(dayTime),
                    level.getRainLevel(1.0f), level.getThunderLevel(1.0f));
            snapshot.put(cx, "lightLevel", snapshot, Math.max(blockLight, skyLight - darkening));
            snapshot.put(cx, "skyLight", snapshot, skyLight);
            snapshot.put(cx, "blockLight", snapshot, blockLight);
            snapshot.put(cx, "skyDarkening", snapshot, darkening);
            snapshot.put(cx, "timeOfDay", snapshot, DayCycle.timeOfDay(dayTime));
            snapshot.put(cx, "phase", snapshot, DayCycle.phase(dayTime));

            NativeArray hostile = (NativeArray) cx.newArray(scope, 0);
            NativeArray passive = (NativeArray) cx.newArray(scope, 0);
            var nearby = level.getEntities(player, player.getBoundingBox().inflate(16),
                    e -> (e instanceof Enemy || e instanceof Mob) && e.isAlive() && player.distanceToSqr(e) <= 256);
            nearby.sort(Comparator.comparingDouble(player::distanceToSqr));
            for (int i = 0; i < Math.min(20, nearby.size()); i++) {
                Entity entity = nearby.get(i);
                Scriptable entry = cx.newObject(scope);
                entry.put(cx, "id", entry, BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
                entry.put(cx, "distance", entry, player.distanceTo(entity));
                NativeArray group = entity instanceof Enemy ? hostile : passive;
                group.put(cx, (int) group.getLength(), group, entry);
            }
            snapshot.put(cx, "hostile", snapshot, hostile);
            snapshot.put(cx, "passive", snapshot, passive);

            List<BlockPos> stations = findMatchingBlocksList(state -> {
                Block block = state.getBlock();
                return block instanceof CraftingTableBlock || block instanceof AbstractFurnaceBlock
                        || block instanceof BedBlock || block instanceof ChestBlock;
            }, 12, 20);
            NativeArray blocks = (NativeArray) cx.newArray(scope, 0);
            for (BlockPos pos : stations) {
                Scriptable entry = cx.newObject(scope);
                entry.put(cx, "id", entry, blockId(level.getBlockState(pos).getBlock()));
                entry.put(cx, "pos", entry, snapshotPosition(cx, scope, Vec3.atLowerCornerOf(pos)));
                blocks.put(cx, (int) blocks.getLength(), blocks, entry);
            }
            snapshot.put(cx, "blocks", snapshot, blocks);

            Map<String, Integer> totals = new TreeMap<>();
            var inventory = player.getInventory();
            for (int i = 0; i < inventory.getContainerSize(); i++) {
                ItemStack stack = inventory.getItem(i);
                if (!stack.isEmpty()) totals.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), stack.getCount(), Integer::sum);
            }
            NativeArray items = (NativeArray) cx.newArray(scope, 0);
            totals.forEach((id, count) -> {
                Scriptable entry = cx.newObject(scope);
                entry.put(cx, "id", entry, id);
                entry.put(cx, "count", entry, count);
                items.put(cx, (int) items.getLength(), items, entry);
            });
            snapshot.put(cx, "inventory", snapshot, items);
            return snapshot;
        });
    }

    private static Scriptable snapshotPosition(Context cx, Scriptable scope, Vec3 pos) {
        Scriptable result = cx.newObject(scope);
        result.put(cx, "x", result, pos.x);
        result.put(cx, "y", result, pos.y);
        result.put(cx, "z", result, pos.z);
        return result;
    }

    public static String getDifficulty(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            requireWorld();
            return MC.level.getDifficulty().getKey();
        });
    }
}
