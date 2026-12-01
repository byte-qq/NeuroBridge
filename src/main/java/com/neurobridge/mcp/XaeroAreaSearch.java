package com.neurobridge.mcp;

import com.neurobridge.api.ApiFailure;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/** Evaluates block conditions at and around points on one saved map layer. */
public final class XaeroAreaSearch {
    private static final int READ_BATCH = 2048;

    private XaeroAreaSearch() {}

    public record At(int dx, int dy, int dz, Set<String> blocks, boolean exclude) {
        Spot position(Spot anchor) {
            return new Spot(anchor.x() + dx, anchor.y() + dy, anchor.z() + dz);
        }

        boolean matches(String block) {
            return block != null && blocks.contains(block) != exclude;
        }
    }

    public record Near(int radius, int min, Set<String> blocks) {}
    public record Query(Integer x, Integer z, int radius, Integer caveTopY, int limit, List<At> at, List<Near> near) {}
    public record Spot(int x, int y, int z) {}
    public record Result(int mappedColumns, List<Spot> matches) {}

    public static Result find(Query query) {
        LocalWorldMemory world = XaeroMapTools.current();
        int x = query.x() == null ? world.position().getX() : query.x();
        int z = query.z() == null ? world.position().getZ() : query.z();
        int margin = query.near().stream().mapToInt(Near::radius).max().orElse(0);
        try {
            var area = XaeroCache.area(XaeroMapTools.cache(world), x, z, query.radius() + margin, query.caveTopY());
            return search(query, x, z, area, new BlockReader(world)::read);
        } catch (IOException error) {
            throw LocalWorldMemory.failure("Xaero World Map cache", error);
        }
    }

