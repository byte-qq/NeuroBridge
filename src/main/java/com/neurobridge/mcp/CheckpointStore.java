package com.neurobridge.mcp;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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

    synchronized List<Checkpoint> list(Path file) throws IOException {
        String json;
        try {
            json = Files.readString(file);
        } catch (NoSuchFileException e) {
            return List.of();
        }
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
    synchronized void save(Path file, Checkpoint checkpoint) throws IOException {
        checkpoint.validate();
        List<Checkpoint> checkpoints = new ArrayList<>(list(file));
        checkpoints.removeIf(existing -> existing.name().equals(checkpoint.name()));
        checkpoints.add(0, checkpoint);

        Path directory = Files.createDirectories(file.getParent());
        Path pending = Files.createTempFile(directory, "checkpoints-", ".tmp");
        try {
            Files.writeString(pending, GSON.toJson(checkpoints));
            Files.move(pending, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
    }
}
