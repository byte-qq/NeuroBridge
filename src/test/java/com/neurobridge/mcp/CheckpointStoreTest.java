package com.neurobridge.mcp;

import com.neurobridge.mcp.CheckpointStore.Checkpoint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CheckpointStoreTest {
    @TempDir Path directory;

    @Test
    void reloadsAcrossSessionsAndUpdatesByNameAcrossDimensions() throws IOException {
        Path file = directory.resolve("first-world").resolve("checkpoints.json");
        CheckpointStore initial = new CheckpointStore();
        Checkpoint road = new Checkpoint("road", "minecraft:overworld", -12, 64, 31, "За мостом");
        Checkpoint base = new Checkpoint("base", "minecraft:overworld", 5, 70, 2, null);
        initial.save(file, road);
        initial.save(file, base);

        CheckpointStore reopened = new CheckpointStore();
        assertEquals(List.of(base, road), reopened.list(file));

        Checkpoint updated = new Checkpoint("road", "minecraft:the_nether", -9, 68, 3, null);
        reopened.save(file, updated);
        assertEquals(List.of(updated, base), new CheckpointStore().list(file));
    }

    @Test
    void keepsWorldsIsolatedEvenWithTheSameCheckpointName() throws IOException {
        Path first = directory.resolve("first-world.json");
        Path second = directory.resolve("second-world.json");
        Checkpoint a = new Checkpoint("base", "minecraft:overworld", 3, 64, 1, null);
        Checkpoint b = new Checkpoint("base", "minecraft:overworld", 3, 64, 2, null);
        CheckpointStore store = new CheckpointStore();

        store.save(first, a);
        assertEquals(List.of(), store.list(second));
        store.save(second, b);
        assertEquals(List.of(a), store.list(first));
        assertEquals(List.of(b), store.list(second));
    }

    @Test
    void concurrentWritesPreserveBothCheckpoints() throws Exception {
        Path file = directory.resolve("checkpoints.json");
        Checkpoint a = new Checkpoint("a", "minecraft:overworld", 0, 64, 0, null);
        Checkpoint b = new Checkpoint("b", "minecraft:the_nether", 0, 64, 0, null);
        CheckpointStore store = new CheckpointStore();
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Void> saveFirst = () -> {
                store.save(file, a);
                return null;
            };
            Callable<Void> saveSecond = () -> {
                store.save(file, b);
                return null;
            };
            for (var result : pool.invokeAll(List.of(saveFirst, saveSecond))) result.get();
        } finally {
            pool.shutdownNow();
        }
        assertEquals(Set.of(a, b), Set.copyOf(store.list(file)));
    }

    @Test
    void refusesToOverwriteInvalidData() throws IOException {
        Path file = directory.resolve("checkpoints.json");
        String missingCoordinates = """
                [{"name":"old","dimension":"minecraft:overworld","y":64,"z":0}]
                """;
        Files.writeString(file, missingCoordinates);
        CheckpointStore store = new CheckpointStore();
        Checkpoint point = new Checkpoint("new", "minecraft:overworld", 0, 64, 0, null);

        assertThrows(IOException.class, () -> store.list(file));
        assertThrows(IOException.class, () -> store.save(file, point));
        assertEquals(missingCoordinates, Files.readString(file));
    }
}
