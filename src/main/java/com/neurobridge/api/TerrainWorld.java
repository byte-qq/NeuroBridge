package com.neurobridge.api;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Set;

/** Samples only loaded client chunks, then ranks sites on the script worker. */
final class TerrainWorld {
    private static final Minecraft MC = Minecraft.getInstance();
    private static final Gson GSON = new Gson();
    private static final int MAX_BLOCKS_PER_TICK = 4096;
    private static final long TARGET_BATCH_NANOS = 2_000_000L;

    private TerrainWorld() {}

    static String scan(TerrainScan.Query query) {
        long start = System.nanoTime();
        Sampler sampler = ScriptEngine.submitToGameThread(() -> {
            if (MC.level == null) throw new ApiFailure("no_world", "Join a world first");
            Sampler first = new Sampler(query, MC.level);
            first.batch();
            return first;
        });
        while (!sampler.complete()) {
            ScriptEngine.waitTicks(1);
            ScriptEngine.submitToGameThread(sampler::batch);
        }
        TerrainScan.Result analysis = TerrainScan.analyze(query, sampler.grid, TerrainWorld::checkCancelled);
        checkCancelled();

        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("dimension", sampler.dimension);
        out.add("origin", GSON.toJsonTree(new int[]{query.x(), query.y(), query.z()}));
        out.addProperty("radius", query.radius());
        out.addProperty("depth", query.depth());
        out.addProperty("step", 1);
        out.add("candidates", GSON.toJsonTree(analysis.candidates()));
        out.add("features", GSON.toJsonTree(analysis.features()));
        out.addProperty("unknown", analysis.unknown());
        if (analysis.unverified() > 0) out.addProperty("unverified", analysis.unverified());
        if (analysis.noSurface() > 0) out.addProperty("noSurface", analysis.noSurface());
        var unloadedChunks = new ArrayList<int[]>(sampler.unloadedChunks.size());
        for (Chunk chunk : sampler.unloadedChunks) unloadedChunks.add(new int[]{chunk.x(), chunk.z()});
        out.add("unloadedChunks", GSON.toJsonTree(unloadedChunks));
        out.addProperty("ticks", sampler.batches);
        out.addProperty("blocksRead", sampler.blocksRead);
        out.addProperty("maxBatchUs", (sampler.maxBatchNanos + 999) / 1000);
        out.addProperty("scanMs", (System.nanoTime() - start) / 1_000_000.0);
        if (query.map()) {
            out.add("palette", GSON.toJsonTree(analysis.palette()));
            out.add("rows", GSON.toJsonTree(analysis.rows()));
        }
        return GSON.toJson(out);
    }

    private static void checkCancelled() {
        if (ScriptEngine.get().isAborted()) throw new ApiFailure("interrupted", "Terrain scan interrupted");
    }

    private record Chunk(int x, int z) {}

    /** A column can span two batches. Its chunk and pending state are rechecked on resume. */
    private static final class Sampler {
        private final TerrainScan.Query query;
        private final ClientLevel level;
        private final String dimension;
        private final int top;
        private final int bottom;
        private final TerrainScan.Column[][] grid;
        private final Set<Chunk> unloadedChunks = new LinkedHashSet<>();
        private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        private int column;
        private int row;
        private int y;
        private boolean vegetation;
        private int blocksRead;
        private int batches;
        private long maxBatchNanos;

        Sampler(TerrainScan.Query query, ClientLevel level) {
            this.query = query;
            this.level = level;
            this.dimension = level.dimension().location().toString();
            this.top = Math.min(query.y(), level.getMaxBuildHeight() - 1);
            this.bottom = Math.max(query.y() - query.depth() + 1, level.getMinBuildHeight());
            this.y = top;
            this.grid = new TerrainScan.Column[query.side()][query.side()];
        }

        boolean complete() { return row == query.side(); }

