package com.neurobridge.api;

import com.neurobridge.script.ScriptUndefined;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * Pure validation and shared chunk/section traversal for {@code WorldApi.findBlocksInBox}
 * and {@code WorldApi.scanBox}. Free of Minecraft classes so unit tests run standalone.
 */
public final class BoxScan {
    public static final int MAX_VOLUME = 100_000;
    public static final int DEFAULT_LIMIT = 3;
    public static final int MAX_LIMIT = 24;
    public static final int MAX_LEGACY_RESULTS = 5_000;

    public record Request(String id, int minX, int minY, int minZ, int maxX, int maxY, int maxZ, int limit) {}

    public record TraversalResult(long count, List<int[]> sample, boolean truncated, boolean complete,
                                  int unloadedChunks) {}

    public interface SectionView<S> {
        boolean hasOnlyAir();
        boolean maybeHas(Predicate<S> predicate);
        S getBlockState(int localX, int localY, int localZ);
    }

    public interface ChunkView<S> {
        boolean isChunkLoaded(int chunkX, int chunkZ);
        SectionView<S> section(int chunkX, int chunkZ, int sectionY);
    }

    private BoxScan() {}

    public static Request parseScanBox(Object[] args) {
        if (args == null || (args.length != 7 && args.length != 8)) {
            throw new ApiFailure("invalid_argument", "Expected block id, 6 box coordinates, and optional limit (1-24)");
        }
        if (!(args[0] instanceof CharSequence rawId)) {
            throw new ApiFailure("invalid_argument", "Expected a single block id string");
        }
        String trimmed = rawId.toString().trim();
        if (trimmed.isEmpty() || trimmed.indexOf(',') >= 0) {
            throw new ApiFailure("invalid_argument", "Box mode requires exactly one non-empty block id");
        }
        String normalized = BlockIds.normalize(trimmed);
        if (normalized.endsWith(":")) {
            throw new ApiFailure("invalid_argument", "Invalid block id: " + trimmed);
        }

        int bound = RegionBounds.MAX_HORIZONTAL;
        int x1 = exactCoord(args[1], bound);
        int y1 = exactCoord(args[2], bound);
        int z1 = exactCoord(args[3], bound);
        int x2 = exactCoord(args[4], bound);
        int y2 = exactCoord(args[5], bound);
        int z2 = exactCoord(args[6], bound);

        int minX = Math.min(x1, x2);
        int minY = Math.min(y1, y2);
        int minZ = Math.min(z1, z2);
        int maxX = Math.max(x1, x2);
        int maxY = Math.max(y1, y2);
        int maxZ = Math.max(z1, z2);

        validateVolume(minX, minY, minZ, maxX, maxY, maxZ);

        int limit = DEFAULT_LIMIT;
        if (args.length == 8 && args[7] != null && args[7] != ScriptUndefined.VALUE) {
            try {
                limit = RegionBounds.exactInt(args[7], 1, MAX_LIMIT, "limit must be an integer from 1 to " + MAX_LIMIT);
            } catch (IllegalArgumentException e) {
                throw new ApiFailure("invalid_argument", e.getMessage());
            }
        }
        return new Request(normalized, minX, minY, minZ, maxX, maxY, maxZ, limit);
    }

    private static int exactCoord(Object value, int bound) {
        try {
            return RegionBounds.exactInt(value, -bound, bound,
                    "Box coordinates must be integers within [-" + bound + ", " + bound + "]");
        } catch (IllegalArgumentException e) {
            throw new ApiFailure("invalid_argument", e.getMessage());
        }
    }

    public static int validateVolume(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        int[] ordered = {minX, minY, minZ, maxX, maxY, maxZ};
        try {
            return RegionBounds.validateCellBudget(ordered, MAX_VOLUME);
        } catch (IllegalArgumentException e) {
            long dx = (long) maxX - (long) minX + 1L;
            long dy = (long) maxY - (long) minY + 1L;
            long dz = (long) maxZ - (long) minZ + 1L;
            throw new ApiFailure("invalid_argument", String.format(Locale.ROOT,
                    "Box too large (%dx%dx%d): exceeds max volume of %d blocks",
                    dx, dy, dz, MAX_VOLUME));
        }
    }

    public static void requireBuildHeight(int minY, int maxY, int minBuildHeight, int maxBuildHeightExclusive) {
        if (minY < minBuildHeight || maxY >= maxBuildHeightExclusive) {
            throw new ApiFailure("out_of_bounds", String.format(Locale.ROOT,
                    "Box Y range [%d, %d] is outside build height [%d, %d]",
                    minY, maxY, minBuildHeight, maxBuildHeightExclusive - 1));
        }
    }

    /**
     * Single-pass traversal over already-loaded chunks only. Never loads chunks.
     * When {@code matchesAnyAir} is true, sections reporting {@code hasOnlyAir()} are still
     * checked with {@code maybeHas} and per-cell predicate testing so {@code minecraft:air},
     * {@code minecraft:cave_air}, and {@code minecraft:void_air} are never conflated.
     */
    public static <S> TraversalResult traverse(
            int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
            boolean matchesAnyAir, Predicate<S> predicate,
            int sampleLimit, boolean stopAtSample,
            ChunkView<S> view, Runnable checkCancelled) {
        List<int[]> sample = new ArrayList<>(Math.min(Math.max(sampleLimit, 0), MAX_LIMIT));
        long count = 0L;
        long scanned = 0L;
        int unloadedChunks = 0;

        for (int chunkX = minX >> 4; chunkX <= maxX >> 4; chunkX++) {
            for (int chunkZ = minZ >> 4; chunkZ <= maxZ >> 4; chunkZ++) {
                checkCancelled.run();
                if (!view.isChunkLoaded(chunkX, chunkZ)) {
                    unloadedChunks++;
                    continue;
                }
                int secMinX = Math.max(minX, chunkX << 4);
                int secMaxX = Math.min(maxX, (chunkX << 4) + 15);
                int secMinZ = Math.max(minZ, chunkZ << 4);
                int secMaxZ = Math.min(maxZ, (chunkZ << 4) + 15);

                for (int sectionY = minY >> 4; sectionY <= maxY >> 4; sectionY++) {
                    SectionView<S> section = view.section(chunkX, chunkZ, sectionY);
                    if (section == null) continue;
                    if (section.hasOnlyAir() && !matchesAnyAir) continue;
                    if (!section.maybeHas(predicate)) continue;

                    int yBase = sectionY << 4;
                    int secMinY = Math.max(minY, yBase);
                    int secMaxY = Math.min(maxY, yBase + 15);
                    for (int x = secMinX; x <= secMaxX; x++) {
                        for (int z = secMinZ; z <= secMaxZ; z++) {
                            for (int y = secMinY; y <= secMaxY; y++) {
                                if ((scanned & 1023L) == 0L) checkCancelled.run();
                                scanned++;
                                if (!predicate.test(section.getBlockState(x & 15, y & 15, z & 15))) {
                                    continue;
                                }
                                count++;
                                if (sample.size() < sampleLimit) {
                                    sample.add(new int[]{x, y, z});
                                    if (stopAtSample && sample.size() >= sampleLimit) {
                                        return new TraversalResult(count, sample, count > sample.size(),
                                                unloadedChunks == 0, unloadedChunks);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return new TraversalResult(count, sample, count > sample.size(), unloadedChunks == 0, unloadedChunks);
    }
}
