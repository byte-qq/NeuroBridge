package com.neurobridge.mcp;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class CheckpointStore {
    private static final Gson GSON = new Gson();

    record Checkpoint(String name, String dimension, Integer x, Integer y, Integer z, String note) {
        void validate() {
            if (name == null || name.isBlank() || name.length() > 64) {
                throw new IllegalArgumentException("name must contain 1–64 characters");
            }
            if (note != null && note.length() > 240) {
                throw new IllegalArgumentException("note must contain at most 240 characters");
            }
            if (dimension == null || dimension.isBlank() || x == null || y == null || z == null) {
                throw new IllegalArgumentException("A checkpoint requires a dimension and block coordinates");
            }
        }
    }

    private static TaskMemory.Bundle bundle(Path file) throws IOException {
        return file.getFileName().toString().equals("neurobridge-checkpoints.json") ? TaskMemory.bundle(file) : null;
    }

    List<Checkpoint> list(Path file) throws IOException {
        synchronized (TaskMemory.class) {
            var data = bundle(file);
            if (data!=null) return data.points();
            return legacy(file);
        }
    }

    private List<Checkpoint> legacy(Path file) throws IOException {
        String json = WorldMemoryFiles.read(file);
        if (json == null) return List.of();
        try {
            Checkpoint[] checkpoints = GSON.fromJson(json, Checkpoint[].class);
            if (checkpoints == null) throw new IllegalArgumentException("Expected a list of checkpoints");
            Set<String> names = new HashSet<>();
            for (Checkpoint checkpoint : checkpoints) {
                if (checkpoint == null || !names.add(checkpoint.name())) {
                    throw new IllegalArgumentException("Null checkpoint or duplicate name");
                }
                checkpoint.validate();
            }
            return List.of(checkpoints);
        } catch (JsonParseException | IllegalArgumentException e) {
            throw new IOException("Invalid checkpoint file", e);
        }
    }

    // Serialize the full read-modify-write across MCP connections.
    void save(Path file, Checkpoint checkpoint) throws IOException {
        synchronized (TaskMemory.class) {
            checkpoint.validate();
            var data = bundle(file);
            List<Checkpoint> checkpoints = new ArrayList<>(data == null ? legacy(file) : data.points());
            checkpoints.removeIf(existing -> existing.name().equals(checkpoint.name()));
            checkpoints.add(0, checkpoint);
            if (data == null) WorldMemoryFiles.write(file, GSON.toJson(checkpoints));
            else WorldMemoryFiles.write(TaskMemory.bundleFile(file),
                    GSON.toJson(new TaskMemory.Bundle(data.task(),checkpoints)));
        }
    }
}
