package com.neurobridge.api;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.logging.LogUtils;
import com.neurobridge.mcp.XaeroAreaSearch;
import com.neurobridge.mcp.XaeroMapTools;
import com.neurobridge.script.ScriptEngine;
import dev.latvian.mods.rhino.Context;
import dev.latvian.mods.rhino.Function;
import dev.latvian.mods.rhino.NativeArray;
import dev.latvian.mods.rhino.Scriptable;
import dev.latvian.mods.rhino.Undefined;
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
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * World, block, entity, raycast, and time/environment JS API ("mc.world").
 */
@SuppressWarnings("unused")
public final class WorldApi {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Minecraft MC = Minecraft.getInstance();
    private static final Gson GSON = new Gson();
    private static final int MAX_RADIUS = 96;
    private static final int MAX_RESULTS = 5000;
    private static final long MAX_SCAN_BLOCKS = 300_000L;
    private static final long MAX_BOX_VOLUME = 100_000L;

    public static final List<String> FUNCTIONS = Arrays.asList(
            "getBlock", "getBlockInfo", "getBlockState", "isBlock", "isBlockByTag",
            "findBlocks", "findBlocksByTag", "findBlocksInBox", "findBeds", "findContainers",
            "isSafeStand",
            "rayTrace", "raycast360", "facingBlock", "facingEntity", "mapLayers", "findMapSpots",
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
            throw new ApiFailure("no_world", "No world loaded");
        }
    }

    private static void requirePlayerWorld() {
        if (MC.level == null || MC.player == null) {
            throw new ApiFailure("no_world", "No world or player loaded");
        }
    }

    private static void requireLoadedChunk(int x, int y, int z) {
        requireWorld();
        if (MC.level.getChunkSource().getChunk(x >> 4, z >> 4, ChunkStatus.FULL, false) == null) {
            throw new ApiFailure("chunk_not_loaded", String.format(Locale.ROOT,
                    "Chunk not loaded at %d, %d, %d", x, y, z));
        }
    }

    private static Block resolveRegisteredBlock(String rawId) {
        if (rawId == null || rawId.isBlank()) {
            throw new ApiFailure("unknown_id", "Unknown block id: <empty>");
        }
        ResourceLocation id = ResourceLocation.tryParse(normalizeBlockFilter(rawId));
        Block block = id == null ? null : BuiltInRegistries.BLOCK.getOptional(id).orElse(null);
        if (block == null) {
            throw new ApiFailure("unknown_id", "Unknown block id: " + rawId);
        }
        return block;
    }

    private static TagKey<Block> resolveBlockTag(String rawTag) {
        if (rawTag == null || rawTag.isBlank()) {
            throw new ApiFailure("unknown_id", "Unknown block tag: <empty>");
        }
        String tagStr = rawTag.replace("#", "").trim().toLowerCase(Locale.ROOT);
        ResourceLocation rl = ResourceLocation.tryParse(tagStr.contains(":") ? tagStr : ("minecraft:" + tagStr));
        if (rl == null) {
            throw new ApiFailure("unknown_id", "Invalid block tag: " + rawTag);
        }
        TagKey<Block> tag = TagKey.create(net.minecraft.core.registries.Registries.BLOCK, rl);
        if (BuiltInRegistries.BLOCK.getTag(tag).map(set -> set.size() == 0).orElse(true)) {
            throw new ApiFailure("unknown_id", "Unknown block tag: " + rawTag);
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
        List<BlockPos> ordered = NearestResults.ordered(matches, nearestFirst, effectiveMax);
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
     * Returns an error result for an unknown block id or missing world.
     * Returns {@code {blocks, truncated, effectiveRadius, radiusTruncated, scanLimitHit, unloadedChunks}}.
     */
    public static Scriptable findBlocks(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        List<String> rawIds = new ArrayList<>();
        if (args[0] instanceof NativeArray array) {
            for (int i = 0; i < array.getLength(); i++) rawIds.add(cx.toString(array.get(i, cx)));
        } else rawIds.add(cx.toString(args[0]));
        List<String> ids = BlockIds.parse(rawIds);
        if (ids.isEmpty()) throw new ApiFailure("invalid_argument", "Expected a block id");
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
     * Returns an error result for an unknown/invalid tag or missing world.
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
            throw new ApiFailure("invalid_argument", String.format(Locale.ROOT,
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

    public static Scriptable mapLayers(Context cx, Scriptable scope, Object[] args, Function fn) {
        if (args.length < 2) throw new ApiFailure("invalid_argument", "Expected x and z");
        int x = mapInteger(args[0], "x", 30_000_000);
        int z = mapInteger(args[1], "z", 30_000_000);
        Integer caveTopY = args.length > 2 && args[2] != null && !Undefined.isUndefined(args[2])
                ? mapInteger(args[2], "caveTopY", Integer.MAX_VALUE) : null;
        return (Scriptable) ApiRead.toJs(cx, scope, GSON.toJsonTree(XaeroMapTools.column(x, z, caveTopY)));
    }

    public static Scriptable findMapSpots(Context cx, Scriptable scope, Object[] args, Function fn) {
        Scriptable options = mapObject(args.length == 0 ? null : args[0], "options");
        Integer x = mapOption(cx, options, "x", -30_000_000, 30_000_000, null);
        Integer z = mapOption(cx, options, "z", -30_000_000, 30_000_000, null);
        if ((x == null) != (z == null)) throw new ApiFailure("invalid_argument", "Provide both x and z, or neither");
        int radius = mapOption(cx, options, "radius", 1, 96, 32);
        int limit = mapOption(cx, options, "limit", 1, 8, 3);
        Integer layer = mapOption(cx, options, "caveTopY", -2048, 2047, null);

        List<XaeroAreaSearch.At> at = new ArrayList<>();
        for (Object value : mapList(cx, options.get(cx, "at", options), "at", 24)) {
            Scriptable clause = mapObject(value, "at entry");
            int dx = mapOption(cx, clause, "dx", -16, 16, 0);
            int dy = mapOption(cx, clause, "dy", -16, 16, 0);
            int dz = mapOption(cx, clause, "dz", -16, 16, 0);
            Object include = clause.get(cx, "is", clause);
            Object exclude = clause.get(cx, "isNot", clause);
            if (mapAbsent(include) == mapAbsent(exclude)) {
                throw new ApiFailure("invalid_argument", "Each at entry needs exactly one of is or isNot");
            }
            at.add(new XaeroAreaSearch.At(dx, dy, dz, mapIds(cx, mapAbsent(include) ? exclude : include),
                    !mapAbsent(exclude)));
        }

        List<XaeroAreaSearch.Near> near = new ArrayList<>();
        for (Object value : mapList(cx, options.get(cx, "near", options), "near", 4)) {
            Scriptable clause = mapObject(value, "near entry");
            int distance = mapOption(cx, clause, "radius", 0, 16, 4);
            int diameter = 2 * distance + 1;
            int min = mapOption(cx, clause, "min", 1, diameter * diameter, 1);
            near.add(new XaeroAreaSearch.Near(distance, min, mapIds(cx, clause.get(cx, "is", clause))));
        }
        if (at.isEmpty() && near.isEmpty()) throw new ApiFailure("invalid_argument", "Provide at or near conditions");
        var query = new XaeroAreaSearch.Query(x, z, radius, layer, limit, at, near);
        return (Scriptable) ApiRead.toJs(cx, scope, GSON.toJsonTree(XaeroAreaSearch.find(query)));
    }

    private static Scriptable mapObject(Object value, String name) {
        if (value instanceof Scriptable object && "Object".equals(object.getClassName())) return object;
        throw new ApiFailure("invalid_argument", name + " must be an object");
    }

    private static boolean mapAbsent(Object value) {
        return value == null || value == Scriptable.NOT_FOUND || Undefined.isUndefined(value);
    }

    private static Integer mapOption(Context cx, Scriptable object, String name, int min, int max, Integer fallback) {
        Object value = object.get(cx, name, object);
        if (mapAbsent(value)) return fallback;
        int result = mapInteger(value, name, Math.max(Math.abs(min), Math.abs(max)));
        if (result >= min && result <= max) return result;
        throw new ApiFailure("invalid_argument", name + " must be between " + min + " and " + max);
    }

    private static List<Object> mapList(Context cx, Object value, String name, int max) {
        if (mapAbsent(value)) return List.of();
        if (!(value instanceof NativeArray array) || array.getLength() > max) {
            throw new ApiFailure("invalid_argument", name + " must be an array of up to " + max + " entries");
        }
        List<Object> items = new ArrayList<>();
        for (int i = 0; i < array.getLength(); i++) items.add(array.get(cx, i, array));
        return items;
    }

    private static Set<String> mapIds(Context cx, Object value) {
        List<Object> input = value instanceof CharSequence ? List.of(value) : mapList(cx, value, "block IDs", 16);
        if (input.isEmpty()) throw new ApiFailure("invalid_argument", "Expected one or more block IDs");
        Set<String> ids = new HashSet<>();
        for (Object element : input) {
            if (!(element instanceof CharSequence id) || id.toString().isBlank() || id.length() > 256) {
                throw new ApiFailure("invalid_argument", "Each block ID must be a nonempty string of up to 256 characters");
            }
            String normalized = normalizeBlockFilter(id.toString());
            if (ResourceLocation.tryParse(normalized) == null || normalized.endsWith(":")) {
                throw new ApiFailure("invalid_argument", "Invalid block ID: " + id);
            }
            ids.add(normalized);
        }
        return ids;
    }

    private static int mapInteger(Object value, String name, int max) {
        if (value instanceof Number number) {
            double n = number.doubleValue();
            if (n >= -max && n <= max && n == Math.rint(n)) return (int) n;
        }
        throw new ApiFailure("invalid_argument", name + " must be an integer in range");
    }

    public static Scriptable raycast360(Context cx, Scriptable scope, Object[] args, Function fn) {
        double range = RaycastScan.DEFAULT_RANGE;
        boolean rangeSpecified = false;
        int layers = RaycastScan.DEFAULT_LAYERS;
        int sector = -1;
        String mode = "compact";
        if (args.length > 0 && args[0] != null && !Undefined.isUndefined(args[0])) {
            if (!(args[0] instanceof Scriptable options) || !"Object".equals(options.getClassName())) {
                throw new ApiFailure("invalid_argument", "Expected raycast360 options object");
            }
            Object value = options.get(cx, "range", options);
            if (value != Scriptable.NOT_FOUND && !Undefined.isUndefined(value)) {
                if (!(value instanceof Number number) || !(number.doubleValue() >= 1 && number.doubleValue() <= RaycastScan.MAX_RANGE)) {
                    throw new ApiFailure("invalid_argument", "range must be from 1 to " + RaycastScan.MAX_RANGE);
                }
                range = number.doubleValue();
                rangeSpecified = true;
            }
            value = options.get(cx, "layers", options);
            if (value != Scriptable.NOT_FOUND && !Undefined.isUndefined(value)) {
                if (!(value instanceof Number number) || (number.doubleValue() != 2 && number.doubleValue() != 5)) {
                    throw new ApiFailure("invalid_argument", "layers must be 2 or 5");
                }
                layers = number.intValue();
            }
            value = options.get(cx, "sector", options);
            if (value != Scriptable.NOT_FOUND && !Undefined.isUndefined(value)) {
                if (!(value instanceof CharSequence name)) throw new ApiFailure("invalid_argument", "sector must be a direction");
                sector = RaycastScan.sector(name.toString());
            }
            value = options.get(cx, "mode", options);
            if (value != Scriptable.NOT_FOUND && !Undefined.isUndefined(value)) {
                mode = value instanceof CharSequence name ? name.toString() : "";
                if (!mode.equals("compact") && !mode.equals("geometry") && !mode.equals("scene")) {
                    throw new ApiFailure("invalid_argument", "mode must be compact, geometry or scene");
                }
            }
        }
        if (!mode.equals("compact") && sector >= 0) {
            throw new ApiFailure("invalid_argument", mode + " mode scans the full circle; omit sector");
        }
        boolean scene = mode.equals("scene");
        if (scene && !rangeSpecified) range = RaycastScene.DEFAULT_RANGE;
        var query = new RaycastScan.Query(range, layers, sector, mode.equals("geometry"));
        var snapshot = ApiRead.read(cx, () -> {
            requirePlayerWorld();
            var level = MC.level;
            var player = MC.player;
            var chunks = level.getChunkSource();
            Vec3 eye = player.getEyePosition();
            double[] origin = {RaycastScan.round(eye.x), RaycastScan.round(eye.y), RaycastScan.round(eye.z)};
            java.util.function.Function<BlockPos, BlockState> loadedState = pos -> {
                var chunk = chunks.getChunk(pos.getX() >> 4, pos.getZ() >> 4, ChunkStatus.FULL, false);
                return chunk == null ? null : chunk.getBlockState(pos);
            };
            java.util.function.Function<RaycastScan.Ray, RaycastScan.Sample> cast =
                    ray -> RaycastWorld.cast(level, player, eye, query.range(), ray, loadedState);
            return scene
                    ? RaycastScene.scan(query.range(), query.layers(), origin, player.getYRot(), cast,
                            () -> RaycastWorld.visibleEntities(level, player, eye, query.range(), loadedState))
                    : RaycastScan.scan(query, origin, player.getYRot(), cast);
        });
        return (Scriptable) ApiRead.toJs(cx, scope, GSON.toJsonTree(snapshot));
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
            if (MC.level == null) throw new ApiFailure("no_world", "No world loaded");
            return DayCycle.isSleepTime(MC.level.getDayTime(), MC.level.isThundering());
        });
    }

    public static String getTimePhase(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ApiRead.read(cx, () -> {
            if (MC.level == null) throw new ApiFailure("no_world", "No world loaded");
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
        return (Scriptable) ApiRead.toJs(cx, scope, ApiRead.read(cx, () -> captureSnapshot(20, true)));
    }

    public static JsonObject snapshotForMcp() {
        return ScriptEngine.submitToGameThread(() -> SnapshotPayload.world(captureSnapshot(Integer.MAX_VALUE, true)));
    }

    public static JsonObject agentStatusForMcp(java.util.function.Supplier<JsonObject> combat) {
        return ScriptEngine.submitToGameThread(() -> SnapshotPayload.agent(
                captureSnapshot(Integer.MAX_VALUE, false), combat.get()));
    }

    private static JsonObject captureSnapshot(int mobLimit, boolean includeStations) {
        if (MC.level == null || MC.player == null) {
            throw new ApiFailure("no_world", "No world or player loaded");
        }
        var player = MC.player;
        var level = MC.level;
        long dayTime = level.getDayTime();
        JsonObject snapshot = new JsonObject();
        snapshot.add("pos", snapshotPosition(player.position()));
        snapshot.addProperty("hp", player.getHealth());
        snapshot.addProperty("hunger", player.getFoodData().getFoodLevel());
        snapshot.addProperty("armor", player.getArmorValue());
        int skyLight = level.getBrightness(net.minecraft.world.level.LightLayer.SKY, player.blockPosition());
        int blockLight = level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, player.blockPosition());
        int darkening = DayCycle.skyDarkening(level.dimensionType().timeOfDay(dayTime),
                level.getRainLevel(1.0f), level.getThunderLevel(1.0f));
        snapshot.addProperty("lightLevel", Math.max(blockLight, skyLight - darkening));
        snapshot.addProperty("skyLight", skyLight);
        snapshot.addProperty("blockLight", blockLight);
        snapshot.addProperty("skyDarkening", darkening);
        snapshot.addProperty("timeOfDay", DayCycle.timeOfDay(dayTime));
        snapshot.addProperty("phase", DayCycle.phase(dayTime));

        JsonArray hostile = new JsonArray();
        JsonArray passive = new JsonArray();
        var nearby = level.getEntities(player, player.getBoundingBox().inflate(16),
                e -> (e instanceof Enemy || e instanceof Mob) && e.isAlive() && player.distanceToSqr(e) <= 256);
        nearby.sort(Comparator.comparingDouble(player::distanceToSqr));
        for (int i = 0; i < Math.min(mobLimit, nearby.size()); i++) {
            Entity entity = nearby.get(i);
            JsonObject entry = new JsonObject();
            entry.addProperty("id", BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
            entry.addProperty("distance", player.distanceTo(entity));
            JsonArray group = entity instanceof Enemy ? hostile : passive;
            group.add(entry);
        }
        snapshot.add("hostile", hostile);
        snapshot.add("passive", passive);

        List<BlockPos> stations = includeStations ? findMatchingBlocksList(state -> {
            Block block = state.getBlock();
            return block instanceof CraftingTableBlock || block instanceof AbstractFurnaceBlock
                    || block instanceof BedBlock || block instanceof ChestBlock;
        }, 12, 20) : List.of();
        JsonArray blocks = new JsonArray();
        for (BlockPos pos : stations) {
            JsonObject entry = new JsonObject();
            entry.addProperty("id", blockId(level.getBlockState(pos).getBlock()));
            entry.add("pos", snapshotPosition(Vec3.atLowerCornerOf(pos)));
            blocks.add(entry);
        }
        snapshot.add("blocks", blocks);

        Map<String, Integer> totals = new TreeMap<>();
        var inventory = player.getInventory();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (!stack.isEmpty()) totals.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), stack.getCount(), Integer::sum);
        }
        JsonArray items = new JsonArray();
        totals.forEach((id, count) -> {
            JsonObject entry = new JsonObject();
            entry.addProperty("id", id);
            entry.addProperty("count", count);
            items.add(entry);
        });
        snapshot.add("inventory", items);
        return snapshot;
    }

    private static JsonObject snapshotPosition(Vec3 pos) {
        JsonObject result = new JsonObject();
        result.addProperty("x", pos.x);
        result.addProperty("y", pos.y);
        result.addProperty("z", pos.z);
        return result;
    }

    public static String getDifficulty(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            requireWorld();
            return MC.level.getDifficulty().getKey();
        });
    }
}