        void batch() {
            if (MC.level != level) throw new ApiFailure("world_changed", "World changed during terrain scan");
            long start = System.nanoTime();
            int batchFirstBlock = blocksRead;
            int chunkX = Integer.MIN_VALUE, chunkZ = Integer.MIN_VALUE;
            LevelChunk chunk = null;
            do {
                checkCancelled();
                int x = query.worldX(column), z = query.worldZ(row);
                if (x >> 4 != chunkX || z >> 4 != chunkZ) {
                    chunkX = x >> 4;
                    chunkZ = z >> 4;
                    chunk = level.getChunkSource().getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
                }
                if (chunk == null) {
                    unloadedChunks.add(new Chunk(chunkX, chunkZ));
                    finish(TerrainScan.Column.unknown(TerrainScan.Kind.UNLOADED));
                } else if (y < bottom) {
                    finish(TerrainScan.Column.unknown(TerrainScan.Kind.NO_SURFACE));
                } else {
                    sample(chunk, x, z);
                }
            } while (!complete() && blocksRead - batchFirstBlock <= MAX_BLOCKS_PER_TICK - 3
                    && System.nanoTime() - start < TARGET_BATCH_NANOS);
            maxBatchNanos = Math.max(maxBatchNanos, System.nanoTime() - start);
            batches++;
        }

        private void sample(LevelChunk chunk, int x, int z) {
            pos.set(x, y, z);
            if (pending()) {
                finish(TerrainScan.Column.unknown(TerrainScan.Kind.UNVERIFIED));
                return;
            }
            BlockState state = read(chunk);
            if (state.isAir()) {
                y--;
            } else if (state.getFluidState().isEmpty() && BuildApi.isSiteVegetation(state)) {
                vegetation = true;
                y--;
            } else if (state.getFluidState().is(FluidTags.WATER) && state.getCollisionShape(level, pos).isEmpty()) {
                finish(new TerrainScan.Column(TerrainScan.Kind.WATER, y, WorldApi.blockId(state.getBlock()), false));
            } else {
                TerrainScan.Kind kind = support(state) ? checkHeadroom(chunk, x, z) : TerrainScan.Kind.BLOCKED;
                finish(kind == TerrainScan.Kind.UNVERIFIED ? TerrainScan.Column.unknown(kind)
                        : new TerrainScan.Column(kind, y, WorldApi.blockId(state.getBlock()), vegetation));
            }
        }

        private boolean support(BlockState state) {
            return y + 1 < level.getMaxBuildHeight() && state.getFluidState().isEmpty()
                    && !state.is(Blocks.MAGMA_BLOCK) && !state.is(Blocks.CACTUS)
                    && !state.is(Blocks.CAMPFIRE) && !state.is(Blocks.SOUL_CAMPFIRE)
                    && !state.is(BlockTags.LEAVES) && !state.is(BlockTags.LOGS)
                    && state.isFaceSturdy(level, pos, Direction.UP);
        }

        private TerrainScan.Kind checkHeadroom(LevelChunk chunk, int x, int z) {
            for (int dy = 1; dy <= 2 && y + dy < level.getMaxBuildHeight(); dy++) {
                pos.set(x, y + dy, z);
                if (pending()) return TerrainScan.Kind.UNVERIFIED;
                BlockState above = read(chunk);
                if (!above.isAir()) {
                    if (!above.getFluidState().isEmpty() || !BuildApi.isSiteVegetation(above)) {
                        return TerrainScan.Kind.BLOCKED;
                    }
                    vegetation = true;
                }
            }
            return TerrainScan.Kind.DRY;
        }

        private boolean pending() {
            return level.getBlockStatePredictionHandler().serverVerifiedStates.containsKey(pos.asLong());
        }

        private BlockState read(LevelChunk chunk) {
            blocksRead++;
            return chunk.getBlockState(pos);
        }

        private void finish(TerrainScan.Column result) {
            grid[row][column] = result;
            y = top;
            vegetation = false;
            if (++column == query.side()) {
                column = 0;
                row++;
            }
        }
    }
}
