package com.neurobridge.mcp;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

final class StorageIndex {
    static final int MAX_CONTAINERS = 2048;
    private static final Gson GSON = new Gson();

    private StorageIndex() {}

    record Spot(String dimension, int x, int y, int z) {}
    record Entry(Spot spot, Spot other, Long checkedAt, Map<String, Integer> items) {}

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

    static void remember(Map<Spot, Entry> index, Entry entry) {
        // A double chest may have split, merged or changed its canonical half.
        index.values().removeIf(old -> entry.spot().equals(old.spot()) || entry.spot().equals(old.other())
                || entry.other() != null && (entry.other().equals(old.spot()) || entry.other().equals(old.other())));
        if (index.size() >= MAX_CONTAINERS) {
            Spot oldest = index.values().stream().min(java.util.Comparator.comparingLong(
                    e -> e.checkedAt() == null ? 0L : e.checkedAt())).orElseThrow().spot();
            index.remove(oldest);
        }
        index.put(entry.spot(), entry);
    }
}
