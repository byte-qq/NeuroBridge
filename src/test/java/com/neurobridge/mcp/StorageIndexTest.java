package com.neurobridge.mcp;

import com.neurobridge.mcp.StorageIndex.Entry;
import com.neurobridge.mcp.StorageIndex.Spot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StorageIndexTest {
    private static final Spot LEFT = new Spot("minecraft:overworld", 10, 60, 2);
    private static final Spot RIGHT = new Spot("minecraft:overworld", 11, 60, 2);

    @TempDir Path directory;

    @Test
    void observationsReplaceCountsAndRetireOverlappingDoubleChests() throws IOException {
        var file = directory.resolve("observations.json");
        var index = StorageIndex.read(file);
        StorageIndex.remember(index, new Entry(LEFT, RIGHT, 1L, Map.of("minecraft:bread", 6)));
        StorageIndex.remember(index, new Entry(RIGHT, null, 2L, Map.of()));
        StorageIndex.write(file, index);
        var saved = StorageIndex.read(file);
        assertEquals(Set.of(RIGHT), saved.keySet());
        assertTrue(saved.get(RIGHT).items().isEmpty());
    }

    @Test
    void keepsLastKnownCountsUntilAContainerCanBeRefreshed() throws IOException {
        Path file = directory.resolve("storage.json");
        Map<Spot, Entry> index = StorageIndex.read(file);
        Entry old = new Entry(LEFT, null, 1L, Map.of("minecraft:iron_ingot", 48));
        StorageIndex.remember(index, old);
        StorageIndex.write(file, index);

        index = StorageIndex.read(file);
        assertEquals(Map.of(LEFT, old), index);

        Entry empty = new Entry(LEFT, null, 2L, Map.of());
        StorageIndex.remember(index, empty);
        assertEquals(Map.of(LEFT, empty), index);
    }

    @Test
    void replacesTwoSingleEntriesWithOneDoubleChest() throws IOException {
        Map<Spot, Entry> index = StorageIndex.read(directory.resolve("storage.json"));
        index.put(LEFT, new Entry(LEFT, null, 1L, Map.of("minecraft:gravel", 8)));
        index.put(RIGHT, new Entry(RIGHT, null, 1L, Map.of("minecraft:gravel", 2)));
        Entry merged = new Entry(LEFT, RIGHT, 2L, Map.of("minecraft:gravel", 10));

        StorageIndex.remember(index, merged);
        assertEquals(Map.of(LEFT, merged), index);
    }
}
