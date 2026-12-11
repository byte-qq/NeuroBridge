package com.neurobridge.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.neurobridge.api.ApiFailure;
import com.neurobridge.mcp.StorageIndex.Entry;
import com.neurobridge.mcp.StorageIndex.Observation;
import com.neurobridge.mcp.StorageIndex.Spot;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraftforge.items.IItemHandler;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class StorageMemory {
    private static final String FILE = "neurobridge-storage.json";
    private static final int CHUNK_BATCH = 8;
    private static final int CONTAINER_BATCH = 24;
    private static final int MAX_SCAN_SPOTS = StorageIndex.MAX_CONTAINERS * 2;
    private static final ResourceLocation MINECOLONIES_RACK = new ResourceLocation("minecolonies", "blockminecoloniesrack");

    private StorageMemory() {}

    record Scan(boolean ok, int indexed, int found, int refreshed, int unloadedChunks, boolean full) {}
    record Match(String dimension, int x, int y, int z, int count, boolean fresh, long checkedAt) {}
    record Search(boolean ok, String item, int indexed, int refreshed, int unverified, int more, List<Match> matches) {}
    record ItemMatches(String item, String reason, int more, List<Match> matches) {}
    record BatchSearch(boolean ok, int indexed, int refreshed, int unverified, List<ItemMatches> results) {}

    record CompactContainer(String dimension, List<Integer> pos, boolean fresh, Map<String, Integer> items) {}
    record CompactSearch(boolean ok, int indexed, int refreshed, int unverified,
                         List<CompactContainer> containers, List<String> missingFromIndex, List<String> unknownItems,
                         Map<String, Integer> more) {}

    private record Chunk(int x, int z) {}
    private record Discovery(List<Spot> spots, int unloaded, boolean truncated) {}
    private record ItemQuery(String id, boolean known) {}

    static Scan scan(JsonObject args) {
        int radius = radius(args);
        return scan(LocalWorldMemory.current(), radius);
    }

    private static synchronized Scan scan(LocalWorldMemory world, int radius) {
        Path file = world.root().resolve(FILE);
        try {
            Map<Spot, Entry> previous = StorageIndex.read(file);
            Map<Spot, Entry> next = new LinkedHashMap<>(previous);
            Discovery discovery = discover(world, radius);
            Set<Spot> targets = new LinkedHashSet<>();
            String dimension = world.dimension().location().toString();
            for (Entry entry : previous.values()) {
                if (withinScan(entry.spot(), dimension, world.position(), radius)
                        || entry.other() != null && withinScan(entry.other(), dimension, world.position(), radius)) {
                    targets.add(entry.spot());
                    if (entry.other() != null) targets.add(entry.other());
                }
            }
            targets.addAll(discovery.spots());
            List<Observation> observations = observe(world, List.copyOf(targets));
            Set<Spot> fresh = new HashSet<>();
            Set<Spot> found = new HashSet<>();
            // Free confirmed stale slots before evaluating capacity for any discoveries.
            for (Observation observation : observations) {
                if (observation.missing()) StorageIndex.apply(next, fresh, observation);
            }
            boolean full = discovery.truncated();
            for (Observation observation : observations) {
                Entry entry = observation.entry();
                if (entry != null) {
                    found.add(entry.spot());
                    if (!fits(next, entry)) {
                        full = true;
                        continue;
                    }
                    StorageIndex.apply(next, fresh, observation);
                }
            }
            if (!next.equals(previous)) StorageIndex.write(file, next);
            return new Scan(true, next.size(), found.size(), fresh.size(), discovery.unloaded(), full);
        } catch (IOException e) {
            throw LocalWorldMemory.failure(FILE, e);
        }
    }

    private static boolean withinScan(Spot spot, String dimension, BlockPos center, int radius) {
        return spot.dimension().equals(dimension)
                && Math.abs((long) spot.x() - center.getX()) <= radius
                && Math.abs((long) spot.y() - center.getY()) <= radius
                && Math.abs((long) spot.z() - center.getZ()) <= radius;
    }

    static Object find(JsonObject args) {
        StorageQuery requested = StorageQuery.parse(args);
        List<ItemQuery> queries = requested.items().stream().map(StorageMemory::resolveItem).distinct().toList();
        if (!requested.batch() && !queries.get(0).known()) {
            throw new ApiFailure("unknown_id", "Unknown item ID: " + requested.items().get(0));
        }
        JsonElement compact = args.get("compact");
        if (compact != null && (!compact.isJsonPrimitive() || !compact.getAsJsonPrimitive().isBoolean())) {
            throw new IllegalArgumentException("compact must be a boolean");
        }
        return find(LocalWorldMemory.current(), queries, requested.limit(), requested.batch(),
                compact != null && compact.getAsBoolean());
    }

    private static ItemQuery resolveItem(String requested) {
        ResourceLocation item = ResourceLocation.tryParse(requested);
        if (item == null) return new ItemQuery(requested, false);
        String id = item.toString();
        return new ItemQuery(id, !id.equals("minecraft:air") && BuiltInRegistries.ITEM.containsKey(item));
    }

    private static synchronized Object find(LocalWorldMemory world, List<ItemQuery> queries, int limit,
                                             boolean batch, boolean compact) {
        Path file = world.root().resolve(FILE);
        try {
            Map<Spot, Entry> previous = StorageIndex.read(file);
            Map<Spot, Entry> next = new LinkedHashMap<>(previous);
            Set<Spot> targets = new LinkedHashSet<>();
            for (Entry entry : previous.values()) {
                targets.add(entry.spot());
                if (entry.other() != null) targets.add(entry.other());
            }
            Set<Spot> fresh = new HashSet<>();
            for (Observation observation : observe(world, List.copyOf(targets))) {
                Entry entry = observation.entry();
                if (entry != null && !fits(next, entry)) continue;
                StorageIndex.apply(next, fresh, observation);
            }
            if (!next.equals(previous)) StorageIndex.write(file, next);

            String dimension = world.dimension().location().toString();
            Set<String> ids = new HashSet<>();
            for (ItemQuery query : queries) {
                if (query.known()) ids.add(query.id());
            }
            List<Entry> ordered = next.values().stream()
                    .filter(entry -> entry.checkedAt() != null && ids.stream().anyMatch(entry.items()::containsKey))
                    .sorted(Comparator.comparing((Entry entry) -> !fresh.contains(entry.spot()))
                            .thenComparing(entry -> !entry.spot().dimension().equals(dimension))
                            .thenComparingDouble(entry -> {
                                Spot spot = entry.spot();
                                return spot.dimension().equals(dimension)
                                        ? world.position().distSqr(new BlockPos(spot.x(), spot.y(), spot.z())) : 0;
                            }))
                    .toList();
            List<ItemMatches> results = queries.stream().map(query -> matches(query, ordered, fresh, limit)).toList();
            BatchSearch found = new BatchSearch(true, next.size(), fresh.size(), next.size() - fresh.size(), results);
            if (compact) return compact(found, ordered.stream().map(Entry::spot).toList());
            if (batch) return found;
            ItemMatches only = results.get(0);
            return new Search(true, only.item(), found.indexed(), found.refreshed(), found.unverified(),
                    only.more(), only.matches());
        } catch (IOException e) {
            throw LocalWorldMemory.failure(FILE, e);
        }
    }

    static CompactSearch compact(BatchSearch found, List<Spot> ranked) {
        Map<Spot, CompactContainer> containers = new LinkedHashMap<>();
        List<String> unknown = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        Map<String, Integer> more = new LinkedHashMap<>();
        for (ItemMatches item : found.results()) {
            if (item.reason() != null) {
                unknown.add(item.item());
                continue;
            }
            if (item.matches().isEmpty()) missing.add(item.item());
            if (item.more() > 0) more.put(item.item(), item.more());
            for (Match match : item.matches()) {
                Spot spot = new Spot(match.dimension(), match.x(), match.y(), match.z());
                CompactContainer container = containers.computeIfAbsent(spot, key -> new CompactContainer(
                        key.dimension(), List.of(key.x(), key.y(), key.z()), match.fresh(), new LinkedHashMap<>()));
                container.items().put(item.item(), match.count());
            }
        }
        List<CompactContainer> ordered = ranked.stream().filter(containers::containsKey).map(containers::get).toList();
        return new CompactSearch(found.ok(), found.indexed(), found.refreshed(), found.unverified(),
                ordered, missing, unknown, more);
    }

    private static ItemMatches matches(ItemQuery query, List<Entry> ordered, Set<Spot> fresh, int limit) {
        if (!query.known()) return new ItemMatches(query.id(), "unknown_id", 0, List.of());
        List<Match> matches = new ArrayList<>(limit);
        int more = 0;
        for (Entry entry : ordered) {
            Integer count = entry.items().get(query.id());
            if (count == null) continue;
            if (matches.size() == limit) {
                more++;
                continue;
            }
            Spot spot = entry.spot();
            matches.add(new Match(spot.dimension(), spot.x(), spot.y(), spot.z(),
                    count, fresh.contains(spot), entry.checkedAt()));
        }
        return new ItemMatches(query.id(), null, more, matches);
    }

    private static boolean fits(Map<Spot, Entry> index, Entry entry) {
        return index.size() < StorageIndex.MAX_CONTAINERS || index.containsKey(entry.spot())
                || entry.checkedAt() != null && entry.other() != null && index.containsKey(entry.other());
    }

    private static Discovery discover(LocalWorldMemory world, int radius) {
        BlockPos center = world.position();
        List<Chunk> chunks = new ArrayList<>();
        int minX = SectionPos.blockToSectionCoord(center.getX() - radius);
        int maxX = SectionPos.blockToSectionCoord(center.getX() + radius);
        int minZ = SectionPos.blockToSectionCoord(center.getZ() - radius);
        int maxZ = SectionPos.blockToSectionCoord(center.getZ() + radius);
        for (int z = minZ; z <= maxZ; z++) {
            for (int x = minX; x <= maxX; x++) chunks.add(new Chunk(x, z));
        }
        List<Spot> spots = new ArrayList<>();
        int unloaded = 0;
        boolean truncated = false;
        for (int i = 0; i < chunks.size(); i += CHUNK_BATCH) {
            List<Chunk> batch = chunks.subList(i, Math.min(i + CHUNK_BATCH, chunks.size()));
            int room = MAX_SCAN_SPOTS - spots.size();
            Discovery result = world.onServer(() -> discoverBatch(world, center, radius, batch, room));
            spots.addAll(result.spots());
            unloaded += result.unloaded();
            truncated |= result.truncated();
        }
        return new Discovery(spots, unloaded, truncated);
    }

    private static Discovery discoverBatch(LocalWorldMemory world, BlockPos center, int radius, List<Chunk> batch, int room) {
        ServerLevel level = world.server().getLevel(world.dimension());
        if (level == null) throw new ApiFailure("no_world", "Dimension unavailable");
        List<Spot> spots = new ArrayList<>();
        int unloaded = 0;
        boolean truncated = false;
        for (Chunk coords : batch) {
            LevelChunk chunk = level.getChunkSource().getChunkNow(coords.x(), coords.z());
            if (chunk == null) {
                unloaded++;
                continue;
            }
            if (spots.size() == room) {
                truncated = true;
                continue;
            }
            for (var entry : chunk.getBlockEntities().entrySet()) {
                BlockPos pos = entry.getKey();
                var entity = entry.getValue();
                if ((entity instanceof ChestBlockEntity || entity instanceof BarrelBlockEntity || isMinecoloniesRack(entity.getBlockState()))
                        && Math.abs(pos.getX() - center.getX()) <= radius
                        && Math.abs(pos.getY() - center.getY()) <= radius
                        && Math.abs(pos.getZ() - center.getZ()) <= radius) {
                    if (spots.size() == room) {
                        truncated = true;
                        break;
                    }
                    spots.add(spot(level, pos));
                }
            }
        }
        return new Discovery(spots, unloaded, truncated);
    }

    private static List<Observation> observe(LocalWorldMemory world, List<Spot> spots) {
        List<Observation> observations = new ArrayList<>(spots.size());
        long checkedAt = Instant.now().getEpochSecond();
        Set<Spot> observed = new HashSet<>();
        for (int i = 0; i < spots.size(); i += CONTAINER_BATCH) {
            List<Spot> batch = spots.subList(i, Math.min(i + CONTAINER_BATCH, spots.size()));
            observations.addAll(world.onServer(() -> {
                List<Observation> results = new ArrayList<>(batch.size());
                for (Spot spot : batch) {
                    if (!observed.add(spot)) continue;
                    Observation result = readContainer(world, spot, checkedAt);
                    Entry entry = result.entry();
                    if (entry != null && entry.checkedAt() != null) {
                        observed.add(entry.spot());
                        if (entry.other() != null) observed.add(entry.other());
                    }
                    results.add(result);
                }
                return results;
            }));
        }
        return observations;
    }

    private static Observation readContainer(LocalWorldMemory world, Spot original, long checkedAt) {
        ResourceLocation dimension = ResourceLocation.tryParse(original.dimension());
        if (dimension == null) return new Observation(original, null, false);
        ServerLevel level = world.server().getLevel(ResourceKey.create(Registries.DIMENSION, dimension));
        BlockPos pos = new BlockPos(original.x(), original.y(), original.z());
        LevelChunk chunk = loadedChunk(level, pos);
        if (chunk == null) return new Observation(original, null, false);
        BlockState state = chunk.getBlockState(pos);
        if (isMinecoloniesRack(state)) {
            Map<String, Integer> counts = new LinkedHashMap<>();
            boolean readable = readRack(chunk, pos, counts);
            return new Observation(original, new Entry(original, null, readable ? checkedAt : null,
                    readable ? counts : Map.of()), false);
        }
        boolean chest = state.getBlock() instanceof ChestBlock;
        if (!chest && !(state.getBlock() instanceof BarrelBlock)) return new Observation(original, null, true);

        Spot anchor = original;
        Spot other = null;
        Map<String, Integer> counts = new LinkedHashMap<>();
        boolean readable = readItems(chunk, pos, counts);
        if (chest && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
            BlockPos partner = pos.relative(ChestBlock.getConnectedDirection(state));
            LevelChunk neighbor = loadedChunk(level, partner);
            Spot partnerSpot = spot(level, partner);
            boolean paired = neighbor == null || isChestPair(state, neighbor.getBlockState(partner));
            if (paired) {
                if (pos.compareTo(partner) <= 0) {
                    other = partnerSpot;
                } else {
                    anchor = partnerSpot;
                    other = original;
                }
                readable = readable && neighbor != null && readItems(neighbor, partner, counts);
            }
        }
        return new Observation(original, new Entry(anchor, other, readable ? checkedAt : null,
                readable ? counts : Map.of()), false);
    }

    private static boolean isMinecoloniesRack(BlockState state) {
        return MINECOLONIES_RACK.equals(BuiltInRegistries.BLOCK.getKey(state.getBlock()));
    }

    private static boolean readRack(LevelChunk chunk, BlockPos pos, Map<String, Integer> counts) {
        var entity = chunk.getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK);
        if (entity == null) return false;
        try {
            // The public per-block inventory avoids counting both halves of a double rack twice.
            // Reflection keeps MineColonies an optional dependency.
            Object inventory = entity.getClass().getMethod("getInventory").invoke(entity);
            if (!(inventory instanceof IItemHandler handler)) return false;
            for (int i = 0; i < handler.getSlots(); i++) {
                var stack = handler.getStackInSlot(i);
                if (!stack.isEmpty()) counts.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(),
                        stack.getCount(), Integer::sum);
            }
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    private static boolean isChestPair(BlockState first, BlockState second) {
        return first.getBlock() == second.getBlock()
                && second.getValue(ChestBlock.TYPE) != ChestType.SINGLE
                && first.getValue(ChestBlock.TYPE) != second.getValue(ChestBlock.TYPE)
                && first.getValue(ChestBlock.FACING) == second.getValue(ChestBlock.FACING);
    }

    private static boolean readItems(LevelChunk chunk, BlockPos pos, Map<String, Integer> counts) {
        if (!(chunk.getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK) instanceof RandomizableContainerBlockEntity container)) {
            return false;
        }
        // getItem() can generate loot. Reading the saved representation leaves unopened loot tables alone.
        var data = container.saveWithoutMetadata();
        if (data.contains("LootTable")) return false;
        var items = data.getList("Items", Tag.TAG_COMPOUND);
        for (int i = 0; i < items.size(); i++) {
            var item = items.getCompound(i);
            int count = item.getByte("Count");
            if (count > 0) counts.merge(item.getString("id"), count, Integer::sum);
        }
        return true;
    }

    private static LevelChunk loadedChunk(ServerLevel level, BlockPos pos) {
        return level == null ? null : level.getChunkSource().getChunkNow(
                SectionPos.blockToSectionCoord(pos.getX()), SectionPos.blockToSectionCoord(pos.getZ()));
    }

    private static Spot spot(ServerLevel level, BlockPos pos) {
        return new Spot(level.dimension().location().toString(), pos.getX(), pos.getY(), pos.getZ());
    }

    private static int radius(JsonObject args) {
        if (!args.has("radius")) return 32;
        JsonElement radius = args.get("radius");
        if (radius.isJsonPrimitive() && radius.getAsJsonPrimitive().isNumber()) {
            try {
                int value = radius.getAsBigDecimal().intValueExact();
                if (value >= 1 && value <= 64) return value;
            } catch (ArithmeticException | NumberFormatException ignored) {
                // Reject fractional and out-of-range radii.
            }
        }
        throw new IllegalArgumentException("radius must be an integer from 1 to 64");
    }
}
