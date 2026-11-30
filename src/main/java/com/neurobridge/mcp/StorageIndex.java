package com.neurobridge.mcp;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

final class StorageIndex {
    static final int MAX_CONTAINERS = 2048;
    private static final Gson GSON = new Gson();

    private StorageIndex() {}

    record Spot(String dimension, int x, int y, int z) {}
    record Entry(Spot spot, Spot other, Long checkedAt, Map<String, Integer> items) {}

    // A null entry with missing=false means the chunk or its partner was unavailable.
    record Observation(Spot requested, Entry entry, boolean missing) {}

    static Map<Spot, Entry> read(Path file) throws IOException {
        String json = WorldMemoryFiles.read(file);
        Map<Spot, Entry> index = new LinkedHashMap<>();
        if (json == null) return index;
        try {
            Entry[] entries = GSON.fromJson(json, Entry[].class);
            if (entries == null || entries.length > MAX_CONTAINERS) throw new IllegalArgumentException("Invalid size");
            for (Entry entry : entries) {
                if (entry == null || entry.spot() == null || entry.spot().dimension() == null || entry.items() == null
                        || entry.other() != null && !entry.spot().dimension().equals(entry.other().dimension())
                        || entry.items().values().stream().anyMatch(count -> count == null || count < 1)
                        || index.putIfAbsent(entry.spot(), entry) != null) {
                    throw new IllegalArgumentException("Invalid or duplicate container");
                }
            }
            return index;
        } catch (JsonParseException | IllegalArgumentException e) {
            throw new IOException("Invalid storage index", e);
        }
    }

    static void write(Path file, Map<Spot, Entry> index) throws IOException {
        WorldMemoryFiles.write(file, GSON.toJson(index.values()));
    }

    static void apply(Map<Spot, Entry> index, Set<Spot> fresh, Observation observation) {
        Spot requested = observation.requested();
        if (observation.missing()) {
            index.remove(requested);
            fresh.remove(requested);
            return;
        }
        Entry entry = observation.entry();
        if (entry == null) return;
        if (entry.checkedAt() != null) {
            if (entry.other() != null) {
                index.remove(entry.other());
                fresh.remove(entry.other());
            }
            index.put(entry.spot(), entry);
            fresh.add(entry.spot());
        } else {
            index.putIfAbsent(entry.spot(), entry);
        }
    }
}
