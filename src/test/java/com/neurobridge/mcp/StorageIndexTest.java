package com.neurobridge.mcp;

import com.neurobridge.mcp.StorageIndex.Entry;
import com.neurobridge.mcp.StorageIndex.Observation;
import com.neurobridge.mcp.StorageIndex.Spot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StorageIndexTest {
    private static final Spot LEFT = new Spot("minecraft:overworld", 10, 60, 2);
    private static final Spot RIGHT = new Spot("minecraft:overworld", 11, 60, 2);

    @TempDir Path directory;

    @Test
    void keepsLastKnownCountsUntilAContainerCanBeRefreshed() throws IOException {
        Path file = directory.resolve("storage.json");
        Map<Spot, Entry> index = StorageIndex.read(file);
        Set<Spot> fresh = new HashSet<>();
        Entry old = new Entry(LEFT, null, 1L, Map.of("minecraft:iron_ingot", 48));
        StorageIndex.apply(index, fresh, new Observation(LEFT, old, false));
        StorageIndex.write(file, index);

        index = StorageIndex.read(file);
        fresh.clear();
        StorageIndex.apply(index, fresh, new Observation(LEFT, null, false));
        assertEquals(Map.of(LEFT, old), index);
        assertTrue(fresh.isEmpty());

        Entry empty = new Entry(LEFT, null, 2L, Map.of());
        StorageIndex.apply(index, fresh, new Observation(LEFT, empty, false));
        assertEquals(Map.of(LEFT, empty), index);
        assertEquals(Set.of(LEFT), fresh);
        StorageIndex.apply(index, fresh, new Observation(LEFT, null, true));
        assertTrue(index.isEmpty());
        assertTrue(fresh.isEmpty());
    }

    @Test
    void replacesTwoSingleEntriesWithOneDoubleChest() throws IOException {
        Map<Spot, Entry> index = StorageIndex.read(directory.resolve("storage.json"));
        Set<Spot> fresh = new HashSet<>();
        index.put(LEFT, new Entry(LEFT, null, 1L, Map.of("minecraft:gravel", 8)));
        index.put(RIGHT, new Entry(RIGHT, null, 1L, Map.of("minecraft:gravel", 2)));
        Entry merged = new Entry(LEFT, RIGHT, 2L, Map.of("minecraft:gravel", 10));

        StorageIndex.apply(index, fresh, new Observation(LEFT, merged, false));
        assertEquals(Map.of(LEFT, merged), index);
        assertEquals(Set.of(LEFT), fresh);
    }
}
