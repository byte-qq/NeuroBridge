package com.neurobridge.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.neurobridge.api.ApiFailure;
import com.neurobridge.mcp.StorageIndex.Entry;
import com.neurobridge.mcp.StorageIndex.Spot;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class StorageMemory {
    private StorageMemory() {}

    record Context(Path file, String dimension, BlockPos position) {}
    private record ItemQuery(String id, boolean known) {}

    private static final java.util.concurrent.ScheduledExecutorService IO = createIoExecutor();

    private static java.util.concurrent.ScheduledExecutorService createIoExecutor() {
        var executor = new java.util.concurrent.ScheduledThreadPoolExecutor(1, job -> {
            Thread thread = new Thread(job, "NeuroBridge storage memory");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    private static final StorageSessionRouter ROUTER = new StorageSessionRouter(
            new StorageStore.IndexIo() {
                @Override
                public Map<Spot, Entry> read(Path file) throws IOException {
                    return StorageIndex.read(file);
                }

                @Override
                public void write(Path file, Map<Spot, Entry> index) throws IOException {
                    StorageIndex.write(file, index);
                }
            },
            StorageSessionRouter.scheduled(IO),
            (file, e) -> LocalWorldMemory.failure(file.getFileName().toString(), e),
            StorageSessionRouter.DEFAULT_COALESCE_MS);

    static void remember(Path file, Entry entry) {
        ROUTER.remember(file, entry);
    }

    static void flush(Path file) {
        ROUTER.flush(file);
    }

    static void flushAndInvalidate(Path file) {
        ROUTER.flushAndInvalidate(file);
    }

    static void flushAndResetSession(Path file) {
        ROUTER.flushAndResetSession(file);
    }

    private static Map<Spot, Entry> snapshot(Path file) {
        // Capture the owning session store before queueing so logout rotation cannot mix sessions.
        final StorageStore owner = ROUTER.captureForSnapshot();
        try {
            return IO.submit(() -> ROUTER.snapshotNow(owner, file)).get(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiFailure("interrupted", "Storage lookup interrupted");
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            throw LocalWorldMemory.failure(file.getFileName().toString(), new IOException(e));
        }
    }

    record Match(String dimension, int x, int y, int z, int count, boolean fresh, long checkedAt) {}
    record Search(boolean ok, String item, int indexed, int refreshed, int unverified, int more, List<Match> matches) {}
    record ItemMatches(String item, String reason, int more, List<Match> matches) {}
    record BatchSearch(boolean ok, int indexed, int refreshed, int unverified, List<ItemMatches> results) {}

    record CompactContainer(String dimension, List<Integer> pos, boolean fresh, Map<String, Integer> items) {}
    record CompactSearch(boolean ok, int indexed, int refreshed, int unverified,
                         List<CompactContainer> containers, List<String> missingFromIndex, List<String> unknownItems,
                         Map<String, Integer> more) {}

    static Object find(JsonObject args) {
        StorageQuery requested = StorageQuery.parse(args);
        boolean compact = StorageInput.parseCompact(args);
        List<ItemQuery> queries = requested.items().stream().map(StorageMemory::resolveItem).distinct().toList();
        if (!requested.batch() && !queries.get(0).known()) {
            throw new ApiFailure("unknown_id", "Unknown item ID: " + requested.items().get(0));
        }
        return find(StorageObserver.current(), queries, requested.limit(), requested.batch(), compact);
    }

    private static ItemQuery resolveItem(String requested) {
        ResourceLocation item = ResourceLocation.tryParse(requested);
        if (item == null) return new ItemQuery(requested, false);
        String id = item.toString();
        return new ItemQuery(id, !id.equals("minecraft:air") && BuiltInRegistries.ITEM.containsKey(item));
    }

    private static Object find(Context world, List<ItemQuery> queries, int limit, boolean batch, boolean compact) {
        Map<Spot, Entry> next = snapshot(world.file());
        String dimension = world.dimension();
        Set<String> ids = new HashSet<>();
        for (ItemQuery query : queries) {
            if (query.known()) ids.add(query.id());
        }
        List<Entry> ordered = next.values().stream()
                .filter(entry -> entry.checkedAt() != null && ids.stream().anyMatch(entry.items()::containsKey))
                .sorted(Comparator.comparing((Entry entry) -> !entry.spot().dimension().equals(dimension))
                        .thenComparingDouble(entry -> {
                            Spot spot = entry.spot();
                            return spot.dimension().equals(dimension)
                                    ? world.position().distSqr(new BlockPos(spot.x(), spot.y(), spot.z())) : 0;
                        }))
                .toList();
        List<ItemMatches> results = queries.stream().map(query -> matches(query, ordered, limit)).toList();
        BatchSearch found = new BatchSearch(true, next.size(), 0, next.size(), results);
        if (compact) return compact(found, ordered.stream().map(Entry::spot).toList());
        if (batch) return found;
        ItemMatches only = results.get(0);
        return new Search(true, only.item(), found.indexed(), found.refreshed(), found.unverified(),
                only.more(), only.matches());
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

    private static ItemMatches matches(ItemQuery query, List<Entry> ordered, int limit) {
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
                    count, false, entry.checkedAt()));
        }
        return new ItemMatches(query.id(), null, more, matches);
    }

}
