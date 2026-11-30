package com.neurobridge.mcp;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TaskMemoryTest {
    @TempDir Path directory;

    @Test
    void persistsAndClearsOneTaskPerWorld() {
        Path first = directory.resolve("world-a/task.json");
        Path second = directory.resolve("world-b/task.json");
        TaskMemory.Task task = new TaskMemory.Task("Дорога", "Готов мост", "Продолжить на восток", "road");
        assertFalse(TaskMemory.access(first, null, false).active());
        TaskMemory.access(first, task, true);
        assertEquals(task, TaskMemory.access(first, null, false).task());
        assertFalse(TaskMemory.access(second, null, false).active());
        TaskMemory.access(first, null, true);
        assertFalse(TaskMemory.access(first, null, false).active());
    }

    @Test
    void requiresGoalAndNextStep() {
        var args = JsonParser.parseString("{\"goal\":\"Build a road\"}").getAsJsonObject();
        assertThrows(IllegalArgumentException.class, () -> TaskMemory.Task.fromArguments(args));
    }
}
