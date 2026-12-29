package com.neurobridge.mcp;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

final class WorldMemoryFiles {
    private WorldMemoryFiles() {}

    static String read(Path file) throws IOException {
        try {
            return Files.readString(file);
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    static void write(Path file, String json) throws IOException {
        Path directory = Files.createDirectories(file.getParent());
        Path pending = Files.createTempFile(directory, "neurobridge-memory-", ".tmp");
        try {
            Files.writeString(pending, json);
            Files.move(pending, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
    }
}