    static Result search(Query query, int x, int z, XaeroCache.Area area,
                         Function<List<Spot>, Map<Spot, String>> read) {
        List<Spot> candidates = new ArrayList<>();
        int radius = query.radius();
        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                if (dx * dx + dz * dz > radius * radius) continue;
                int y = area.height(x + dx, z + dz);
                if (y != XaeroCache.NO_HEIGHT) candidates.add(new Spot(x + dx, y, z + dz));
            }
        }
        int mappedColumns = candidates.size();
        if (!candidates.isEmpty() && !query.near().isEmpty()) {
            Map<Spot, String> blocks = readLayer(area, read);
            for (Near rule : query.near()) {
                var counts = new AreaCounts(area, blocks, rule.blocks());
                candidates.removeIf(pos -> counts.near(pos, rule.radius()) < rule.min());
            }
        }
        candidates.sort(Comparator.comparingInt(pos -> {
            int dx = pos.x() - x;
            int dz = pos.z() - z;
            return dx * dx + dz * dz;
        }));

        List<Spot> matches = new ArrayList<>();
        int batch = READ_BATCH / Math.max(1, query.at().size());
        for (int start = 0; start < candidates.size() && matches.size() < query.limit(); start += batch) {
            checkInterrupted();
            var slice = candidates.subList(start, Math.min(start + batch, candidates.size()));
            Map<Spot, String> blocks = Map.of();
            if (!query.at().isEmpty()) {
                Set<Spot> positions = new HashSet<>();
                for (Spot anchor : slice) {
                    for (At rule : query.at()) positions.add(rule.position(anchor));
                }
                blocks = read.apply(new ArrayList<>(positions));
            }
            for (Spot anchor : slice) {
                if (matchesAt(anchor, query.at(), blocks)) {
                    matches.add(anchor);
                    if (matches.size() == query.limit()) break;
                }
            }
        }
        return new Result(mappedColumns, matches);
    }

    private static boolean matchesAt(Spot anchor, List<At> rules, Map<Spot, String> blocks) {
        for (At rule : rules) {
            if (!rule.matches(blocks.get(rule.position(anchor)))) return false;
        }
        return true;
    }

    private static Map<Spot, String> readLayer(XaeroCache.Area area,
                                                   Function<List<Spot>, Map<Spot, String>> read) {
        List<Spot> positions = new ArrayList<>();
        for (int z = area.minZ(); z < area.minZ() + area.width(); z++) {
            for (int x = area.minX(); x < area.minX() + area.width(); x++) {
                int y = area.height(x, z);
                if (y != XaeroCache.NO_HEIGHT) positions.add(new Spot(x, y, z));
            }
        }
        Map<Spot, String> blocks = new HashMap<>();
        for (int start = 0; start < positions.size(); start += READ_BATCH) {
            checkInterrupted();
            blocks.putAll(read.apply(positions.subList(start, Math.min(start + READ_BATCH, positions.size()))));
        }
        return blocks;
    }

    /** Prefix sums let each square neighborhood use four lookups, regardless of radius. */
    private static final class AreaCounts {
        private final XaeroCache.Area area;
        private final int[][] prefix;

        AreaCounts(XaeroCache.Area area, Map<Spot, String> blocks, Set<String> ids) {
            this.area = area;
            int width = area.width();
            prefix = new int[width + 1][width + 1];
            for (int dz = 0; dz < width; dz++) {
                int line = 0;
                for (int dx = 0; dx < width; dx++) {
                    int x = area.minX() + dx;
                    int z = area.minZ() + dz;
                    int y = area.height(x, z);
                    String block = y == XaeroCache.NO_HEIGHT ? null : blocks.get(new Spot(x, y, z));
                    if (block != null && ids.contains(block)) line++;
                    prefix[dz + 1][dx + 1] = prefix[dz][dx + 1] + line;
                }
            }
        }

        int near(Spot pos, int radius) {
            int x = pos.x() - area.minX();
            int z = pos.z() - area.minZ();
            int left = x - radius;
            int right = x + radius + 1;
            int top = z - radius;
            int bottom = z + radius + 1;
            return prefix[bottom][right] - prefix[bottom][left] - prefix[top][right] + prefix[top][left];
        }
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) throw new ApiFailure("interrupted", "Map search interrupted");
    }

    private static final class BlockReader {
        private final LocalWorldMemory world;
        private final Path folder;
        private final Map<Path, Boolean> storedRegions = new HashMap<>();
        private final Map<ChunkPos, Optional<XaeroMapTools.SavedChunk>> saved = new HashMap<>();

        BlockReader(LocalWorldMemory world) {
            this.world = world;
            folder = XaeroMapTools.regionFolder(world);
        }

        Map<Spot, String> read(List<Spot> positions) {
            Map<ChunkPos, List<Spot>> chunks = new HashMap<>();
            for (Spot pos : positions) {
                chunks.computeIfAbsent(new ChunkPos(pos.x() >> 4, pos.z() >> 4), ignored -> new ArrayList<>()).add(pos);
            }
            Set<ChunkPos> onDisk = new HashSet<>();
            for (ChunkPos chunk : chunks.keySet()) {
                if (!saved.containsKey(chunk)
                        && storedRegions.computeIfAbsent(XaeroMapTools.regionFile(folder, chunk), Files::isRegularFile)) {
                    onDisk.add(chunk);
                }
            }

            Map<Spot, String> found = new HashMap<>();
            Map<ChunkPos, CompletableFuture<Optional<CompoundTag>>> pending = new HashMap<>();
            Map<ChunkPos, List<Spot>> unloaded = world.onServer(() -> {
                var level = world.server().getLevel(world.dimension());
                if (level == null) throw new ApiFailure("no_world", "The map dimension is unavailable");
                var source = level.getChunkSource();
                Map<ChunkPos, List<Spot>> disk = new HashMap<>();
                chunks.forEach((key, points) -> {
                    var chunk = source.getChunkNow(key.x, key.z);
                    if (chunk != null) {
                        for (Spot pos : points) {
                            if (!level.isOutsideBuildHeight(pos.y())) {
                                found.put(pos, XaeroMapTools.blockId(chunk.getBlockState(new BlockPos(pos.x(), pos.y(), pos.z()))));
                            }
                        }
                    } else {
                        var inHeight = points.stream().filter(pos -> !level.isOutsideBuildHeight(pos.y())).toList();
                        if (!inHeight.isEmpty()) {
                            disk.put(key, inHeight);
                            if (onDisk.contains(key)) pending.put(key, source.chunkMap.read(key));
                        }
                    }
                });
                return disk;
            });

            for (var entry : unloaded.entrySet()) {
                ChunkPos key = entry.getKey();
                var future = pending.get(key);
                if (future != null) {
                    saved.put(key, XaeroMapTools.await(future).map(nbt -> new XaeroMapTools.SavedChunk(nbt, key)));
                }
                var chunk = saved.getOrDefault(key, Optional.empty());
                if (chunk.isEmpty()) continue;
                for (Spot pos : entry.getValue()) {
                    String block = chunk.get().block(new BlockPos(pos.x(), pos.y(), pos.z()));
                    if (block != null) found.put(pos, block);
                }
            }
            return found;
        }
    }
}
